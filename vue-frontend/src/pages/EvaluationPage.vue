<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, h, reactive, ref, watch } from 'vue';
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Divider,
  Form,
  Input,
  Modal,
  Popconfirm,
  Progress,
  Radio,
  Row,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from 'ant-design-vue';
import {
  CloseOutlined,
  CodeOutlined,
  CopyOutlined,
  FileTextOutlined,
  PlayCircleOutlined,
  StopOutlined,
} from '@ant-design/icons-vue';
import { useRouter } from 'vue-router';
import type { FormInstance } from 'ant-design-vue';
import type { Dataset, EndpointTarget, EvalScenario, EvalTask, LLMConfig } from '../types';
import * as api from '../services/api';

const router = useRouter();

const statusColorMap: Record<string, string> = {
  pending: 'blue',
  running: 'orange',
  completed: 'green',
  failed: 'red',
  cancelled: 'default',
};

const statusLabelMap: Record<string, string> = {
  pending: '等待中',
  running: '运行中',
  completed: '已完成',
  failed: '失败',
  cancelled: '已取消',
};

const metricRequiredFields: Record<string, string[]> = {
  faithfulness: ['response', 'retrieved_contexts'],
  context_recall: ['retrieved_contexts', 'reference'],
  context_precision: ['user_input', 'retrieved_contexts'],
  contextual_relevancy: ['user_input', 'retrieved_contexts'],
  factual_correctness: ['response', 'reference'],
  answer_relevancy: ['user_input', 'response'],
  answer_completeness: ['response', 'reference'],
  retrieval_hit_rate: ['retrieved_context_ids', 'reference_context_ids'],
  retrieval_mrr: ['retrieved_context_ids', 'reference_context_ids'],
  task_completion: ['user_input', 'reference'],
  tool_call_accuracy: ['user_input', 'reference_tool_calls'],
  argument_correctness: ['user_input', 'reference_tool_calls'],
  step_efficiency: ['user_input', 'reference_tool_calls'],
  agent_goal_accuracy: ['user_input', 'reference'],
  topic_adherence: ['user_input', 'reference_topics'],
  turn_relevancy: ['user_input'],
  conversation_completeness: ['user_input', 'reference'],
  knowledge_retention: ['user_input'],
  role_adherence: ['user_input', 'reference_role'],
  turn_faithfulness: ['user_input', 'retrieved_contexts'],
};

const DEFAULT_DEEPSEEK_ENDPOINT_URL = 'https://api.deepseek.com/v1/chat/completions';
const DEFAULT_DEEPSEEK_AUTHORIZATION = 'Bearer xxx';
const DEFAULT_DEEPSEEK_TEST_INPUT =
  '请用三句话介绍一下 DeepSeek，并说明它适合做哪些 AI 应用测试。';
const DEFAULT_ENDPOINT_BODY = JSON.stringify(
  {
    model: 'deepseek-chat',
    messages: [
      {
        role: 'user',
        content: '{{user_input}}',
      },
    ],
    temperature: 0.2,
    stream: false,
  },
  null,
  2
);

const BRACE_USER_INPUT = '{{user_input}}';
const BRACE_ROW_ID = '{{row_id}}';
const PLACEHOLDER_EXTRA_HEADERS = '{\n  "X-Trace-Id": "{{row_id}}"\n}';

const tasks = ref<EvalTask[]>([]);
const datasets = ref<Dataset[]>([]);
const scenarios = ref<EvalScenario[]>([]);
const llmConfigs = ref<LLMConfig[]>([]);
const endpointTargets = ref<EndpointTarget[]>([]);
const loading = ref(false);
const submitting = ref(false);
const formRef = ref<FormInstance | null>(null);
const formCardRef = ref<HTMLElement | null>(null);
const consoleBoxRef = ref<HTMLElement | null>(null);
const consoleTaskId = ref<number | null>(null);
const consoleLogs = ref('');
const consoleStatus = ref('');
const debugging = ref(false);
const debugResult = ref<any>(null);
const debugModalOpen = ref(false);
const userScrolledUp = ref(false);
const cloneSourceTask = ref<EvalTask | null>(null);
const testingEndpoint = ref(false);

const formModel = reactive<Record<string, any>>({
  evaluation_mode: 'offline',
  name: '',
  dataset_id: undefined,
  scenario_id: undefined,
  llm_config_id: undefined,
  endpoint_target_id: undefined,
  result_save_mode: 'task_only',
  target_config: {
    endpoint_url: DEFAULT_DEEPSEEK_ENDPOINT_URL,
    transport_mode: 'json',
    authorization: DEFAULT_DEEPSEEK_AUTHORIZATION,
    extra_headers: '{}',
    request_body_template: DEFAULT_ENDPOINT_BODY,
  },
  response_mapping: {
    response_path: 'choices.0.message.content',
    retrieved_contexts_path: '',
    retrieved_context_ids_path: '',
    tool_calls_path: '',
  },
  endpoint_test_user_input: DEFAULT_DEEPSEEK_TEST_INPUT,
});

let tasksTimer: number | null = null;
let consoleTimer: number | null = null;

const fetchTasks = async () => {
  try {
    const data = await api.listEvaluations();
    tasks.value = (Array.isArray(data) ? data : data?.items || []) as EvalTask[];
    return tasks.value;
  } catch {
    message.error('加载评测任务失败');
    return [];
  }
};

