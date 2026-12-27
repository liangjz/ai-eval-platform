<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import {
  Button,
  Descriptions,
  Dropdown,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Space,
  Spin,
  Tag,
  Typography,
  Upload,
  message,
} from 'ant-design-vue';
import {
  ArrowLeftOutlined,
  DeleteOutlined,
  DownloadOutlined,
  PlusOutlined,
  UploadOutlined,
} from '@ant-design/icons-vue';
import { useRoute, useRouter } from 'vue-router';
import type { FormInstance } from 'ant-design-vue';
import type { Dataset, DatasetRow, FieldDefinition, PaginatedResponse } from '../types';
import * as api from '../services/api';

const route = useRoute();
const router = useRouter();
const datasetId = Number(route.params.id);
const targetRowId = Number(route.query.rowId) || null;
const targetRowIndexParam = route.query.rowIndex;
const targetRowIndex =
  targetRowIndexParam === undefined || targetRowIndexParam === null
    ? null
    : Number(targetRowIndexParam);
const hasTargetRowIndex = targetRowIndex !== null && Number.isFinite(targetRowIndex);

const JSON_FIELD_TYPES = new Set(['conversation', 'tool_call_list', 'text_list', 'tags', 'json']);

const isJsonValue = (val: any): boolean =>
  val !== null && val !== undefined && typeof val === 'object';

const dataset = ref<Dataset | null>(null);
const rows = ref<DatasetRow[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = ref(20);
const loading = ref(false);
const rowsLoading = ref(false);
const addRowModalOpen = ref(false);
const importModalOpen = ref(false);
const submitting = ref(false);
const rowFormRef = ref<FormInstance | null>(null);
const jsonPreview = reactive<{ open: boolean; title: string; data: any }>({
  open: false,
  title: '',
  data: null,
});

const fieldSchema = computed<FieldDefinition[]>(() => dataset.value?.field_schema || []);

const fetchDataset = async () => {
  loading.value = true;
  try {
    dataset.value = await api.getDataset(datasetId);
  } catch {
    message.error('加载数据集信息失败');
  } finally {
    loading.value = false;
  }
};

const fetchRows = async () => {
  rowsLoading.value = true;
  try {
    const res: PaginatedResponse<DatasetRow> = await api.listDatasetRows(
      datasetId,
      page.value,
      pageSize.value
    );
    rows.value = res.items || [];
    total.value = res.total || 0;
  } catch {
    message.error('加载数据行失败');
  } finally {
    rowsLoading.value = false;
  }
};

onMounted(() => {
  fetchDataset();
  fetchRows();
});

watch(
  [page, pageSize],
  () => {
    fetchRows();
  }
);

watch([hasTargetRowIndex, targetRowIndex, page], () => {
  if (!hasTargetRowIndex || targetRowIndex === null) return;
  const nextPage = Math.floor(targetRowIndex / pageSize.value) + 1;
  if (nextPage > 0 && nextPage !== page.value) {
    page.value = nextPage;
  }
});

const handleAddRow = async () => {
  try {
    const values = (await rowFormRef.value?.validateFields()) || {};
    submitting.value = true;
    await api.createDatasetRow(datasetId, { data: values });
    message.success('添加成功');
    addRowModalOpen.value = false;
    rowFormRef.value?.resetFields();
    fetchRows();
    fetchDataset();
  } catch {
    message.error('添加失败');
  } finally {
    submitting.value = false;
  }
};

const handleDeleteRow = async (rowId: number) => {
  try {
    await api.deleteDatasetRow(datasetId, rowId);
    message.success('删除成功');
    fetchRows();
    fetchDataset();
  } catch {
    message.error('删除失败');
  }
};

const handleImportSuccess = () => {
  importModalOpen.value = false;
  fetchRows();
  fetchDataset();
};

const handleExport = async (format: 'csv' | 'json') => {
  try {
    const result = await api.exportDataset(datasetId, format);
    const blobUrl = window.URL.createObjectURL(result.blob);
    const link = document.createElement('a');
    const disposition = result.contentDisposition || '';
    const matched = disposition.match(/filename="?([^"]+)"?/);
    link.href = blobUrl;
    link.download = matched?.[1] || `${dataset.value?.name || `dataset-${datasetId}`}.${format}`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.URL.revokeObjectURL(blobUrl);
    message.success(`已导出 ${format.toUpperCase()} 文件`);
  } catch {
    message.error('导出失败');
  }
};

