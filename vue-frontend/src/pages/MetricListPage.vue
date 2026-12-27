<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from 'ant-design-vue';
import { DeleteOutlined, EditOutlined, PlusOutlined } from '@ant-design/icons-vue';
import type { FormInstance } from 'ant-design-vue';
import type { MetricDefinition } from '../types';
import * as api from '../services/api';

const DEFAULT_REFERENCE_PROMPT = `请根据评估标准和参考答案，判断被测接口回答是否满足业务要求。

用户输入：
{user_input}

参考答案：
{reference}

评估标准：
{rubrics}

被测接口回答：
{response}

评分规则：
1. 如果回答准确覆盖参考答案中的关键要求，并符合评估标准，给 0.8 到 1.0 分。
2. 如果回答大体正确但遗漏部分关键点，给 0.5 到 0.79 分。
3. 如果回答明显偏题、违反评估标准，或缺少核心结论，给 0 到 0.49 分。
4. 理由必须指出具体满足项和缺失项。`;

const metricTypeOptions = [
  { label: '0~1 数值评分 numeric（推荐）', value: 'numeric' },
  { label: '标签判断 discrete', value: 'discrete' },
  { label: '0/1 通过判断 aspect_critic', value: 'aspect_critic' },
];

const categoryOptions = [
  { label: '通用/自定义', value: 'custom' },
  { label: 'RAG', value: 'rag' },
  { label: 'Agent', value: 'agent' },
  { label: '多轮对话', value: 'multi_turn' },
  { label: '通用', value: 'general' },
];

const typeLabelMap: Record<string, string> = {
  numeric: '数值评分',
  discrete: '离散判断',
  aspect_critic: '维度判断',
};

const metricTypeHelp: Record<
  string,
  { message: string; description: string; type: 'info' | 'warning' | 'success' }
> = {
  numeric: {
    type: 'success',
    message: '适合有分档规则的业务评分',
    description:
      '系统要求 Judge 返回 0~1 数值分。业务提示词可以写 0.8~1.0、0.5~0.79、0~0.49 这类评分规则，报告会统计平均分和指标通过率。',
  },
  discrete: {
    type: 'info',
    message: '适合固定标签结论',
    description:
      '系统要求 Judge 只能返回允许标签之一，例如 pass/fail、yes/no。业务提示词应说明每个标签的判定条件。',
  },
  aspect_critic: {
    type: 'warning',
    message: '只适合是否满足的 0/1 判断',
    description:
      '系统要求 Judge 返回 0 或 1。业务提示词不要再写 0.8~1.0 这类连续分规则，否则系统口径和业务口径会冲突。',
  },
};

const metrics = ref<MetricDefinition[]>([]);
const loading = ref(false);
const modalOpen = ref(false);
const editingMetric = ref<MetricDefinition | null>(null);
const submitting = ref(false);
const keyword = ref('');
const categoryFilter = ref<string | undefined>(undefined);
const formRef = ref<FormInstance | null>(null);
const formModel = reactive<Record<string, any>>({
  display_name: '',
  name: '',
  metric_type: 'numeric',
  category: 'custom',
  prompt: '',
  description: '',
  min_score: 0,
  max_score: 1,
  allowed_values_text: 'pass,fail',
});

const selectedType = computed(() => formModel.metric_type || 'numeric');

const fetchMetrics = async () => {
  loading.value = true;
  try {
    const data = await api.listMetrics();
    metrics.value = Array.isArray(data) ? data : [];
  } catch {
    message.error('加载指标失败');
  } finally {
    loading.value = false;
  }
};

onMounted(fetchMetrics);

const customCount = computed(() => metrics.value.filter((item) => !item.is_builtin).length);

const filteredMetrics = computed(() => {
  const normalizedKeyword = keyword.value.trim().toLowerCase();
  return metrics.value.filter((metric) => {
    if (categoryFilter.value && metric.category !== categoryFilter.value) return false;
    if (!normalizedKeyword) return true;
    return [
      metric.display_name,
      metric.name,
      metric.category,
      metric.metric_type,
      metric.is_builtin ? '内置 builtin' : '自定义 custom',
      metric.config?.description,
      metric.config?.prompt,
      metric.config?.definition,
    ]
      .filter(Boolean)
      .join(' ')
      .toLowerCase()
      .includes(normalizedKeyword);
  });
});

const metricCategoryOptions = computed(() =>
  Array.from(new Set(metrics.value.map((item) => item.category).filter(Boolean))).map(
    (category) => ({
      label: category,
      value: category,
    })
  )
);

const resetFormModel = () => {
  Object.assign(formModel, {
    display_name: '',
    name: '',
    metric_type: 'numeric',
    category: 'custom',
    prompt: '',
    description: '',
    min_score: 0,
    max_score: 1,
    allowed_values_text: 'pass,fail',
  });
};

const openCreateModal = () => {
  resetFormModel();
  editingMetric.value = null;
  Object.assign(formModel, {
    display_name: '参考答案符合度',
    name: 'reference_answer_quality',
    metric_type: 'numeric',
    category: 'custom',
    prompt: DEFAULT_REFERENCE_PROMPT,
    description: '根据参考答案和业务评估标准判断被测回答质量',
    min_score: 0,
    max_score: 1,
    allowed_values_text: 'pass,fail',
  });
  modalOpen.value = true;
};