const fetchOptions = async () => {
  try {
    const [ds, sc, lc, et] = await Promise.all([
      api.listDatasets(),
      api.listScenarios(),
      api.listLLMConfigs(),
      api.listEndpointTargets(),
    ]);
    datasets.value = Array.isArray(ds) ? ds : [];
    scenarios.value = Array.isArray(sc) ? sc : [];
    llmConfigs.value = Array.isArray(lc) ? lc : [];
    endpointTargets.value = Array.isArray(et) ? et : [];
  } catch {
    message.error('加载选项数据失败');
  }
};

onMounted(() => {
  loading.value = true;
  Promise.all([fetchTasks(), fetchOptions()]).finally(() => {
    loading.value = false;
  });
});

watch(
  tasks,
  (list) => {
    if (tasksTimer) {
      window.clearInterval(tasksTimer);
      tasksTimer = null;
    }
    if (list.some((t) => t.status === 'pending' || t.status === 'running')) {
      tasksTimer = window.setInterval(fetchTasks, 1000);
    }
  },
  { deep: true }
);

const openConsole = (taskId: number) => {
  consoleTaskId.value = taskId;
  consoleLogs.value = '';
  consoleStatus.value = '';
  userScrolledUp.value = false;
};

const closeConsole = () => {
  consoleTaskId.value = null;
  consoleLogs.value = '';
  if (consoleTimer) {
    window.clearInterval(consoleTimer);
    consoleTimer = null;
  }
};

watch(consoleTaskId, (taskId) => {
  if (consoleTimer) {
    window.clearInterval(consoleTimer);
    consoleTimer = null;
  }
  if (taskId === null) return;

  const pollLogs = async () => {
    try {
      const data = await api.getEvaluationLogs(taskId);
      consoleLogs.value = data.logs || '';
      consoleStatus.value = data.status || '';
      if (!userScrolledUp.value && consoleBoxRef.value) {
        setTimeout(() => {
          const box = consoleBoxRef.value;
          if (box) box.scrollTop = box.scrollHeight;
        }, 100);
      }
    } catch {
      /* ignore */
    }
  };

  pollLogs();
  consoleTimer = window.setInterval(pollLogs, 1000);
});

onBeforeUnmount(() => {
  if (tasksTimer) window.clearInterval(tasksTimer);
  if (consoleTimer) window.clearInterval(consoleTimer);
});

const selectedDatasetId = computed(() => formModel.dataset_id);
const selectedScenarioId = computed(() => formModel.scenario_id);
const selectedEvaluationMode = computed(() => formModel.evaluation_mode || 'offline');
const selectedResponseMapping = computed(() => formModel.response_mapping);

const getEndpointProducedFields = () => {
  const mapping = selectedResponseMapping.value || formModel.response_mapping || {};
  const produced = new Set<string>();
  if (mapping.response_path) produced.add('response');
  if (mapping.retrieved_contexts_path) produced.add('retrieved_contexts');
  if (mapping.tool_calls_path) produced.add('tool_calls');
  if (mapping.retrieved_context_ids_path) produced.add('retrieved_context_ids');
  return produced;
};

const getSelectionCompatibility = (datasetId?: number, scenarioId?: number) => {
  const dataset = datasets.value.find((d) => d.id === datasetId);
  const scenario = scenarios.value.find((s) => s.id === scenarioId);
  if (!dataset || !scenario) {
    return { ok: true, message: '' };
  }
  if (dataset.sample_type !== scenario.sample_type) {
    return {
      ok: false,
      message: `样本类型不匹配：数据集是 ${dataset.sample_type}，场景需要 ${scenario.sample_type}`,
    };
  }
  const datasetFields = new Set((dataset.field_schema || []).map((field) => field.name));
  const requiredFields = new Set<string>();
  (scenario.metrics || []).forEach((scenarioMetric) => {
    const metricName = scenarioMetric.metric_definition?.name;
    const fields = metricName ? metricRequiredFields[metricName] || [] : [];
    fields.forEach((field) => requiredFields.add(field));
  });
  const producedFields = getEndpointProducedFields();
  const missingFields = Array.from(requiredFields).filter((field) => {
    if (datasetFields.has(field)) return false;
    return selectedEvaluationMode.value === 'endpoint' ? !producedFields.has(field) : true;
  });
  if (missingFields.length > 0) {
    return {
      ok: false,
      message: `数据集缺少当前场景必需字段：${missingFields.join(', ')}`,
    };
  }
  return { ok: true, message: '数据集字段满足当前场景的核心指标要求。' };
};

const selectionCompatibility = computed(() =>
  getSelectionCompatibility(selectedDatasetId.value, selectedScenarioId.value)
);

const selectedScenario = computed(() =>
  scenarios.value.find((s) => s.id === selectedScenarioId.value)
);

const customPromptCount = computed(
  () => (selectedScenario.value?.metrics || []).filter((m) => m.prompt_override).length
);

const validateJsonText = (_: unknown, value?: string) => {
  if (!value?.trim()) return Promise.resolve();
  try {
    JSON.parse(value);
    return Promise.resolve();
  } catch {
    return Promise.reject(new Error('请输入合法 JSON'));
  }
};