const truncate = (text: any, maxLen = 100): string => {
  if (text === null || text === undefined) return '-';
  const str = typeof text === 'string' ? text : JSON.stringify(text);
  return str.length > maxLen ? str.slice(0, maxLen) + '...' : str;
};

const formatTime = (v?: string) => (v ? new Date(v).toLocaleString('zh-CN') : '-');

const fieldByKey = (key: string): FieldDefinition | undefined =>
  fieldSchema.value.find((f) => f.name === key);

const isJsonField = (key: string): boolean => {
  const field = fieldByKey(key);
  return field ? JSON_FIELD_TYPES.has(field.type) : false;
};

const columns = computed(() => {
  const dataColumns = fieldSchema.value.map((field) => ({
    title: field.name,
    key: field.name,
    ellipsis: true,
  }));
  return [
    { title: '#', dataIndex: 'row_index', key: 'row_index', width: 60 },
    ...dataColumns,
    { title: '操作', key: 'actions', width: 80 },
  ];
});

const exportMenuItems = [
  { key: 'csv', label: '导出 CSV' },
  { key: 'json', label: '导出 JSON' },
];

const handleExportMenuClick = (info: { key: string | number }) => {
  handleExport(String(info.key) as 'csv' | 'json');
};

const rowClassName = (record: DatasetRow) =>
  (targetRowId && record.id === targetRowId) ||
  (!targetRowId && hasTargetRowIndex && record.row_index === targetRowIndex)
    ? 'dataset-row-highlight'
    : '';

const beforeUpload = (file: File) => {
  (async () => {
    try {
      const result = await api.importDataset(datasetId, file);
      const importedCount = result.imported_count ?? 0;
      const skippedDuplicates = result.skipped_duplicates ?? 0;
      message.success(
        `成功导入 ${importedCount} 条数据${skippedDuplicates ? `，去重跳过 ${skippedDuplicates} 条` : ''}`
      );
      handleImportSuccess();
    } catch {
      message.error('导入失败');
    }
  })();
  return false;
};
</script>

