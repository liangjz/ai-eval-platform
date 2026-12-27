<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue';
import { Button, Form, Input, InputNumber, Modal, Popconfirm, Space, Table, Tag, Typography, Upload, message } from 'ant-design-vue';
import { DeleteOutlined, PlusOutlined, UploadOutlined } from '@ant-design/icons-vue';
import type { Dataset, DatasetRow, FieldDefinition, PaginatedResponse } from '../../types';
import * as api from '../../services/api';

const props = defineProps<{
  dataset: Dataset;
  compact?: boolean;
}>();

const emit = defineEmits<{
  (e: 'dataset-updated', dataset: Dataset): void;
}>();

const { Text } = Typography;

const JSON_FIELD_TYPES = new Set(['conversation', 'tool_call_list', 'text_list', 'tags', 'json']);

const isJsonValue = (val: any): boolean => val !== null && val !== undefined && typeof val === 'object';

const truncate = (text: any, maxLen = 80): string => {
  if (text === null || text === undefined) return '-';
  const str = typeof text === 'string' ? text : JSON.stringify(text);
  return str.length > maxLen ? `${str.slice(0, maxLen)}...` : str;
};

const getErrorMessage = (error: any, fallback: string) => {
  const detail = error?.response?.data?.detail;
  if (typeof detail === 'string') return detail;
  if (Array.isArray(detail)) {
    return detail.map((item) => item?.msg || item?.message || JSON.stringify(item)).join('；');
  }
  if (error?.message) return error.message;
  return fallback;
};

const parseListText = (value: string) => {
  const trimmed = value.trim();
  if (!trimmed) return [];
  try {
    const parsed = JSON.parse(trimmed);
    return Array.isArray(parsed) ? parsed : [value];
  } catch {
    return value.split(/\r?\n/).map((item) => item.trim()).filter(Boolean) || [value];
  }
};

const normalizeRowValues = (values: Record<string, any>, fields: FieldDefinition[]) => {
  const next: Record<string, any> = {};
  fields.forEach((field) => {
    const rawValue = values[field.name];
    if (rawValue === undefined || rawValue === null || rawValue === '') {
      if (field.required) next[field.name] = rawValue;
      return;
    }
    if (field.type === 'number') {
      next[field.name] = typeof rawValue === 'number' ? rawValue : Number(rawValue);
      return;
    }
    if (field.type === 'text_list' || field.type === 'tags') {
      next[field.name] = Array.isArray(rawValue) ? rawValue : parseListText(String(rawValue));
      return;
    }
    if (field.type === 'conversation' || field.type === 'tool_call_list' || field.type === 'json') {
      next[field.name] = typeof rawValue === 'string' ? JSON.parse(rawValue) : rawValue;
      return;
    }
    next[field.name] = rawValue;
  });
  return next;
};

const renderFieldInput = (field: FieldDefinition) => {
  switch (field.type) {
    case 'number':
      return h(InputNumber, { style: { width: '100%' } });
    case 'text_list':
      return h(Input.TextArea, { rows: 3, placeholder: '每行一项，或输入 JSON 数组' });
    case 'conversation':
      return h(Input.TextArea, { rows: 4, placeholder: 'JSON 格式的对话数组，如 [{"type":"human","content":"hi"}]' });
    case 'tool_call_list':
      return h(Input.TextArea, { rows: 3, placeholder: 'JSON 格式的工具调用列表' });
    default:
      return h(Input.TextArea, { rows: 2 });
  }
};