const handleCreate = async () => {
  try {
    await formRef.value?.validate();
    const compatibility = getSelectionCompatibility(
      formModel.dataset_id,
      formModel.scenario_id
    );
    if (!compatibility.ok) {
      message.error(compatibility.message);
      return;
    }
    submitting.value = true;
    const created = await api.createEvaluation({
      name: formModel.name,
      dataset_id: formModel.dataset_id,
      scenario_id: formModel.scenario_id,
      llm_config_id: formModel.llm_config_id,
      evaluation_mode: formModel.evaluation_mode,
      endpoint_target_id: formModel.endpoint_target_id,
      target_config: formModel.target_config,
      response_mapping: formModel.response_mapping,
      result_save_mode: formModel.result_save_mode,
    });
    message.success('评测任务已创建');
    resetForm();
    cloneSourceTask.value = null;
    tasks.value = [created, ...tasks.value.filter((t) => t.id !== created.id)];
    fetchTasks();
    openConsole(created.id);
  } catch {
    message.error('创建评测失败');
  } finally {
    submitting.value = false;
  }
};

const handleDebugEvaluation = async () => {
  try {
    await formRef.value?.validate();
    const compatibility = getSelectionCompatibility(
      formModel.dataset_id,
      formModel.scenario_id
    );
    if (!compatibility.ok) {
      message.error(compatibility.message);
      return;
    }
    debugging.value = true;
    const result = await api.debugEvaluation({
      name: formModel.name,
      dataset_id: formModel.dataset_id,
      scenario_id: formModel.scenario_id,
      llm_config_id: formModel.llm_config_id,
      evaluation_mode: formModel.evaluation_mode,
      endpoint_target_id: formModel.endpoint_target_id,
      target_config: formModel.target_config,
      response_mapping: formModel.response_mapping,
      result_save_mode: formModel.result_save_mode,
    });
    debugResult.value = result;
    debugModalOpen.value = true;
    if (result.success) {
      message.success('评测流程验证通过');
    } else {
      message.warning('评测流程验证完成，但存在错误或风险');
    }
  } catch (error: any) {
    const detail = error?.response?.data?.detail;
    message.error(typeof detail === 'string' ? detail : '评测流程验证失败');
  } finally {
    debugging.value = false;
  }
};

const handleCancel = async (id: number) => {
  try {
    await api.cancelEvaluation(id);
    message.success('已取消评测');
    fetchTasks();
  } catch {
    message.error('取消失败');
  }
};

const resetForm = () => {
  Object.assign(formModel, {
    evaluation_mode: 'offline',
    name: '',
    dataset_id: undefined,
    scenario_id: undefined,
    llm_config_id: undefined,
    endpoint_target_id: undefined,
    result_save_mode: 'task_only',
    target_config: {
      endpoint_url: DEFAULT_DEEPSEEK_ENDPOINT_URL,
      transport_mode: 'json',
      authorization: DEFAULT_DEEPSEEK_AUTHORIZATION,
      extra_headers: '{}',
      request_body_template: DEFAULT_ENDPOINT_BODY,
    },
    response_mapping: {
      response_path: 'choices.0.message.content',
      retrieved_contexts_path: '',
      retrieved_context_ids_path: '',
      tool_calls_path: '',
    },
    endpoint_test_user_input: DEFAULT_DEEPSEEK_TEST_INPUT,
  });
};

const handleClone = (task: EvalTask) => {
  const timestamp = new Date().toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  });
  Object.assign(formModel, {
    name: `${task.name} 复跑 ${timestamp}`,
    dataset_id: task.dataset_id,
    scenario_id: task.scenario_id,
    llm_config_id: task.llm_config_id,
    evaluation_mode: task.evaluation_mode || 'offline',
    endpoint_target_id: task.endpoint_target_id,
    target_config: task.target_config,
    response_mapping: task.response_mapping,
    result_save_mode: task.result_save_mode || 'task_only',
  });
  cloneSourceTask.value = task;
  message.success('已复制任务配置，可修改后重新执行');
  nextTick(() => {
    formCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  });
};

const applyEndpointTarget = (targetId?: number) => {
  const target = endpointTargets.value.find((item) => item.id === targetId);
  if (!target) return;
  Object.assign(formModel, {
    endpoint_target_id: target.id,
    target_config: {
      endpoint_url: target.endpoint_url,
      transport_mode: target.transport_mode || 'json',
      authorization: '',
      extra_headers: target.extra_headers || '{}',
      request_body_template: target.request_body_template || DEFAULT_ENDPOINT_BODY,
    },
    response_mapping: {
      response_path: target.response_mapping?.response_path || 'choices.0.message.content',
      retrieved_contexts_path: target.response_mapping?.retrieved_contexts_path || '',
      retrieved_context_ids_path: target.response_mapping?.retrieved_context_ids_path || '',
      tool_calls_path: target.response_mapping?.tool_calls_path || '',
    },
    endpoint_test_user_input: target.default_test_input || DEFAULT_DEEPSEEK_TEST_INPUT,
  });
};

