<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Drawer,
  Form,
  Input,
  InputNumber,
  Modal,
  Row,
  Select,
  Space,
  Statistic,
  Tag,
  Typography,
  message,
} from 'ant-design-vue';
import {
  CheckCircleOutlined,
  CloseCircleOutlined,
  ExperimentOutlined,
  MinusCircleOutlined,
  PlayCircleOutlined,
  TrophyOutlined,
} from '@ant-design/icons-vue';
import type { FormInstance } from 'ant-design-vue';
import type {
  BlindTestRowResult,
  BlindTestSummary,
  BlindTestTask,
  Dataset,
  LLMConfig,
  PaginatedResponse,
} from '../types';
import * as api from '../services/api';

const statusColorMap: Record<string, string> = {
  pending: 'blue',
  running: 'orange',
  completed: 'green',
  failed: 'red',
  cancelled: 'default',
};

const DEFAULT_ENDPOINT_BODY = '{\n  "question": "{{question}}"\n}';
const DEFAULT_BLIND_TEST_ENDPOINT_URL = 'https://example.com/chat/completions';
const DEFAULT_BLIND_TEST_AUTHORIZATION = 'Bearer xxx';
const DEFAULT_BLIND_TEST_HEADERS =
  '{\n  "origin": "https://example.com",\n  "X-App-Id": "xxx",\n  "referer": "https://example.com/"\n}';
const DEFAULT_BLIND_TEST_BODY =
  '{\n  "question": "{{question}}",\n  "kb_codes": [],\n  "payload": {\n    "files": []\n  }\n}';

type TargetFieldPrefix = 'target_a' | 'target_b';

const BRACE_QUESTION = '{{question}}';

const tasks = ref<BlindTestTask[]>([]);
const datasets = ref<Dataset[]>([]);
const llmConfigs = ref<LLMConfig[]>([]);
const loading = ref(false);
const createOpen = ref(false);
const detailTask = ref<BlindTestTask | null>(null);
const detailSummary = ref<BlindTestSummary | null>(null);
const detailRows = ref<BlindTestRowResult[]>([]);
const detailRowsTotal = ref(0);
const detailPage = ref(1);
const detailPageSize = ref(10);
const detailStatus = ref<string | undefined>(undefined);
const judgeRow = ref<BlindTestRowResult | null>(null);
const voteNote = ref('');
const submitting = ref(false);
const detailLoading = ref(false);
const testingTarget = ref<TargetFieldPrefix | null>(null);
const formRef = ref<FormInstance | null>(null);

const defaultTestQuestion = '五一我是去广东玩好还是去重庆玩比较好，给一个建议';
const targetTestQuestion = reactive<Record<TargetFieldPrefix, string>>({
  target_a: defaultTestQuestion,
  target_b: defaultTestQuestion,
});

const defaultTarget = (): Record<string, any> => ({
  target_type: 'llm_config',
  name: '',
  llm_config_id: undefined,
  endpoint_url: DEFAULT_BLIND_TEST_ENDPOINT_URL,
  transport_mode: 'sse',
  authorization: DEFAULT_BLIND_TEST_AUTHORIZATION,
  extra_headers: DEFAULT_BLIND_TEST_HEADERS,
  request_body_template: DEFAULT_BLIND_TEST_BODY,
});

const formModel = reactive<Record<string, any>>({
  name: '',
  dataset_id: undefined,
  sample_limit: undefined,
  target_a: defaultTarget(),
  target_b: defaultTarget(),
});

let pollTimer: number | null = null;
let detailTimer: number | null = null;

const fetchBaseData = async () => {
  loading.value = true;
  try {
    const [taskData, datasetData, llmData] = await Promise.all([
      api.listBlindTests(),
      api.listDatasets(),
      api.listLLMConfigs(),
    ]);
    tasks.value = Array.isArray(taskData) ? taskData : [];
    datasets.value = Array.isArray(datasetData) ? datasetData : [];
    llmConfigs.value = Array.isArray(llmData) ? llmData : [];
  } catch {
    message.error('加载人工盲测数据失败');
  } finally {
    loading.value = false;
  }
};

onMounted(fetchBaseData);