<template>
  <Spin :spinning="loading">
    <div style="margin-bottom: 16px">
      <Button @click="router.push('/datasets')">
        <template #icon><ArrowLeftOutlined /></template>
        返回列表
      </Button>
    </div>

    <Descriptions v-if="dataset" :column="3" style="margin-bottom: 24px">
      <template #title>
        <Space>
          <Typography.Title :level="4" style="margin: 0">{{ dataset.name }}</Typography.Title>
          <Tag color="blue">{{ dataset.sample_type }}</Tag>
        </Space>
      </template>
      <Descriptions.Item label="数据行数">{{ dataset.row_count }}</Descriptions.Item>
      <Descriptions.Item label="创建时间">{{ formatTime(dataset.created_at) }}</Descriptions.Item>
      <Descriptions.Item label="描述">{{ dataset.description || '-' }}</Descriptions.Item>
    </Descriptions>

    <div style="display: flex; justify-content: flex-end; margin-bottom: 16px; gap: 8px">
      <Dropdown :menu="{ items: exportMenuItems, onClick: handleExportMenuClick }">
        <Button>
          <template #icon><DownloadOutlined /></template>
          导出数据
        </Button>
      </Dropdown>
      <Button @click="importModalOpen = true">
        <template #icon><UploadOutlined /></template>
        导入数据
      </Button>
      <Button type="primary" @click="addRowModalOpen = true">
        <template #icon><PlusOutlined /></template>
        添加一行
      </Button>
    </div>

    <a-table
      row-key="id"
      :loading="rowsLoading"
      :columns="columns"
      :data-source="rows"
      :row-class-name="rowClassName"
      :scroll="{ x: 'max-content' }"
      :pagination="{
        current: page,
        pageSize: pageSize,
        total: total,
        showSizeChanger: true,
        showTotal: (t: number) => `共 ${t} 条`,
        onChange: (p: number, ps: number) => {
          page = p;
          pageSize = ps;
        },
      }"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key !== 'row_index' && column.key !== 'actions'">
          <template
            v-if="
              record.data && record.data[column.key] !== undefined && record.data[column.key] !== null
            "
          >
            <template v-if="isJsonField(column.key) || isJsonValue(record.data[column.key])">
              <Button
                type="link"
                size="small"
                style="padding: 0"
                @click="
                  jsonPreview = {
                    open: true,
                    title: column.key,
                    data: record.data[column.key],
                  }
                "
              >
                📋
                {{
                  Array.isArray(record.data[column.key])
                    ? `[${record.data[column.key].length} 项]`
                    : typeof record.data[column.key] === 'object'
                      ? '{...}'
                      : truncate(record.data[column.key], 40)
                }}
                点击查看
              </Button>
            </template>
            <template v-else>
              {{ truncate(record.data[column.key]) }}
            </template>
          </template>
          <template v-else>
            <Typography.Text type="secondary">-</Typography.Text>
          </template>
        </template>
        <template v-else-if="column.key === 'actions'">
          <Popconfirm title="确认删除此行？" @confirm="handleDeleteRow(record.id)">
            <Button size="small" danger>
              <template #icon><DeleteOutlined /></template>
            </Button>
          </Popconfirm>
        </template>
      </template>
    </a-table>

    <Modal
      title="添加一行数据"
      :open="addRowModalOpen"
      :confirm-loading="submitting"
      :width="600"
      ok-text="添加"
      cancel-text="取消"
      @ok="handleAddRow"
      @cancel="addRowModalOpen = false; rowFormRef?.resetFields()"
    >
      <Form ref="rowFormRef" layout="vertical" style="margin-top: 16px">
        <Form.Item
          v-for="field in fieldSchema"
          :key="field.name"
          :name="field.name"
          :rules="field.required ? [{ required: true, message: `请输入 ${field.name}` }] : []"
        >
          <template #label>
            <Space>
              <span>{{ field.name }}</span>
              <Typography.Text type="secondary" style="font-size: 12px">
                ({{ field.type }})
              </Typography.Text>
            </Space>
          </template>
          <InputNumber v-if="field.type === 'number'" style="width: 100%" />
          <Input.TextArea
            v-else-if="field.type === 'text_list'"
            :rows="3"
            placeholder="每行一项，或输入 JSON 数组"
          />
          <Input.TextArea
            v-else-if="field.type === 'conversation'"
            :rows="4"
            placeholder='JSON 格式的对话数组，如 [{"type":"human","content":"hi"}]'
          />
          <Input.TextArea
            v-else-if="field.type === 'tool_call_list'"
            :rows="3"
            placeholder="JSON 格式的工具调用列表"
          />
          <Input.TextArea v-else :rows="2" />
        </Form.Item>
      </Form>
    </Modal>

    <Modal title="JSON 数据预览" :open="jsonPreview.open" :width="720">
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
      >
{{ JSON.stringify(jsonPreview.data, null, 2) }}
      </pre>
      <template #footer>
        <Button @click="jsonPreview.open = false">关闭</Button>
      </template>
    </Modal>

    <Modal title="导入数据" :open="importModalOpen" :footer="null">
      <Upload.Dragger accept=".csv,.json" :show-upload-list="false" :before-upload="beforeUpload">
        <p class="ant-upload-drag-icon">
          <UploadOutlined style="font-size: 32px; color: #1677ff" />
        </p>
        <p class="ant-upload-text">点击或拖拽文件上传</p>
        <p class="ant-upload-hint">支持 .csv 和 .json 文件，导入时会自动去重</p>
      </Upload.Dragger>
    </Modal>
  </Spin>
</template>

<style scoped>
.dataset-row-highlight > td {
  background: #fff7e6 !important;
  box-shadow: inset 3px 0 0 #faad14;
}
</style>