const openEditModal = (metric: MetricDefinition) => {
  const config = metric.config || {};
  const allowedValues = config.allowed_values || [0, 1];
  resetFormModel();
  editingMetric.value = metric;
  Object.assign(formModel, {
    display_name: metric.display_name,
    name: metric.name,
    metric_type: metric.metric_type,
    category: metric.category || 'custom',
    prompt: config.prompt || config.definition || config.description || '',
    description: config.description || '',
    min_score: Array.isArray(allowedValues) ? allowedValues[0] : 0,
    max_score: Array.isArray(allowedValues) ? allowedValues[1] : 1,
    allowed_values_text: Array.isArray(allowedValues) ? allowedValues.join(',') : 'pass,fail',
  });
  modalOpen.value = true;
};

const handleSubmit = async () => {
  try {
    await formRef.value?.validate();
    submitting.value = true;
    const metricType = formModel.metric_type;
    const config =
      metricType === 'numeric'
        ? {
            prompt: formModel.prompt,
            description: formModel.description,
            allowed_values: [Number(formModel.min_score ?? 0), Number(formModel.max_score ?? 1)],
          }
        : metricType === 'discrete'
          ? {
              prompt: formModel.prompt,
              description: formModel.description,
              allowed_values: String(formModel.allowed_values_text || 'pass,fail')
                .split(',')
                .map((item: string) => item.trim())
                .filter(Boolean),
            }
          : {
              definition: formModel.prompt,
              description: formModel.description,
            };

    const payload = {
      name: formModel.name,
      display_name: formModel.display_name,
      metric_type: metricType,
      category: formModel.category,
      config,
    };
    if (editingMetric.value) {
      await api.updateMetric(editingMetric.value.id, payload);
      message.success('指标已更新，后续新评测会使用最新配置');
    } else {
      await api.createMetric(payload);
      message.success('指标已创建，可在场景管理中选择使用');
    }
    modalOpen.value = false;
    editingMetric.value = null;
    resetFormModel();
    fetchMetrics();
  } catch (error: any) {
    const detail = error?.response?.data?.detail;
    message.error(detail === 'Metric name already exists' ? '指标唯一标识已存在' : '保存指标失败');
  } finally {
    submitting.value = false;
  }
};

const handleDelete = async (metric: MetricDefinition) => {
  try {
    await api.deleteMetric(metric.id);
    message.success('指标已删除');
    fetchMetrics();
  } catch {
    message.error('删除失败：内置指标或已被场景引用的指标不能删除');
  }
};

const currentAlert = computed(
  () => metricTypeHelp[selectedType.value] || metricTypeHelp.numeric
);

const BRACE_VARS = '{user_input}、{reference}、{rubrics}、{response}';

const columns = [
  { title: '指标', key: 'metric', width: 260 },
  { title: '类型', dataIndex: 'metric_type', key: 'metric_type', width: 140 },
  { title: '分类', dataIndex: 'category', key: 'category', width: 120 },
  { title: '评分提示/定义', key: 'prompt' },
  { title: '操作', key: 'actions', width: 190 },
];
</script>