const handleTestEndpoint = async () => {
  try {
    const targetConfig = formModel.target_config || {};
    const missing = ['endpoint_url', 'transport_mode', 'request_body_template'].filter((p) => {
      const v = targetConfig[p];
      return v === undefined || v === null || String(v).trim() === '';
    });
    if (missing.length > 0) {
      message.error('请先补全接口地址和请求模板');
      return;
    }
    testingEndpoint.value = true;
    const result = await api.testEvaluationEndpoint({
      endpoint_target_id: formModel.endpoint_target_id,
      target_config: {
        ...targetConfig,
        request_body_template: targetConfig.request_body_template || DEFAULT_ENDPOINT_BODY,
      },
      response_mapping: formModel.response_mapping || {},
      row_data: {
        user_input: formModel.endpoint_test_user_input || DEFAULT_DEEPSEEK_TEST_INPUT,
      },
    });
    if (result.success) {
      Modal.success({
        width: 760,
        title: '接口试跑成功',
        content: () =>
          h('div', null, [
            h('div', null, [
              h('span', { style: { fontWeight: 600 } }, '请求体'),
              h('pre', { style: { maxHeight: 160, overflow: 'auto', whiteSpace: 'pre-wrap' } },
                JSON.stringify(result.request_body, null, 2)),
            ]),
            h('div', { style: { marginTop: 12 } }, [
              h('span', { style: { fontWeight: 600 } }, '解析字段'),
              h('pre', { style: { maxHeight: 160, overflow: 'auto', whiteSpace: 'pre-wrap' } },
                JSON.stringify(result.extracted_fields || {}, null, 2)),
            ]),
            result.mapping_errors && Object.keys(result.mapping_errors).length > 0
              ? h(Alert, { type: 'warning', showIcon: true, message: '字段映射提示', description: JSON.stringify(result.mapping_errors), style: { marginTop: 12 } })
              : null,
          ]),
      });
    } else {
      message.error(`接口试跑失败: ${result.message}`);
    }
  } catch {
    message.error('请先补全接口地址和请求模板');
  } finally {
    testingEndpoint.value = false;
  }
};

const getTaskPercent = (task: EvalTask) => {
  if (task.total_rows && task.total_rows > 0) {
    return Math.min(100, Math.round((task.completed_rows / task.total_rows) * 100));
  }
  return Math.round((task.progress || 0) * 100);
};

const getTaskCountText = (task: EvalTask) => {
  const completed = task.completed_rows || 0;
  const total = task.total_rows || 0;
  return total > 0 ? `${completed}/${total}` : `${completed}/-`;
};

const getProgressStatus = (status: string): 'active' | 'success' | 'exception' | 'normal' => {
  if (status === 'completed') return 'success';
  if (status === 'failed') return 'exception';
  if (status === 'running') return 'active';
  return 'normal';
};

const progressTask = computed(
  () =>
    (consoleTaskId.value
      ? tasks.value.find((t) => t.id === consoleTaskId.value)
      : undefined) ||
    tasks.value.find((t) => t.status === 'running' || t.status === 'pending')
);

const datasetName = (record: EvalTask) =>
  record.dataset?.name || datasets.value.find((d) => d.id === record.dataset_id)?.name || '-';

const scenarioName = (record: EvalTask) =>
  record.scenario_snapshot?.name ||
  record.scenario?.name ||
  scenarios.value.find((s) => s.id === record.scenario_id)?.name ||
  '-';

const formatTime = (v?: string) => (v ? new Date(v).toLocaleString('zh-CN') : '-');

const datasetOptions = computed(() =>
  datasets.value.map((d) => ({
    label: `${d.name} · ${d.sample_type} · ${d.row_count} 条`,
    value: d.id,
  }))
);

const scenarioOptions = computed(() =>
  scenarios.value.map((s) => ({
    label: `${s.name} · ${s.scene_type}`,
    value: s.id,
  }))
);

const llmOptions = computed(() =>
  llmConfigs.value.map((c) => ({
    label: `${c.name} (${c.model_name})`,
    value: c.id,
  }))
);

const endpointTargetOptions = computed(() =>
  endpointTargets.value.map((target) => ({
    label: `${target.name} · ${target.transport_mode.toUpperCase()}`,
    value: target.id,
  }))
);

const consoleLogLines = computed(() =>
  consoleLogs.value ? consoleLogs.value.split('\n').map((line, i) => ({ line, i, color: logColor(line) })) : []
);

function logColor(line: string): string {
  if (line.includes('✓')) return '#4ec9b0';
  if (line.includes('✗')) return '#f44747';
  if (line.includes('⚠')) return '#dcdcaa';
  if (line.includes('══')) return '#569cd6';
  return '#d4d4d4';
}

const consoleStatusTagColor = computed(() => {
  if (consoleStatus.value === 'running') return 'orange';
  if (consoleStatus.value === 'completed') return 'green';
  if (consoleStatus.value === 'failed') return 'red';
  return 'blue';
});

const onConsoleScroll = () => {
  const el = consoleBoxRef.value;
  if (!el) return;
  const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 40;
  userScrolledUp.value = !atBottom;
};

const columns = [
  { title: '任务名称', dataIndex: 'name', key: 'name', width: 180 },
  { title: '数据集', key: 'dataset', width: 140 },
  { title: '场景', key: 'scenario', width: 140 },
  { title: '状态', dataIndex: 'status', key: 'status', width: 100 },
  { title: '进度', key: 'progress', width: 200 },
  { title: '创建时间', dataIndex: 'created_at', key: 'created_at', width: 180 },
  { title: '操作', key: 'actions', width: 240 },
];