watch(
  tasks,
  (list) => {
    if (pollTimer) {
      window.clearInterval(pollTimer);
      pollTimer = null;
    }
    if (list.some((task) => task.status === 'pending' || task.status === 'running')) {
      pollTimer = window.setInterval(fetchBaseData, 1200);
    }
  },
  { deep: true }
);

const loadTaskDetail = async (
  taskId: number,
  nextPage = detailPage.value,
  nextPageSize = detailPageSize.value,
  nextStatus = detailStatus.value
) => {
  detailLoading.value = true;
  try {
    const [task, summary, rows] = await Promise.all([
      api.getBlindTest(taskId),
      api.getBlindTestSummary(taskId),
      api.getBlindTestRows(taskId, nextPage, nextPageSize, nextStatus),
    ]);
    detailTask.value = task;
    detailSummary.value = summary;
    detailRows.value = (rows as PaginatedResponse<BlindTestRowResult>).items || [];
    detailRowsTotal.value = (rows as PaginatedResponse<BlindTestRowResult>).total || 0;
  } catch {
    message.error('加载盲测任务详情失败');
  } finally {
    detailLoading.value = false;
  }
};

watch(
  [() => detailTask.value?.id, detailPage, detailPageSize, detailStatus],
  ([taskId]) => {
    if (!taskId) return;
    loadTaskDetail(taskId, detailPage.value, detailPageSize.value, detailStatus.value);
  }
);

watch(
  detailTask,
  (task) => {
    if (detailTimer) {
      window.clearInterval(detailTimer);
      detailTimer = null;
    }
    if (task && ['pending', 'running'].includes(task.status)) {
      detailTimer = window.setInterval(() => {
        loadTaskDetail(task.id, detailPage.value, detailPageSize.value, detailStatus.value);
      }, 1200);
    }
  }
);

onBeforeUnmount(() => {
  if (pollTimer) window.clearInterval(pollTimer);
  if (detailTimer) window.clearInterval(detailTimer);
});

const selectedDataset = computed(() =>
  datasets.value.find((item) => item.id === formModel.dataset_id)
);

const datasetHasUserInput = computed(() => {
  const fields = new Set((selectedDataset.value?.field_schema || []).map((field) => field.name));
  return fields.has('user_input');
});

const targetTypeOptions = [
  { label: '模型配置', value: 'llm_config' },
  { label: 'Chat 接口', value: 'endpoint' },
];

const transportOptions = [
  { label: '普通 JSON', value: 'json' },
  { label: 'SSE 流式', value: 'sse' },
];

const llmConfigOptions = computed(() =>
  llmConfigs.value.map((item) => ({
    label: `${item.name} / ${item.model_name}`,
    value: item.id,
  }))
);

const datasetOptions = computed(() =>
  datasets.value.map((item) => ({
    label: `${item.name} (${item.sample_type}, ${item.row_count} 条)`,
    value: item.id,
  }))
);

const handleTestTarget = async (prefix: TargetFieldPrefix) => {
  try {
    const target = formModel[prefix];
    const targetType = target.target_type || 'llm_config';
    const requiredPaths =
      targetType === 'llm_config'
        ? ['name', 'llm_config_id']
        : ['name', 'endpoint_url', 'request_body_template'];
    const missing = requiredPaths.filter((p) => {
      const v = target[p];
      return v === undefined || v === null || String(v).trim() === '';
    });
    if (missing.length > 0) {
      message.error('请先补全当前对比对象的必填配置');
      return;
    }
    testingTarget.value = prefix;
    const result = await api.testBlindTestTarget({
      target: {
        target_type: targetType,
        name: target.name,
        llm_config_id: target.llm_config_id,
        endpoint_url: target.endpoint_url,
        transport_mode: target.transport_mode || 'json',
        authorization: target.authorization || '',
        extra_headers: target.extra_headers || '{}',
        request_body_template: target.request_body_template || DEFAULT_ENDPOINT_BODY,
        response_mode: 'answer_only',
      },
      test_question: targetTestQuestion[prefix],
    });
    if (result.success) {
      Modal.success({
        width: 720,
        title: `${prefix === 'target_a' ? '对比对象 A' : '对比对象 B'} 测试成功`,
        content: () =>
          h('div', null, [
            h('div', { style: { marginBottom: 8 } }, `测试问题：${targetTestQuestion[prefix]}`),
            h(
              'pre',
              { style: { maxHeight: 280, overflow: 'auto', whiteSpace: 'pre-wrap' } },
              result.answer_preview || '接口可达，但未返回可展示的回答'
            ),
          ]),
      });
    } else {
      message.error(`测试失败: ${result.message}`);
    }
  } catch {
    message.error('请先补全当前对比对象的必填配置');
  } finally {
    testingTarget.value = null;
  }
};