<template>
  <Spin :spinning="loading">
    <div style="display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 16px">
      <div>
        <Typography.Title :level="4" style="margin-bottom: 4px">指标管理</Typography.Title>
        <Typography.Text type="secondary">
          管理可复用的评测指标和默认评分规则。场景管理可按业务需要覆盖这里的默认规则。
        </Typography.Text>
      </div>
      <Button type="primary" @click="openCreateModal">
        <template #icon><PlusOutlined /></template>
        新建自定义指标
      </Button>
    </div>

    <Alert
      type="info"
      show-icon
      style="margin-bottom: 16px"
      message="这里维护指标默认评分规则"
      :description="`默认评分规则适合放稳定、通用、可复用的判断标准。数值评分会自动参与平均分、通过率、失败样本和基线对比统计。当前共有 ${metrics.length} 个指标，其中 ${customCount} 个自定义指标。提示词支持 ${BRACE_VARS} 等变量。`"
    />

    <Card>
      <Space wrap style="margin-bottom: 16px">
        <Input.Search
          allow-clear
          placeholder="搜索展示名、唯一标识、分类、类型、说明"
          style="width: 360px"
          v-model:value="keyword"
        />
        <Select
          allow-clear
          placeholder="按分类筛选"
          style="width: 180px"
          v-model:value="categoryFilter"
          :options="metricCategoryOptions"
        />
        <Typography.Text type="secondary">
          当前显示 {{ filteredMetrics.length }} / {{ metrics.length }} 个指标
        </Typography.Text>
      </Space>
      <a-table
        row-key="id"
        :columns="columns"
        :data-source="filteredMetrics"
        :pagination="{ pageSize: 10, showTotal: (t: number) => `共 ${t} 个指标` }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'metric'">
            <Space direction="vertical" :size="0">
              <Space>
                <Typography.Text strong>{{ record.display_name }}</Typography.Text>
                <Tag :color="record.is_builtin ? 'blue' : 'purple'">
                  {{ record.is_builtin ? '内置' : '自定义' }}
                </Tag>
              </Space>
              <Typography.Text type="secondary" style="font-size: 12px">{{ record.name }}</Typography.Text>
            </Space>
          </template>
          <template v-else-if="column.key === 'metric_type'">
            <Tag>{{ typeLabelMap[record.metric_type] || record.metric_type }}</Tag>
          </template>
          <template v-else-if="column.key === 'category'">
            <Tag color="geekblue">{{ record.category || '-' }}</Tag>
          </template>
          <template v-else-if="column.key === 'prompt'">
            <Typography.Paragraph
              :ellipsis="{ rows: 2, expandable: true, symbol: '展开' }"
              style="margin-bottom: 0"
            >
              {{ record.config?.prompt || record.config?.definition || record.config?.description || '-' }}
            </Typography.Paragraph>
          </template>
          <template v-else-if="column.key === 'actions'">
            <template v-if="record.is_builtin">
              <Typography.Text type="secondary">不可删除</Typography.Text>
            </template>
            <template v-else>
              <Space>
                <Button size="small" @click="openEditModal(record)">
                  <template #icon><EditOutlined /></template>
                  编辑
                </Button>
                <Popconfirm title="确认删除此自定义指标？" @confirm="handleDelete(record)">
                  <Button size="small" danger>
                    <template #icon><DeleteOutlined /></template>
                    删除
                  </Button>
                </Popconfirm>
              </Space>
            </template>
          </template>
        </template>
      </a-table>
    </Card>

    <Modal
      :open="modalOpen"
      :title="editingMetric ? '编辑自定义指标' : '新建自定义指标'"
      :width="920"
      :confirm-loading="submitting"
      :destroy-on-close="true"
      @ok="handleSubmit"
      @cancel="modalOpen = false; editingMetric = null"
    >
      <Form ref="formRef" :model="formModel" layout="vertical">
        <Space align="start" style="width: 100%" :size="16">
          <Form.Item
            name="display_name"
            label="展示名称"
            :rules="[{ required: true, message: '请填写展示名称' }]"
            style="width: 260px"
          >
            <Input v-model:value="formModel.display_name" placeholder="参考答案符合度" />
          </Form.Item>
          <Form.Item
            name="name"
            label="唯一标识"
            :rules="[
              { required: true, message: '请填写唯一标识' },
              { pattern: /^[a-z][a-z0-9_]*$/, message: '仅支持小写字母、数字、下划线，且以字母开头' },
            ]"
            style="width: 260px"
          >
            <Input v-model:value="formModel.name" placeholder="reference_answer_quality" />
          </Form.Item>
          <Form.Item
            name="metric_type"
            label="指标类型"
            :rules="[{ required: true }]"
            style="width: 220px"
          >
            <Select v-model:value="formModel.metric_type" :options="metricTypeOptions" />
          </Form.Item>
        </Space>

        <Alert
          :type="currentAlert.type"
          show-icon
          style="margin-bottom: 16px"
          :message="currentAlert.message"
          :description="currentAlert.description"
        />

        <Space align="start" style="width: 100%" :size="16">
          <Form.Item name="category" label="适用分类" :rules="[{ required: true }]" style="width: 220px">
            <Select v-model:value="formModel.category" :options="categoryOptions" />
          </Form.Item>
          <Form.Item name="description" label="说明" style="flex: 1">
            <Input v-model:value="formModel.description" placeholder="用于报告展示和业务理解" />
          </Form.Item>
        </Space>

        <Space v-if="selectedType === 'numeric'" align="start" :size="16">
          <Form.Item name="min_score" label="最低分" :rules="[{ required: true }]" style="width: 140px">
            <Input v-model:value="formModel.min_score" type="number" />
          </Form.Item>
          <Form.Item name="max_score" label="最高分" :rules="[{ required: true }]" style="width: 140px">
            <Input v-model:value="formModel.max_score" type="number" />
          </Form.Item>
        </Space>

        <Form.Item v-if="selectedType === 'discrete'" name="allowed_values_text" label="允许标签">
          <Input v-model:value="formModel.allowed_values_text" placeholder="pass,fail" />
        </Form.Item>

        <Form.Item
          name="prompt"
          :label="selectedType === 'aspect_critic' ? '默认判断定义' : '默认评分规则'"
          extra="这是指标的默认规则；在场景管理里留空时会使用这里的规则，填写场景覆盖规则时会被替代。"
          :rules="[{ required: true, message: '请填写默认评分规则' }]"
        >
          <Input.TextArea
            v-model:value="formModel.prompt"
            :auto-size="{ minRows: 12, maxRows: 20 }"
          />
        </Form.Item>

        <Alert
          type="success"
          show-icon
          message="变量说明"
          :description="`提示词支持使用 ${BRACE_VARS} 等字段变量。接口实时评测会先调用被测接口得到 response，再交给该指标评分。`"
        />
      </Form>
    </Modal>
  </Spin>
</template>