const renderJsonBlock = (value: any) =>
  typeof value === 'string' ? value : JSON.stringify(value ?? {}, null, 2);
</script>

<template>
  <Spin :spinning="loading">
    <Typography.Title :level="4">评测执行</Typography.Title>

    <div ref="formCardRef">
      <Card
        :title="null"
        style="margin-bottom: 24px"
      >
        <template #title>
          <Space direction="vertical" :size="2">
            <Typography.Text strong>
              {{ cloneSourceTask ? `克隆评测任务 #${cloneSourceTask.id}` : '新建评测' }}
            </Typography.Text>
            <Typography.Text type="secondary" style="font-size: 12px">
              选择数据集、评测场景和 Judge LLM，接口评测可在下方配置请求与字段映射。
            </Typography.Text>
          </Space>
        </template>
        <template v-if="cloneSourceTask" #extra>
          <Button
            size="small"
            @click="resetForm(); cloneSourceTask = null"
          >
            取消克隆
          </Button>
        </template>

        <Alert
          v-if="cloneSourceTask"
          style="margin-bottom: 12px"
          type="info"
          show-icon
          message="已从历史任务复制配置"
          :description="`来源任务：${cloneSourceTask.name}。你可以修改任务名称、数据集、场景或 LLM 配置，点击“开始评测”后会生成一条新的历史记录。`"
        />
        <Form ref="formRef" :model="formModel" layout="vertical">
          <div class="eval-form-section-title">
            <Typography.Text strong>基础配置</Typography.Text>
            <Typography.Text type="secondary">
              这些配置会在任务创建时冻结，后续报告按这次快照展示。
            </Typography.Text>
          </div>
          <Row :gutter="16">
            <Col :span="6">
              <Form.Item name="evaluation_mode" label="评测类型">
                <Radio.Group
                  v-model:value="formModel.evaluation_mode"
                  option-type="button"
                  button-style="solid"
                  :options="[
                    { label: '已有结果评测', value: 'offline' },
                    { label: '接口实时评测', value: 'endpoint' },
                  ]"
                />
              </Form.Item>
            </Col>
            <Col :span="6">
              <Form.Item
                name="name"
                label="任务名称"
                :rules="[{ required: true, message: '请输入名称' }]"
              >
                <Input v-model:value="formModel.name" placeholder="评测任务名称" />
              </Form.Item>
            </Col>
            <Col :span="6">
              <Form.Item
                name="dataset_id"
                label="数据集"
                :rules="[{ required: true, message: '请选择数据集' }]"
              >
                <Select
                  v-model:value="formModel.dataset_id"
                  placeholder="选择数据集"
                  :options="datasetOptions"
                />
              </Form.Item>
            </Col>
            <Col :span="6">
              <Form.Item
                name="scenario_id"
                label="评测场景"
                :rules="[{ required: true, message: '请选择场景' }]"
              >
                <Select
                  v-model:value="formModel.scenario_id"
                  placeholder="选择评测场景"
                  :options="scenarioOptions"
                />
              </Form.Item>
            </Col>
            <Col :span="6">
              <Form.Item
                name="llm_config_id"
                label="Judge LLM"
                :rules="[{ required: true, message: '请选择 LLM' }]"
              >
                <Select
                  v-model:value="formModel.llm_config_id"
                  placeholder="选择 LLM 配置"
                  :options="llmOptions"
                />
              </Form.Item>
            </Col>
          </Row>

          <template v-if="selectedEvaluationMode === 'endpoint'">
            <div class="eval-endpoint-panel">
              <div class="eval-form-section-title">
                <Typography.Text strong>被测接口</Typography.Text>
                <Typography.Text type="secondary">
                  保存过的接口可直接套用，也可以在这里临时覆盖请求配置。
                </Typography.Text>
              </div>
              <Row :gutter="16">
                <Col :span="7">
                  <Form.Item name="endpoint_target_id" label="选择已保存接口">
                    <Select
                      v-model:value="formModel.endpoint_target_id"
                      allow-clear
                      show-search
                      option-filter-prop="label"
                      placeholder="选择后自动填充接口配置"
                      :options="endpointTargetOptions"
                      @change="(v: any) => applyEndpointTarget(v || undefined)"
                    />
                  </Form.Item>
                </Col>
                <Col :span="9">
                  <Form.Item
                    name="target_config.endpoint_url"
                    label="接口地址"
                    :rules="[{ required: true, message: '请填写接口地址' }]"
                  >
                    <Input
                      v-model:value="formModel.target_config.endpoint_url"
                      :placeholder="DEFAULT_DEEPSEEK_ENDPOINT_URL"
                    />
                  </Form.Item>
                </Col>
                <Col :span="4">
                  <Form.Item name="target_config.transport_mode" label="返回方式">
                    <Select
                      v-model:value="formModel.target_config.transport_mode"
                      :options="[
                        { label: 'JSON', value: 'json' },
                        { label: 'SSE 流式', value: 'sse' },
                      ]"
                    />
                  </Form.Item>
                </Col>
                <Col :span="4">
                  <Form.Item name="result_save_mode" label="结果保存">
                    <Select
                      v-model:value="formModel.result_save_mode"
                      :options="[
                        { label: '任务结果', value: 'task_only' },
                        { label: '回写数据集', value: 'write_back' },
                      ]"
                    />
                  </Form.Item>
                </Col>
                <Col :span="8">
                  <Form.Item name="target_config.authorization" label="Authorization">
                    <Input
                      v-model:value="formModel.target_config.authorization"
                      :placeholder="DEFAULT_DEEPSEEK_AUTHORIZATION"
                    />
                  </Form.Item>
                </Col>
              </Row>

              <Row :gutter="16">
                <Col :span="7">
                  <Form.Item
                    name="target_config.extra_headers"
                    label="附加 Headers(JSON)"
                    :rules="[{ validator: validateJsonText }]"
                  >
                    <Input.TextArea
                      v-model:value="formModel.target_config.extra_headers"
                      class="json-textarea"
                      :spellcheck="false"
                      :auto-size="{ minRows: 7, maxRows: 12 }"
                      :placeholder="PLACEHOLDER_EXTRA_HEADERS"
                    />
                  </Form.Item>
                </Col>
                <Col :span="10">
                  <Form.Item
                    name="target_config.request_body_template"
                    label="请求体模板(JSON)"
                    :rules="[
                      { required: true, message: '请填写请求体模板' },
                      { validator: validateJsonText },
                    ]"
                  >
                    <Input.TextArea
                      v-model:value="formModel.target_config.request_body_template"
                      class="json-textarea"
                      :spellcheck="false"
                      :auto-size="{ minRows: 7, maxRows: 12 }"
                    />
                  </Form.Item>
                </Col>
                <Col :span="7">
                  <Form.Item name="endpoint_test_user_input" label="试跑输入">
                    <Input.TextArea
                      v-model:value="formModel.endpoint_test_user_input"
                      placeholder="输入一条测试问题"
                      :auto-size="{ minRows: 7, maxRows: 12 }"
                    />
                  </Form.Item>
                </Col>
              </Row>

              <Divider orientation="left" style="margin: 4px 0 16px">
                响应字段映射
              </Divider>
              <Row :gutter="16" align="bottom">
                <Col :span="5">
                  <Form.Item name="response_mapping.response_path" label="回答字段">
                    <Input
                      v-model:value="formModel.response_mapping.response_path"
                      placeholder="choices.0.message.content"
                    />
                  </Form.Item>
                </Col>
                <Col :span="5">
                  <Form.Item name="response_mapping.retrieved_contexts_path" label="上下文字段">
                    <Input
                      v-model:value="formModel.response_mapping.retrieved_contexts_path"
                      placeholder="data.contexts"
                    />
                  </Form.Item>
                </Col>
                <Col :span="5">
                  <Form.Item name="response_mapping.retrieved_context_ids_path" label="检索ID字段">
                    <Input
                      v-model:value="formModel.response_mapping.retrieved_context_ids_path"
                      placeholder="data.context_ids"
                    />
                  </Form.Item>
                </Col>
                <Col :span="5">
                  <Form.Item name="response_mapping.tool_calls_path" label="工具调用字段">
                    <Input
                      v-model:value="formModel.response_mapping.tool_calls_path"
                      placeholder="trace.tool_calls"
                    />
                  </Form.Item>
                </Col>
                <Col :span="4">
                  <Form.Item label="连通性">
                    <Button block :loading="testingEndpoint" @click="handleTestEndpoint">
                      测试接口
                    </Button>
                  </Form.Item>
                </Col>
              </Row>
              <Alert
                style="margin-bottom: 4px"
                type="info"
                show-icon
                message="接口实时评测会先逐条调用业务接口，再把映射出的字段交给现有指标评分。"
                description="默认只保存到本次任务结果；选择回写数据集时，会把 response、retrieved_contexts、tool_calls 等映射结果补充回原始数据行。"
              />
            </div>
          </template>

          <div class="eval-create-actions">
            <Space>
              <Button
                :loading="debugging"
                :disabled="!selectionCompatibility.ok"
                @click="handleDebugEvaluation"
              >
                <template #icon><CodeOutlined /></template>
                评测流程验证
              </Button>
              <Button
                type="primary"
                :loading="submitting"
                :disabled="!selectionCompatibility.ok"
                @click="handleCreate"
              >
                <template #icon><PlayCircleOutlined /></template>
                开始评测
              </Button>
            </Space>
          </div>
        </Form>
        <Alert
          v-if="selectedDatasetId && selectedScenarioId"
          style="margin-top: 12px"
          :type="selectionCompatibility.ok ? 'success' : 'warning'"
          show-icon
          :message="selectionCompatibility.ok ? '数据集与场景字段匹配' : '数据集与场景不匹配'"
        >
          <template #description>
            <span>
              {{ selectionCompatibility.message }}
              <span v-if="selectionCompatibility.ok && customPromptCount > 0">
                当前场景包含 {{ customPromptCount }} 个业务自定义评测提示词，新建任务会冻结这些评测口径。
              </span>
            </span>
          </template>
        </Alert>
      </Card>
    </div>

    <Card
      v-if="progressTask"
      title="当前评测进度"
      style="margin-bottom: 24px; border-color: #d6e4ff"
    >
      <template #extra>
        <Tag :color="statusColorMap[progressTask.status] || 'default'">
          {{ statusLabelMap[progressTask.status] || progressTask.status }}
        </Tag>
      </template>
      <Space direction="vertical" style="width: 100%" :size="12">
        <Space wrap>
          <Typography.Text strong>{{ progressTask.name }}</Typography.Text>
          <Typography.Text type="secondary">
            总计 {{ progressTask.total_rows || 0 }} 条，已完成 {{ progressTask.completed_rows || 0 }} 条
          </Typography.Text>
          <Typography.Text v-if="progressTask.status === 'running'" type="secondary">
            每 1 秒自动刷新一次
          </Typography.Text>
        </Space>
        <Progress
          :percent="getTaskPercent(progressTask)"
          :status="getProgressStatus(progressTask.status)"
          :stroke-width="12"
        />
        <Typography.Text v-if="progressTask.error_message" type="danger">
          {{ progressTask.error_message }}
        </Typography.Text>
      </Space>
    </Card>

    <Card title="评测历史记录" style="margin-bottom: 24px">
      <a-table
        row-key="id"
        :columns="columns"
        :data-source="tasks"
        :pagination="{ pageSize: 10, showTotal: (t: number) => `共 ${t} 条` }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'dataset'">
            {{ datasetName(record) }}
          </template>
          <template v-else-if="column.key === 'scenario'">
            {{ scenarioName(record) }}
          </template>
          <template v-else-if="column.key === 'status'">
            <Tag :color="statusColorMap[record.status] || 'default'">
              {{ statusLabelMap[record.status] || record.status }}
            </Tag>
          </template>
          <template v-else-if="column.key === 'progress'">
            <Space>
              <Progress
                :percent="getTaskPercent(record)"
                size="small"
                style="width: 120px"
                :status="getProgressStatus(record.status)"
              />
              <span style="font-size: 12px; color: #999">{{ getTaskCountText(record) }}</span>
            </Space>
          </template>
          <template v-else-if="column.key === 'created_at'">
            {{ formatTime(record.created_at) }}
          </template>
          <template v-else-if="column.key === 'actions'">
            <Space>
              <Tag :color="(record.evaluation_mode || 'offline') === 'endpoint' ? 'purple' : 'default'">
                {{ (record.evaluation_mode || 'offline') === 'endpoint' ? '接口评测' : '已有结果' }}
              </Tag>
              <Button size="small" type="link" @click="handleClone(record)">
                <template #icon><CopyOutlined /></template>
                克隆
              </Button>
              <Button size="small" type="link" @click="openConsole(record.id)">
                <template #icon><CodeOutlined /></template>
                日志
              </Button>
              <Button
                v-if="record.status === 'completed'"
                size="small"
                type="link"
                @click="router.push(`/reports/${record.id}`)"
              >
                <template #icon><FileTextOutlined /></template>
                报告
              </Button>
              <Popconfirm
                v-if="record.status === 'running' || record.status === 'pending'"
                title="确认取消此评测？"
                @confirm="handleCancel(record.id)"
              >
                <Button size="small" danger>
                  <template #icon><StopOutlined /></template>
                  取消
                </Button>
              </Popconfirm>
            </Space>
          </template>
        </template>
      </a-table>
    </Card>

    <Modal
      title="评测流程验证结果"
      :open="debugModalOpen"
      :width="980"
      :footer="null"
      @cancel="debugModalOpen = false"
    >
      <template v-if="debugResult">
        <Space direction="vertical" :size="16" style="width: 100%">
          <Alert
            :type="debugResult.success ? 'success' : 'warning'"
            show-icon
            :message="debugResult.message || (debugResult.success ? '验证通过' : '验证存在风险')"
          >
            <template #description>
              <Space wrap>
                <Tag :color="debugResult.is_pass ? 'green' : 'red'">
                  {{ debugResult.is_pass ? '样本通过' : '样本不通过' }}
                </Tag>
                <Typography.Text type="secondary">
                  耗时 {{ debugResult.execution_time_ms || 0 }} ms
                </Typography.Text>
                <Typography.Text type="secondary">
                  样本行 #{{ debugResult.dataset_row?.row_index ?? '-' }}
                </Typography.Text>
              </Space>
            </template>
          </Alert>
          <Alert
            v-if="debugResult.errors?.length > 0"
            type="error"
            show-icon
            message="错误"
            :description="debugResult.errors.join('；')"
          />
          <Alert
            v-if="debugResult.warnings?.length > 0"
            type="warning"
            show-icon
            message="风险提示"
            :description="debugResult.warnings.join('；')"
          />

          <Card size="small" title="1. 样本输入">
            <pre class="eval-json-block">{{ renderJsonBlock(debugResult.dataset_row?.data || debugResult.row_data) }}</pre>
          </Card>

          <Card v-if="debugResult.endpoint_trace" size="small" title="2. 被测接口调用结果">
            <Space direction="vertical" :size="12" style="width: 100%">
              <Descriptions size="small" :column="3">
                <Descriptions.Item label="状态">{{ debugResult.endpoint_trace.status || '-' }}</Descriptions.Item>
                <Descriptions.Item label="HTTP 状态码">{{ debugResult.endpoint_trace.status_code || '-' }}</Descriptions.Item>
                <Descriptions.Item label="耗时">{{ debugResult.endpoint_trace.latency_ms || '-' }} ms</Descriptions.Item>
              </Descriptions>
              <Typography.Text strong>请求体</Typography.Text>
              <pre class="eval-json-block">{{ renderJsonBlock(debugResult.endpoint_trace.request_body) }}</pre>
              <Typography.Text strong>映射字段</Typography.Text>
              <pre class="eval-json-block">{{ renderJsonBlock(debugResult.endpoint_trace.extracted_fields) }}</pre>
              <Alert
                v-if="debugResult.endpoint_trace.mapping_errors && Object.keys(debugResult.endpoint_trace.mapping_errors).length > 0"
                type="warning"
                show-icon
                message="字段映射提示"
                :description="JSON.stringify(debugResult.endpoint_trace.mapping_errors)"
              />
              <Typography.Text strong>原始响应</Typography.Text>
              <pre class="eval-json-block">
                {{ renderJsonBlock(debugResult.endpoint_trace.raw_response || debugResult.endpoint_trace.error) }}
              </pre>
            </Space>
          </Card>

          <Card size="small" title="3. Judge Prompt 与返回结果">
            <Space direction="vertical" :size="16" style="width: 100%">
              <Card
                v-for="trace in debugResult.judge_traces || []"
                :key="trace.metric_name"
                size="small"
              >
                <template #title>
                  <Space wrap>
                    <Typography.Text strong>{{ trace.metric_display_name || trace.metric_name }}</Typography.Text>
                    <Tag>{{ trace.metric_type }}</Tag>
                    <Tag v-if="trace.parsed_result?.score !== undefined" :color="trace.parsed_result?.score == null ? 'red' : 'blue'">
                      score: {{ String(trace.parsed_result?.score) }}
                    </Tag>
                  </Space>
                </template>
                <Space direction="vertical" :size="12" style="width: 100%">
                  <Alert v-if="trace.error" type="error" show-icon :message="trace.error" />
                  <Alert
                    v-if="trace.warnings?.length > 0"
                    type="warning"
                    show-icon
                    message="Prompt/字段风险"
                    :description="trace.warnings.join('；')"
                  />
                  <Typography.Text strong>完整 Judge Prompt</Typography.Text>
                  <pre v-if="trace.prompt_messages" class="eval-json-block">{{ renderJsonBlock(trace.prompt_messages) }}</pre>
                  <Typography.Text v-else type="secondary">该指标不需要 Judge LLM Prompt</Typography.Text>
                  <Typography.Text strong>Judge 原始返回</Typography.Text>
                  <pre v-if="trace.judge_raw_response" class="eval-json-block">{{ renderJsonBlock(trace.judge_raw_response) }}</pre>
                  <Typography.Text v-else type="secondary">无模型原始返回</Typography.Text>
                  <Typography.Text strong>解析结果</Typography.Text>
                  <pre class="eval-json-block">{{ renderJsonBlock(trace.parsed_result) }}</pre>
                </Space>
              </Card>
            </Space>
          </Card>

          <Card size="small" title="4. 指标汇总">
            <pre class="eval-json-block">{{ renderJsonBlock(debugResult.metric_scores) }}</pre>
          </Card>
        </Space>
      </template>
      <template #footer>
        <Button type="primary" @click="debugModalOpen = false">知道了</Button>
      </template>
    </Modal>

    <div v-if="consoleTaskId !== null" style="margin-top: 16px">
      <div
        style="
          background: #1e1e1e;
          border-radius: 8px 8px 0 0;
          padding: 8px 16px;
          display: flex;
          justify-content: space-between;
          align-items: center;
        "
      >
        <Space>
          <CodeOutlined style="color: #4ec9b0" />
          <Typography.Text style="color: #ccc; font-size: 13px">
            评测日志 — 任务 #{{ consoleTaskId }}
          </Typography.Text>
          <Tag :color="consoleStatusTagColor" style="font-size: 11px">
            {{ statusLabelMap[consoleStatus] || consoleStatus }}
          </Tag>
        </Space>
        <Button type="text" size="small" @click="closeConsole">
          <template #icon><CloseOutlined style="color: #999" /></template>
        </Button>
      </div>
      <div
        ref="consoleBoxRef"
        style="
          background: #1e1e1e;
          border-radius: 0 0 8px 8px;
          padding: 12px 16px;
          height: 360px;
          overflow-y: auto;
          font-family: 'JetBrains Mono', 'Fira Code', 'Consolas', monospace;
          font-size: 13px;
          line-height: 1.7;
          color: #d4d4d4;
          white-space: pre-wrap;
          word-break: break-word;
        "
        @scroll="onConsoleScroll"
      >
        <div v-if="consoleLogLines.length > 0">
          <div
            v-for="entry in consoleLogLines"
            :key="entry.i"
            :style="{ color: entry.color, minHeight: '20px' }"
          >
            {{ entry.line }}
          </div>
        </div>
        <div v-else style="color: #808080">等待日志输出...</div>
      </div>
    </div>
  </Spin>
</template>

<style scoped>
.eval-form-section-title {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-bottom: 12px;
}
.eval-endpoint-panel {
  background: #fafafa;
  padding: 12px 16px;
  border-radius: 8px;
  margin-bottom: 16px;
}
.eval-create-actions {
  margin-top: 8px;
}
.eval-json-block {
  max-height: 280px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
  background: #f5f5f5;
  border-radius: 6px;
  padding: 12px;
  margin: 0;
}
.json-textarea {
  font-family: 'Consolas', 'Courier New', monospace;
  font-size: 12px;
}
</style>