const handleCreate = async () => {
  try {
    await formRef.value?.validate();
    if (!datasetHasUserInput.value) {
      message.error('盲测数据集必须包含 user_input 字段');
      return;
    }
    submitting.value = true;
    await api.createBlindTest({
      name: formModel.name,
      dataset_id: formModel.dataset_id,
      sample_limit: formModel.sample_limit || null,
      target_a: formModel.target_a,
      target_b: formModel.target_b,
    });
    message.success('人工盲测任务已创建，正在后台生成 A/B 回答');
    createOpen.value = false;
    Object.assign(formModel, {
      name: '',
      dataset_id: undefined,
      sample_limit: undefined,
      target_a: defaultTarget(),
      target_b: defaultTarget(),
    });
    fetchBaseData();
  } catch {
    message.error('创建盲测任务失败');
  } finally {
    submitting.value = false;
  }
};

const handleVote = async (vote: 'left' | 'right' | 'tie' | 'both_bad') => {
  if (!detailTask.value || !judgeRow.value) return;
  try {
    await api.voteBlindTestRow(detailTask.value.id, judgeRow.value.id, {
      vote,
      vote_note: voteNote.value || undefined,
    });
    message.success('已记录人工判断');
    judgeRow.value = null;
    voteNote.value = '';
    loadTaskDetail(detailTask.value.id, detailPage.value, detailPageSize.value, detailStatus.value);
  } catch {
    message.error('提交投票失败');
  }
};

const handleCancelTask = async (record: BlindTestTask) => {
  try {
    await api.cancelBlindTest(record.id);
    message.success('已取消盲测任务');
    fetchBaseData();
    if (detailTask.value?.id === record.id) {
      loadTaskDetail(record.id);
    }
  } catch {
    message.error('取消盲测任务失败');
  }
};

const openDetail = (record: BlindTestTask) => {
  detailTask.value = record;
  detailPage.value = 1;
  detailStatus.value = undefined;
};

const datasetName = (record: BlindTestTask) =>
  record.dataset?.name ||
  datasets.value.find((item) => item.id === record.dataset_id)?.name ||
  '-';

const taskColumns = [
  { title: '任务名称', dataIndex: 'name', key: 'name', width: 200 },
  { title: '数据集', key: 'dataset' },
  { title: '对比对象', key: 'targets' },
  { title: '状态', dataIndex: 'status', key: 'status', width: 110 },
  { title: '进度', key: 'progress', width: 160 },
  { title: '已投票', key: 'voted_rows', width: 90 },
  { title: '操作', key: 'actions', width: 180 },
];

const voteLabelMap: Record<string, string> = {
  left: '左侧更好',
  right: '右侧更好',
  tie: '都好',
  both_bad: '都不好',
  skip: '跳过',
};

const rowColumns = [
  { title: '#', dataIndex: 'row_index', key: 'row_index', width: 60 },
  { title: '问题', key: 'question' },
  { title: '答案状态', key: 'answerStatus', width: 150 },
  { title: '人工判断', key: 'vote', width: 130 },
  { title: '去盲结果', key: 'winner', width: 220 },
  { title: '操作', key: 'actions', width: 100 },
];

const questionPreview = (record: BlindTestRowResult) => {
  const userInput = record.dataset_row?.data?.user_input;
  return typeof userInput === 'string' ? userInput : JSON.stringify(userInput, null, 2);
};

const answerStatusTag = (record: BlindTestRowResult) => {
  const okA = !!record.answer_a;
  const okB = !!record.answer_b;
  if (okA && okB) return { color: 'green', text: '已就绪' };
  if (record.answer_a_error || record.answer_b_error) return { color: 'warning', text: '部分失败' };
  return { color: 'blue', text: '生成中' };
};

const displayedSlot = (record: BlindTestRowResult, side: 'left' | 'right') =>
  record.display_order?.[side === 'left' ? 0 : 1] || 'a';