const rows = ref<DatasetRow[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = ref(props.compact ? 5 : 20);
const rowsLoading = ref(false);
const addRowModalOpen = ref(false);
const importModalOpen = ref(false);
const jsonPreview = ref<{ open: boolean; title: string; data: any }>({ open: false, title: '', data: null });
const submitting = ref(false);
const rowFormRef = ref();

const datasetId = computed(() => props.dataset.id);
const fieldSchema = computed<FieldDefinition[]>(() => props.dataset.field_schema || []);

const refresh = async () => {
  rowsLoading.value = true;
  try {
    const [nextDataset, rowPage]: [Dataset, PaginatedResponse<DatasetRow>] = await Promise.all([
      api.getDataset(datasetId.value),
      api.listDatasetRows(datasetId.value, page.value, pageSize.value),
    ]);
    rows.value = rowPage.items || [];
    total.value = rowPage.total || 0;
    emit('dataset-updated', nextDataset);
  } catch {
    message.error('加载数据行失败');
  } finally {
    rowsLoading.value = false;
  }
};

onMounted(refresh);

const handleAddRow = async () => {
  try {
    const values = await rowFormRef.value?.validateFields();
    const normalizedValues = normalizeRowValues(values, fieldSchema.value);
    submitting.value = true;
    await api.createDatasetRow(datasetId.value, { data: normalizedValues });
    message.success('添加成功');
    addRowModalOpen.value = false;
    rowFormRef.value?.resetFields();
    refresh();
  } catch (error) {
    message.error(getErrorMessage(error, '添加失败，请检查字段格式'));
  } finally {
    submitting.value = false;
  }
};

const handleDeleteRow = async (rowId: number) => {
  try {
    await api.deleteDatasetRow(datasetId.value, rowId);
    message.success('删除成功');
    refresh();
  } catch {
    message.error('删除失败');
  }
};

const dataColumns = computed(() =>
  fieldSchema.value.map((field) => ({
    title: field.name,
    key: field.name,
    ellipsis: true,
    customRender: ({ record }: { record: DatasetRow }) => {
      const val = (record.data || {})[field.name];
      if (val === null || val === undefined) return h(Text, { type: 'secondary' }, () => '-');
      if (JSON_FIELD_TYPES.has(field.type) || isJsonValue(val)) {
        const label = Array.isArray(val)
          ? `[${val.length} 项]`
          : typeof val === 'object'
            ? '{...}'
            : truncate(val, 40);
        return h(Button, {
          type: 'link',
          size: 'small',
          style: { padding: 0 },
          onClick: () => { jsonPreview.value = { open: true, title: field.name, data: val }; },
        }, () => `${label} 查看`);
      }
      return truncate(val);
    },
  }))
);

const columns = computed(() => [
  { title: '#', dataIndex: 'row_index', key: 'row_index', width: 60 },
  ...dataColumns.value,
  {
    title: '操作',
    key: 'actions',
    width: 80,
    customRender: ({ record }: { record: DatasetRow }) =>
      h(Popconfirm, { title: '确认删除此行？', onConfirm: () => handleDeleteRow(record.id) }, {
        default: () => h(Button, { size: 'small', danger: true }, { icon: () => h(DeleteOutlined) }),
      }),
  },
]);

const handleImport = async (file: File) => {
  try {
    const result = await api.importDataset(datasetId.value, file);
    const importedCount = result.imported_count ?? 0;
    const skippedDuplicates = result.skipped_duplicates ?? 0;
    message.success(`成功导入 ${importedCount} 条数据${skippedDuplicates ? `，去重跳过 ${skippedDuplicates} 条` : ''}`);
    importModalOpen.value = false;
    refresh();
  } catch (error) {
    message.error(getErrorMessage(error, '导入失败，请检查文件格式和字段内容'));
  }
  return false;
};
</script>

<template>
  <Space direction="vertical" :size="12" style="width: 100%">
    <Space wrap style="justify-content: space-between; width: 100%">
      <Space wrap>
        <Tag :color="dataset.row_count > 0 ? 'green' : 'orange'">数据行 {{ dataset.row_count }}</Tag>
        <Tag>字段 {{ fieldSchema.length }}</Tag>
      </Space>
      <Space>
        <Button @click="importModalOpen = true">
          <template #icon><UploadOutlined /></template>
          导入数据
        </Button>
        <Button type="primary" @click="addRowModalOpen = true">
          <template #icon><PlusOutlined /></template>
          添加一行
        </Button>
      </Space>
    </Space>

    <Table
      row-key="id"
      :size="compact ? 'small' : 'middle'"
      :loading="rowsLoading"
      :columns="columns"
      :data-source="rows"
      :scroll="{ x: 'max-content' }"
      :pagination="{
        current: page,
        pageSize,
        total,
        showSizeChanger: !compact,
        showTotal: (count: number) => `共 ${count} 条`,
        onChange: (nextPage: number, nextPageSize: number) => { page = nextPage; pageSize = nextPageSize; refresh(); },
      }"
    />

    <Modal
      title="添加一行数据"
      :open="addRowModalOpen"
      :confirm-loading="submitting"
      ok-text="添加"
      cancel-text="取消"
      :width="640"
      @ok="handleAddRow"
      @cancel="() => { addRowModalOpen = false; rowFormRef?.resetFields(); }"
    >
      <Form ref="rowFormRef" layout="vertical" style="margin-top: 16px">
        <Form.Item
          v-for="field in fieldSchema"
          :key="field.name"
          :name="field.name"
          :label="`${field.name} (${field.type})`"
          :rules="field.required ? [{ required: true, message: `请输入 ${field.name}` }] : []"
        >
          <component :is="renderFieldInput(field)" />
        </Form.Item>
      </Form>
    </Modal>

    <Modal
      :open="jsonPreview.open"
      :width="720"
      @cancel="jsonPreview = { open: false, title: '', data: null }"
    >
      <template #title>
        <Space>
          <Tag color="blue">JSON</Tag>
          {{ jsonPreview.title }}
        </Space>
      </template>
      <pre
        style="
          background: #f5f5f5;
          padding: 16px;
          border-radius: 8px;
          max-height: 500px;
          overflow: auto;
          font-size: 13px;
          line-height: 1.6;
          white-space: pre-wrap;
          word-break: break-word;
        "
      >{{ JSON.stringify(jsonPreview.data, null, 2) }}</pre>
      <template #footer>
        <Button @click="jsonPreview = { open: false, title: '', data: null }">关闭</Button>
      </template>
    </Modal>

    <Modal
      title="导入数据"
      :open="importModalOpen"
      :footer="null"
      @cancel="importModalOpen = false"
    >
      <Upload.Dragger
        accept=".csv,.json"
        :show-upload-list="false"
        :before-upload="handleImport"
      >
        <p style="font-size: 32px; color: #1677ff; margin: 8px 0">
          <UploadOutlined />
        </p>
        <p style="font-size: 16px; margin: 8px 0">点击或拖拽文件上传</p>
        <p style="color: rgba(0,0,0,0.45)">支持 .csv 和 .json 文件，导入时会自动去重</p>
      </Upload.Dragger>
    </Modal>
  </Space>
</template>