const displayedAnswer = (record: BlindTestRowResult, side: 'left' | 'right') => {
  const slot = displayedSlot(record, side);
  return {
    text: slot === 'a' ? record.answer_a : record.answer_b,
    error: slot === 'a' ? record.answer_a_error : record.answer_b_error,
  };
};

const winnerOf = (record: BlindTestRowResult): string => {
  const leftSlotRaw = record.display_order?.[0] || 'a';
  if (record.vote === 'left') return leftSlotRaw;
  return leftSlotRaw === 'a' ? 'b' : 'a';
};

const detailStatusOptions = [
  { label: '只看待投票', value: 'pending_vote' },
  { label: '只看已投票', value: 'voted' },
  { label: '只看已生成', value: 'ready' },
];

const targetCards: { prefix: TargetFieldPrefix; label: string }[] = [
  { prefix: 'target_a', label: '对比对象 A' },
  { prefix: 'target_b', label: '对比对象 B' },
];

const displaySides: ('left' | 'right')[] = ['left', 'right'];
</script>

<template>
  <div>
    <Space style="width: 100%; justify-content: space-between; margin-bottom: 16px">
      <div>
        <Typography.Title :level="4" style="margin-bottom: 4px">人工盲测</Typography.Title>
        <Typography.Text type="secondary">
          同一批样本下比较两个应答端，既支持模型对比，也支持 Chat 接口 A/B。
        </Typography.Text>
      </div>
      <Button type="primary" @click="createOpen = true">
        <template #icon><PlayCircleOutlined /></template>
        创建盲测任务
      </Button>
    </Space>

    <Alert
      style="margin-bottom: 16px"
      type="info"
      show-icon
      message="推荐用法"
      description="先用离线评测筛出关键数据集，再用人工盲测比较两个模型或新旧接口。自动评测看分数，人工盲测看体感和业务可接受度，两条线一起用最稳。"
    />

    <a-table
      :loading="loading"
      :data-source="tasks"
      :columns="taskColumns"
      row-key="id"
      :pagination="false"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'dataset'">
          {{ datasetName(record) }}
        </template>
        <template v-else-if="column.key === 'targets'">
          <Space direction="vertical" :size="0">
            <Typography.Text>A：{{ record.target_a?.name || '-' }}</Typography.Text>
            <Typography.Text>B：{{ record.target_b?.name || '-' }}</Typography.Text>
          </Space>
        </template>
        <template v-else-if="column.key === 'status'">
          <Tag :color="statusColorMap[record.status] || 'default'">{{ record.status }}</Tag>
        </template>
        <template v-else-if="column.key === 'progress'">
          <Space direction="vertical" :size="0" style="width: 100%">
            <Typography.Text type="secondary">
              {{ record.completed_rows }}/{{ record.total_rows || 0 }}
            </Typography.Text>
            <div style="width: 120px; height: 8px; background: #f0f0f0; border-radius: 999px">
              <div
                :style="{
                  width: `${Math.round((record.progress || 0) * 100)}%`,
                  height: '100%',
                  background: record.status === 'completed' ? '#52c41a' : '#1677ff',
                  borderRadius: '999px',
                }"
              />
            </div>
          </Space>
        </template>
        <template v-else-if="column.key === 'voted_rows'">
          {{ record.voted_rows }}/{{ record.total_rows || 0 }}
        </template>
        <template v-else-if="column.key === 'actions'">
          <Space>
            <Button type="link" @click="openDetail(record)">查看</Button>
            <Button
              v-if="['pending', 'running'].includes(record.status)"
              type="link"
              danger
              @click="handleCancelTask(record)"
            >
              取消
            </Button>
          </Space>
        </template>
      </template>
    </a-table>

    <Modal
      :open="createOpen"
      title="创建人工盲测任务"
      :width="920"
      :confirm-loading="submitting"
      :destroy-on-close="true"
      ok-text="创建"
      cancel-text="取消"
      @ok="handleCreate"
      @cancel="createOpen = false"
    >
      <Form ref="formRef" :model="formModel" layout="vertical">
        <Row :gutter="16">
          <Col :span="12">
            <Form.Item
              name="name"
              label="任务名称"
              :rules="[{ required: true, message: '请填写任务名称' }]"
            >
              <Input v-model:value="formModel.name" placeholder="例如：RAG 新旧版本主观对比" />
            </Form.Item>
          </Col>
          <Col :span="8">
            <Form.Item
              name="dataset_id"
              label="数据集"
              :rules="[{ required: true, message: '请选择数据集' }]"
            >
              <Select
                v-model:value="formModel.dataset_id"
                show-search
                option-filter-prop="label"
                :options="datasetOptions"
              />
            </Form.Item>
          </Col>
          <Col :span="4">
            <Form.Item name="sample_limit" label="抽样条数">
              <InputNumber
                v-model:value="formModel.sample_limit"
                :min="1"
                :max="500"
                style="width: 100%"
                placeholder="留空=全量"
              />
            </Form.Item>
          </Col>
        </Row>

        <Alert
          v-if="selectedDataset && !datasetHasUserInput"
          type="warning"
          show-icon
          style="margin-bottom: 16px"
          message="当前数据集缺少 user_input 字段"
          description="盲测要基于问题/对话去分别请求 A/B 两个应答端，所以数据集必须包含 user_input。"
        />

        <Row :gutter="16">
          <Col
            v-for="card in targetCards"
            :key="card.prefix"
            :span="12"
          >
            <Card size="small" :title="card.label" style="margin-bottom: 16px">
              <Form.Item
                :name="[card.prefix, 'target_type']"
                label="类型"
                :rules="[{ required: true }]"
              >
                <Select
                  v-model:value="formModel[card.prefix].target_type"
                  :options="targetTypeOptions"
                />
              </Form.Item>
              <Form.Item
                :name="[card.prefix, 'name']"
                label="展示名称"
                :rules="[{ required: true, message: '请填写展示名称' }]"
              >
                <Input
                  v-model:value="formModel[card.prefix].name"
                  :placeholder="formModel[card.prefix].target_type === 'llm_config' ? '例如：GPT-4.1 基线' : '例如：RAG 新版本'"
                />
              </Form.Item>
              <template v-if="formModel[card.prefix].target_type === 'llm_config'">
                <Form.Item
                  :name="[card.prefix, 'llm_config_id']"
                  label="LLM 配置"
                  :rules="[{ required: true, message: '请选择模型配置' }]"
                >
                  <Select
                    v-model:value="formModel[card.prefix].llm_config_id"
                    show-search
                    option-filter-prop="label"
                    :options="llmConfigOptions"
                  />
                </Form.Item>
              </template>
              <template v-else>
                <Form.Item
                  :name="[card.prefix, 'endpoint_url']"
                  label="接口地址"
                  :rules="[{ required: true, message: '请填写接口地址' }]"
                >
                  <Input
                    v-model:value="formModel[card.prefix].endpoint_url"
                    placeholder="https://example.com/chat"
                  />
                </Form.Item>
                <Form.Item :name="[card.prefix, 'transport_mode']" label="返回方式">
                  <Select
                    v-model:value="formModel[card.prefix].transport_mode"
                    :options="transportOptions"
                  />
                </Form.Item>
                <Form.Item :name="[card.prefix, 'authorization']" label="Authorization">
                  <Input
                    v-model:value="formModel[card.prefix].authorization"
                    placeholder="Bearer ... / AT-..."
                  />
                </Form.Item>
                <Form.Item :name="[card.prefix, 'extra_headers']" label="附加 Headers(JSON)">
                  <Input.TextArea
                    v-model:value="formModel[card.prefix].extra_headers"
                    :auto-size="{ minRows: 3, maxRows: 6 }"
                  />
                </Form.Item>
                <Form.Item
                  :name="[card.prefix, 'request_body_template']"
                  label="请求体模板(JSON)"
                  :rules="[{ required: true, message: '请填写请求体模板' }]"
                >
                  <Input.TextArea
                    v-model:value="formModel[card.prefix].request_body_template"
                    :auto-size="{ minRows: 5, maxRows: 10 }"
                    :placeholder="`例如使用 ${BRACE_QUESTION} 占位`"
                  />
                </Form.Item>
                <Card size="small" type="inner" title="接口连通性测试">
                  <Space direction="vertical" style="width: 100%" :size="10">
                    <Input.TextArea
                      v-model:value="targetTestQuestion[card.prefix]"
                      :auto-size="{ minRows: 2, maxRows: 4 }"
                      placeholder="输入一条测试问题"
                    />
                    <Button
                      :loading="testingTarget === card.prefix"
                      @click="handleTestTarget(card.prefix)"
                    >
                      <template #icon><ExperimentOutlined /></template>
                      测试接口
                    </Button>
                  </Space>
                </Card>
              </template>
            </Card>
          </Col>
        </Row>
      </Form>
    </Modal>

    <Drawer
      :open="!!detailTask"
      :title="detailTask ? `盲测任务：${detailTask.name}` : '盲测任务'"
      :width="1080"
      :destroy-on-close="true"
      @close="detailTask = null"
    >
      <template v-if="detailTask">
        <Descriptions bordered size="small" :column="2" style="margin-bottom: 16px">
          <Descriptions.Item label="状态">
            <Tag :color="statusColorMap[detailTask.status] || 'default'">{{ detailTask.status }}</Tag>
          </Descriptions.Item>
          <Descriptions.Item label="数据集">{{ detailTask.dataset?.name || '-' }}</Descriptions.Item>
          <Descriptions.Item label="对比对象 A">{{ detailTask.target_a?.name || '-' }}</Descriptions.Item>
          <Descriptions.Item label="对比对象 B">{{ detailTask.target_b?.name || '-' }}</Descriptions.Item>
          <Descriptions.Item label="已生成">
            {{ detailTask.completed_rows }}/{{ detailTask.total_rows || 0 }}
          </Descriptions.Item>
          <Descriptions.Item label="已投票">
            {{ detailTask.voted_rows }}/{{ detailTask.total_rows || 0 }}
          </Descriptions.Item>
        </Descriptions>

        <template v-if="detailSummary">
          <Alert
            type="info"
            show-icon
            style="margin-bottom: 16px"
            message="这里的 A/B 胜出是去盲后的真实归属"
            description="人工判断时你看到的是“左侧 / 右侧”，但每条样本会随机交换展示顺序。所以左侧更好、右侧更好只是当时的位置；汇总里的 A 胜 / B 胜 是去盲后还原出来的真实结果。"
          />
          <Row :gutter="16" style="margin-bottom: 16px">
            <Col :span="4">
              <Card><Statistic title="总样本" :value="detailSummary.total_count" /></Card>
            </Col>
            <Col :span="4">
              <Card>
                <Statistic title="A 胜" :value="detailSummary.model_a_wins">
                  <template #prefix><TrophyOutlined /></template>
                </Statistic>
              </Card>
            </Col>
            <Col :span="4">
              <Card>
                <Statistic title="B 胜" :value="detailSummary.model_b_wins">
                  <template #prefix><TrophyOutlined /></template>
                </Statistic>
              </Card>
            </Col>
            <Col :span="4">
              <Card>
                <Statistic title="都好" :value="detailSummary.ties">
                  <template #prefix><CheckCircleOutlined /></template>
                </Statistic>
              </Card>
            </Col>
            <Col :span="4">
              <Card>
                <Statistic title="都不好" :value="detailSummary.both_bad">
                  <template #prefix><CloseCircleOutlined /></template>
                </Statistic>
              </Card>
            </Col>
            <Col :span="4">
              <Card>
                <Statistic title="待投票" :value="detailSummary.pending_vote_count">
                  <template #prefix><MinusCircleOutlined /></template>
                </Statistic>
              </Card>
            </Col>
          </Row>
        </template>

        <Alert
          v-if="detailTask.error_message"
          type="warning"
          show-icon
          style="margin-bottom: 16px"
          :message="detailTask.error_message"
        />

        <Space style="margin-bottom: 12px">
          <Select
            allow-clear
            placeholder="筛选状态"
            style="width: 180px"
            :value="detailStatus"
            :options="detailStatusOptions"
            @change="(v: any) => { detailStatus = v || undefined; detailPage = 1; }"
          />
        </Space>

        <a-table
          :loading="detailLoading"
          row-key="id"
          :data-source="detailRows"
          :columns="rowColumns"
          :pagination="{
            current: detailPage,
            pageSize: detailPageSize,
            total: detailRowsTotal,
            onChange: (nextPage: number, nextPageSize: number) => {
              detailPage = nextPage;
              detailPageSize = nextPageSize;
            },
          }"
        >
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'question'">
              <Typography.Paragraph
                :ellipsis="{ rows: 2, expandable: true, symbol: '展开' }"
                style="margin-bottom: 0; max-width: 480px"
              >
                {{ questionPreview(record) }}
              </Typography.Paragraph>
            </template>
            <template v-else-if="column.key === 'answerStatus'">
              <Tag :color="answerStatusTag(record).color">{{ answerStatusTag(record).text }}</Tag>
            </template>
            <template v-else-if="column.key === 'vote'">
              <Tag v-if="record.vote" color="purple">{{ voteLabelMap[record.vote] || record.vote }}</Tag>
              <Typography.Text v-else type="secondary">待判断</Typography.Text>
            </template>
            <template v-else-if="column.key === 'winner'">
              <template v-if="!record.vote">
                <Typography.Text type="secondary">-</Typography.Text>
              </template>
              <template v-else>
                <Space direction="vertical" :size="0">
                  <Tag v-if="record.vote === 'tie'" color="success">A / B 都好</Tag>
                  <Tag v-else-if="record.vote === 'both_bad'" color="error">A / B 都不好</Tag>
                  <Tag v-else :color="winnerOf(record) === 'a' ? 'blue' : 'geekblue'">
                    {{ winnerOf(record).toUpperCase() }} 胜
                  </Tag>
                  <Typography.Text type="secondary" style="font-size: 12px">
                    本条左侧={{ displayedSlot(record, 'left') }}，右侧={{ displayedSlot(record, 'right') }}
                  </Typography.Text>
                </Space>
              </template>
            </template>
            <template v-else-if="column.key === 'actions'">
              <Button
                type="link"
                :disabled="!record.answer_a && !record.answer_b"
                @click="
                  judgeRow = record;
                  voteNote = record.vote_note || '';
                "
              >
                {{ record.vote ? '重判' : '评判' }}
              </Button>
            </template>
          </template>
        </a-table>
      </template>
    </Drawer>

    <Modal
      :open="!!judgeRow"
      :title="judgeRow ? `样本 #${judgeRow.row_index}` : '人工评判'"
      :width="1000"
      :footer="null"
      :destroy-on-close="true"
      @cancel="judgeRow = null"
    >
      <template v-if="judgeRow">
        <Space direction="vertical" :size="16" style="width: 100%">
          <Card size="small" title="测试输入">
            <Typography.Paragraph style="white-space: pre-wrap; margin-bottom: 0">
              {{ questionPreview(judgeRow) }}
            </Typography.Paragraph>
          </Card>
          <Alert
            type="info"
            show-icon
            message="当前是盲测视角"
            description="这里的“左侧 / 右侧”只是展示位置，不代表 A / B。提交后系统会根据本条样本的随机顺序还原真实的 A/B 胜出结果。"
          />
          <Row :gutter="16">
            <Col v-for="side in displaySides" :key="side" :span="12">
              <Card
                size="small"
                :title="side === 'left' ? '回答甲' : '回答乙'"
              >
                <template #extra>
                  <Tag v-if="displayedAnswer(judgeRow, side).error" color="warning">生成失败</Tag>
                  <Tag v-else color="blue">盲测中</Tag>
                </template>
                <Alert
                  v-if="displayedAnswer(judgeRow, side).error"
                  type="warning"
                  show-icon
                  :message="displayedAnswer(judgeRow, side).error"
                />
                <Typography.Paragraph
                  v-else
                  style="white-space: pre-wrap; margin-bottom: 0"
                >
                  {{ displayedAnswer(judgeRow, side).text || '暂无回答' }}
                </Typography.Paragraph>
              </Card>
            </Col>
          </Row>
          <Input.TextArea
            v-model:value="voteNote"
            placeholder="可选：记录你为什么这么判断，例如“左侧更完整，但略啰嗦”"
            :auto-size="{ minRows: 3, maxRows: 6 }"
          />
          <div style="display: flex; justify-content: center; margin-top: 8px">
            <Space :size="20" wrap>
              <Button type="primary" size="large" @click="handleVote('left')">左侧更好</Button>
              <Button type="primary" size="large" @click="handleVote('right')">右侧更好</Button>
              <Button size="large" @click="handleVote('tie')">都好</Button>
              <Button danger size="large" @click="handleVote('both_bad')">都不好</Button>
            </Space>
          </div>
        </Space>
      </template>
    </Modal>
  </div>
</template>
