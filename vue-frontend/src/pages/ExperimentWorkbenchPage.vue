<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import {
  Alert, Button, Card, Col, Descriptions, Divider, Input, InputNumber, Modal, Progress,
  Radio, Row, Select, Space, Spin, Steps, Tag, Timeline, Typography, message,
} from 'ant-design-vue';
import {
  ApiOutlined, BarChartOutlined, CodeOutlined, CloseOutlined, CopyOutlined,
  DatabaseOutlined, EditOutlined, ExperimentOutlined, FileSearchOutlined, FormOutlined,
  PlayCircleOutlined, SafetyCertificateOutlined, SwapOutlined,
} from '@ant-design/icons-vue';
import type { Dataset, DatasetRow, EndpointTarget, EvalScenario, EvalTask, LLMConfig, MetricDefinition, ScenarioMetric } from '../types';
import * as api from '../services/api';
import DatasetCreateModal from '../components/resource/DatasetCreateModal.vue';
import EndpointTargetModal from '../components/resource/EndpointTargetModal.vue';
import LLMConfigModal from '../components/resource/LLMConfigModal.vue';
import ScenarioQuickCreateModal from '../components/resource/ScenarioQuickCreateModal.vue';
import DatasetRowsPanel from '../components/resource/DatasetRowsPanel.vue';

const { Title, Text } = Typography;
const { TextArea } = Input;

const DEFAULT_TEST_INPUT = '请用三句话介绍一下 DeepSeek，并说明它适合做哪些 AI 应用测试。';
const WORKBENCH_DRAFT_STORAGE_KEY = 'ai-eval-platform.workbenchDraft';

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

type EvaluationMode = 'offline' | 'endpoint';
type ResourceSource = 'existing' | 'create' | 'document';
type TestStatus = 'idle' | 'success' | 'failed';

interface MetricOverrideDraft {
  metric_definition_id: number;
  prompt_override?: string | null;
  pass_threshold?: number | null;
  weight?: number | null;
}

interface ExperimentDraft {
  evaluation_mode: EvaluationMode;
  dataset_id?: number;
  endpoint_target_id?: number;
  scenario_id?: number;
  llm_config_id?: number;
  task_id?: number;
  metric_overrides?: MetricOverrideDraft[];
  selected_metric_definition_id?: number;
  last_debug_success?: boolean;
}

const loadWorkbenchDraft = (): ExperimentDraft => {
  try {
    const raw = window.localStorage.getItem(WORKBENCH_DRAFT_STORAGE_KEY);
    if (!raw) return { evaluation_mode: 'offline' };
    const parsed = JSON.parse(raw);
    return {
      evaluation_mode: parsed.evaluation_mode === 'endpoint' ? 'endpoint' : 'offline',
      dataset_id: typeof parsed.dataset_id === 'number' ? parsed.dataset_id : undefined,
      endpoint_target_id: typeof parsed.endpoint_target_id === 'number' ? parsed.endpoint_target_id : undefined,
      scenario_id: typeof parsed.scenario_id === 'number' ? parsed.scenario_id : undefined,
      llm_config_id: typeof parsed.llm_config_id === 'number' ? parsed.llm_config_id : undefined,
      task_id: typeof parsed.task_id === 'number' ? parsed.task_id : undefined,
      selected_metric_definition_id: typeof parsed.selected_metric_definition_id === 'number'
        ? parsed.selected_metric_definition_id
        : undefined,
      metric_overrides: Array.isArray(parsed.metric_overrides)
        ? parsed.metric_overrides
          .filter((item: any) => typeof item?.metric_definition_id === 'number')
          .map((item: any) => ({
            metric_definition_id: item.metric_definition_id,
            prompt_override: typeof item.prompt_override === 'string' ? item.prompt_override : item.prompt_override === null ? null : undefined,
            pass_threshold: typeof item.pass_threshold === 'number' ? item.pass_threshold : item.pass_threshold === null ? null : undefined,
            weight: typeof item.weight === 'number' ? item.weight : item.weight === null ? null : undefined,
          }))
        : undefined,
      last_debug_success: typeof parsed.last_debug_success === 'boolean' ? parsed.last_debug_success : undefined,
    };
  } catch {
    return { evaluation_mode: 'offline' };
  }
};

const getMetricPromptTemplate = (scenarioMetric?: ScenarioMetric | null) => {
  if (!scenarioMetric) return '';
  const override = scenarioMetric.prompt_override?.trim();
  if (override) return override;
  const config = scenarioMetric.metric_definition?.config || {};
  if (scenarioMetric.metric_definition?.metric_type === 'aspect_critic') {
    return String(config.definition || config.description || scenarioMetric.metric_definition?.display_name || '');
  }
  return String(config.prompt || config.definition || config.description || '');
};

const getMetricScoreRange = (metric?: MetricDefinition) => {
  if (!metric) return '0 到 1';
  const allowed = metric.config?.allowed_values;
  if (metric.metric_type === 'numeric' && Array.isArray(allowed) && allowed.length >= 2) {
    return `${allowed[0]} 到 ${allowed[1]}`;
  }
  if (metric.metric_type === 'discrete' && Array.isArray(allowed)) {
    return allowed.join(' / ');
  }
  if (metric.metric_type === 'aspect_critic') return '0 或 1';
  return '0 到 1';
};

const promptVariableRegex = /(?<!\{)\{([a-zA-Z_][a-zA-Z0-9_]*(?:\.[a-zA-Z_][a-zA-Z0-9_]*)*)\}(?!\})/g;

const resolvePromptVariable = (context: Record<string, any>, variable: string) => {
  if (Object.prototype.hasOwnProperty.call(context, variable)) return context[variable];
  return variable.split('.').reduce((current: any, part) => {
    if (current && typeof current === 'object' && Object.prototype.hasOwnProperty.call(current, part)) {
      return current[part];
    }
    return undefined;
  }, context);
};

const renderPromptPreview = (template: string, context: Record<string, any>) =>
  template.replace(promptVariableRegex, (_match, variable) => {
    const value = resolvePromptVariable(context, variable);
    if (value === undefined || value === null) return '';
    return typeof value === 'object' ? JSON.stringify(value, null, 2) : String(value);
  });

const extractPromptVariables = (template: string) =>
  Array.from(template.matchAll(promptVariableRegex)).map((match) => match[1]);

const router = useRouter();
const draft = ref<ExperimentDraft>(loadWorkbenchDraft());
const currentStep = ref(0);
const datasets = ref<Dataset[]>([]);
const endpointTargets = ref<EndpointTarget[]>([]);
const scenarios = ref<EvalScenario[]>([]);
const llmConfigs = ref<LLMConfig[]>([]);
const metrics = ref<MetricDefinition[]>([]);
const tasks = ref<EvalTask[]>([]);
const sampleRow = ref<DatasetRow | null>(null);
const loading = ref(false);
const resourcesLoaded = ref(false);
const creating = ref(false);
const debugging = ref(false);
const debugResult = ref<any>(null);
const debugModalOpen = ref(false);
const testingEndpoint = ref(false);
const testingLLM = ref(false);
const endpointTestInput = ref(DEFAULT_TEST_INPUT);
const endpointTestStatus = ref<TestStatus>('idle');
const endpointTestResult = ref<any>(null);
const llmTestStatus = ref<TestStatus>('idle');
const llmTestMessage = ref('');
const datasetSource = ref<ResourceSource>('existing');
const endpointSource = ref<ResourceSource>('existing');
const scenarioSource = ref<ResourceSource>('existing');
const llmSource = ref<ResourceSource>('existing');
const datasetModalOpen = ref(false);
const endpointModalOpen = ref(false);
const scenarioModalOpen = ref(false);
const llmModalOpen = ref(false);
const consoleTaskId = ref<number | null>(null);
const consoleLogs = ref('');
const consoleStatus = ref('');
let consoleTimer: ReturnType<typeof setInterval> | null = null;
const consoleBoxRef = ref<HTMLDivElement | null>(null);
let userScrolledUp = false;

const selectedDataset = computed(() => datasets.value.find((item) => item.id === draft.value.dataset_id));
const selectedEndpoint = computed(() => endpointTargets.value.find((item) => item.id === draft.value.endpoint_target_id));
const selectedScenario = computed(() => scenarios.value.find((item) => item.id === draft.value.scenario_id));
const selectedLLM = computed(() => llmConfigs.value.find((item) => item.id === draft.value.llm_config_id));
const currentTask = computed(() => tasks.value.find((item) => item.id === draft.value.task_id));
const activeTasks = computed(() => tasks.value.filter((item) => item.status === 'pending' || item.status === 'running'));

const handleDatasetUpdated = (nextDataset: Dataset) => {
  datasets.value = datasets.value.map((item) => (item.id === nextDataset.id ? nextDataset : item));
};

const fetchAll = async () => {
  loading.value = true;
  try {
    const [ds, et, sc, lc, metricData, taskData] = await Promise.all([
      api.listDatasets(),
      api.listEndpointTargets(),
      api.listScenarios(),
      api.listLLMConfigs(),
      api.listMetrics(),
      api.listEvaluations(),
    ]);
    datasets.value = Array.isArray(ds) ? ds : [];
    endpointTargets.value = Array.isArray(et) ? et : [];
    scenarios.value = Array.isArray(sc) ? sc : [];
    llmConfigs.value = Array.isArray(lc) ? lc : [];
    metrics.value = Array.isArray(metricData) ? metricData : [];
    const normalizedTasks = Array.isArray(taskData) ? taskData : taskData?.items || [];
    tasks.value = normalizedTasks;
  } catch {
    message.error('加载工作台数据失败');
  } finally {
    loading.value = false;
    resourcesLoaded.value = true;
  }
};

const openScenarioCreateModal = async () => {
  await fetchAll();
  scenarioModalOpen.value = true;
};

const openConsole = (taskId: number) => {
  consoleTaskId.value = taskId;
  consoleLogs.value = '';
  consoleStatus.value = '';
  userScrolledUp = false;
};

const closeConsole = () => {
  consoleTaskId.value = null;
  consoleLogs.value = '';
  consoleStatus.value = '';
  if (consoleTimer) {
    clearInterval(consoleTimer);
    consoleTimer = null;
  }
};

onMounted(() => {
  fetchAll();
});

watch(resourcesLoaded, () => {
  if (!resourcesLoaded.value) return;
  const prev = draft.value;
  const datasetExists = !prev.dataset_id || datasets.value.some((item) => item.id === prev.dataset_id);
  const endpointExists = !prev.endpoint_target_id || endpointTargets.value.some((item) => item.id === prev.endpoint_target_id);
  const scenarioExists = !prev.scenario_id || scenarios.value.some((item) => item.id === prev.scenario_id);
  const llmExists = !prev.llm_config_id || llmConfigs.value.some((item) => item.id === prev.llm_config_id);
  const taskExists = !prev.task_id || tasks.value.some((item) => item.id === prev.task_id);
  if (datasetExists && endpointExists && scenarioExists && llmExists && taskExists) return;
  draft.value = {
    ...prev,
    dataset_id: datasetExists ? prev.dataset_id : undefined,
    endpoint_target_id: endpointExists ? prev.endpoint_target_id : undefined,
    scenario_id: scenarioExists ? prev.scenario_id : undefined,
    llm_config_id: llmExists ? prev.llm_config_id : undefined,
    task_id: taskExists ? prev.task_id : undefined,
    metric_overrides: scenarioExists ? prev.metric_overrides : [],
    selected_metric_definition_id: scenarioExists ? prev.selected_metric_definition_id : undefined,
    last_debug_success: undefined,
  };
});

watch(
  () => draft.value.dataset_id,
  (val) => {
    if (!val) {
      sampleRow.value = null;
      return;
    }
    api.listDatasetRows(val, 1, 1)
      .then((data) => { sampleRow.value = data?.items?.[0] || null; })
      .catch(() => { sampleRow.value = null; });
  }
);

watch(draft, (val) => {
  window.localStorage.setItem(WORKBENCH_DRAFT_STORAGE_KEY, JSON.stringify(val));
}, { deep: true });

watch(
  () => draft.value.task_id,
  (val) => {
    if (!val) return;
    const timer = setInterval(async () => {
      try {
        const data = await api.listEvaluations();
        const nextTasks = Array.isArray(data) ? data : data?.items || [];
        tasks.value = nextTasks;
      } catch {
        // Keep the current screen stable; the user can refresh manually.
      }
    }, 1500);
    onBeforeUnmount(() => clearInterval(timer));
  }
);

watch(consoleTaskId, (val) => {
  if (val === null) return;
  const pollLogs = async () => {
    try {
      const data = await api.getEvaluationLogs(val);
      consoleLogs.value = data.logs || '';
      consoleStatus.value = data.status || '';
      if (!userScrolledUp && consoleBoxRef.value) {
        setTimeout(() => {
          const box = consoleBoxRef.value;
          if (box) box.scrollTop = box.scrollHeight;
        }, 100);
      }
    } catch {
      // Logs are best-effort; task polling above keeps progress visible.
    }
  };
  pollLogs();
  consoleTimer = setInterval(pollLogs, 1000);
  onBeforeUnmount(() => {
    if (consoleTimer) {
      clearInterval(consoleTimer);
      consoleTimer = null;
    }
  });
});

const endpointProducedFields = computed(() => {
  const mapping = selectedEndpoint.value?.response_mapping || {};
  const produced = new Set<string>();
  if (mapping.response_path) produced.add('response');
  if (mapping.retrieved_contexts_path) produced.add('retrieved_contexts');
  if (mapping.retrieved_context_ids_path) produced.add('retrieved_context_ids');
  if (mapping.tool_calls_path) produced.add('tool_calls');
  return produced;
});

const compatibility = computed(() => {
  if (!selectedDataset.value || !selectedScenario.value) {
    return { ok: true, missingFields: [] as string[], message: '选择数据集和评测标准后会自动检查字段。' };
  }
  if (selectedDataset.value.sample_type !== selectedScenario.value.sample_type) {
    return {
      ok: false,
      missingFields: [] as string[],
      message: `样本类型不匹配：数据集是 ${selectedDataset.value.sample_type}，场景需要 ${selectedScenario.value.sample_type}。`,
    };
  }
  const datasetFields = new Set((selectedDataset.value.field_schema || []).map((field) => field.name));
  const requiredFields = new Set<string>();
  (selectedScenario.value.metrics || []).forEach((scenarioMetric) => {
    const metricName = scenarioMetric.metric_definition?.name;
    (metricName ? metricRequiredFields[metricName] || [] : []).forEach((field) => requiredFields.add(field));
  });
  const missingFields = Array.from(requiredFields).filter((field) => {
    if (datasetFields.has(field)) return false;
    return draft.value.evaluation_mode === 'endpoint' ? !endpointProducedFields.value.has(field) : true;
  });
  if (missingFields.length > 0) {
    return {
      ok: false,
      missingFields,
      message: `数据集缺少当前场景必需字段：${missingFields.join(', ')}。`,
    };
  }
  return { ok: true, missingFields: [] as string[], message: '数据集字段满足当前场景的核心指标要求。' };
});

const steps = computed(() => {
  const base = [
    { key: 'mode', title: '选择评测模式', icon: () => h(ExperimentOutlined) },
    { key: 'dataset', title: '准备测试数据', icon: () => h(DatabaseOutlined) },
  ];
  if (draft.value.evaluation_mode === 'endpoint') {
    base.push({ key: 'endpoint', title: '配置被测接口', icon: () => h(ApiOutlined) });
  }
  base.push(
    { key: 'scenario', title: '选择评测标准', icon: () => h(SafetyCertificateOutlined) },
    { key: 'llm', title: '配置 Judge LLM', icon: () => h(FormOutlined) },
    { key: 'prompt', title: '配置 Prompt 模板', icon: () => h(EditOutlined) },
    { key: 'run', title: '执行评测', icon: () => h(PlayCircleOutlined) },
    { key: 'report', title: '查看报告', icon: () => h(BarChartOutlined) },
    { key: 'review', title: '人工复核/盲测', icon: () => h(SwapOutlined) },
  );
  return base;
});

watch(currentStep, (val) => {
  if (val > steps.value.length - 1) {
    currentStep.value = steps.value.length - 1;
  }
});

const stepIndex = (key: string) => steps.value.findIndex((item) => item.key === key);
const isTaskDone = computed(() => currentTask.value?.status === 'completed');
const customPromptCount = computed(() =>
  (selectedScenario.value?.metrics || []).filter((item) => item.prompt_override).length
);
const selectedScenarioMetricCount = computed(() => selectedScenario.value?.metrics?.length || 0);
const datasetReady = computed(() => Boolean(selectedDataset.value && selectedDataset.value.row_count > 0));
const endpointExtractedFields = computed(() => endpointTestResult.value?.extracted_fields || {});
const endpointExtractedResponse = computed(() => endpointExtractedFields.value.response);
const endpointResponseParsed = computed(() =>
  endpointExtractedResponse.value !== null
  && endpointExtractedResponse.value !== undefined
  && endpointExtractedResponse.value !== ''
);
const selectedScenarioMetrics = computed(() => selectedScenario.value?.metrics || []);
const selectedMetricDefinitionId = computed(
  () => draft.value.selected_metric_definition_id
    || selectedScenarioMetrics.value[0]?.metric_definition_id
);
const selectedScenarioMetric = computed(() =>
  selectedScenarioMetrics.value.find((item) => item.metric_definition_id === selectedMetricDefinitionId.value)
  || selectedScenarioMetrics.value[0]
);
const selectedMetricOverride = computed(() =>
  (draft.value.metric_overrides || [])
    .find((item) => item.metric_definition_id === selectedScenarioMetric.value?.metric_definition_id)
);
const effectivePromptTemplate = computed(() => {
  const override = selectedMetricOverride.value;
  if (override && Object.prototype.hasOwnProperty.call(override, 'prompt_override')) {
    return override.prompt_override || '';
  }
  return getMetricPromptTemplate(selectedScenarioMetric.value);
});
const effectivePassThreshold = computed(() => {
  const override = selectedMetricOverride.value;
  if (override && Object.prototype.hasOwnProperty.call(override, 'pass_threshold')) {
    return override.pass_threshold ?? null;
  }
  return selectedScenarioMetric.value?.pass_threshold ?? null;
});
const effectiveWeight = computed(() => {
  const override = selectedMetricOverride.value;
  if (override && Object.prototype.hasOwnProperty.call(override, 'weight')) {
    return override.weight ?? null;
  }
  return selectedScenarioMetric.value?.weight ?? 1;
});
const promptOverrideCount = computed(() =>
  (draft.value.metric_overrides || []).filter((item) => {
    const scenarioMetric = selectedScenarioMetrics.value.find((metric) => metric.metric_definition_id === item.metric_definition_id);
    return item.prompt_override !== undefined && (item.prompt_override || '') !== getMetricPromptTemplate(scenarioMetric);
  }).length
);

watch(selectedScenarioMetrics, (scenarioMetrics) => {
  if (!scenarioMetrics.length) return;
  if (scenarioMetrics.some((item) => item.metric_definition_id === draft.value.selected_metric_definition_id)) {
    return;
  }
  draft.value = {
    ...draft.value,
    selected_metric_definition_id: scenarioMetrics[0].metric_definition_id,
  };
});

const executionBlocks = computed(() => {
  const blocks: string[] = [];
  if (!selectedDataset.value) {
    blocks.push('未选择测试数据集');
  } else if (selectedDataset.value.row_count <= 0) {
    blocks.push('数据集还没有数据行，请先导入数据或添加一行');
  }
  if (draft.value.evaluation_mode === 'endpoint' && !selectedEndpoint.value) {
    blocks.push('接口实时评测需要选择被测接口');
  }
  if (!selectedScenario.value) {
    blocks.push('未选择评测场景/评测标准');
  } else if ((selectedScenario.value.metrics || []).length === 0) {
    blocks.push('当前评测场景没有指标，请先添加至少 1 个指标');
  }
  if (selectedDataset.value && selectedScenario.value && !compatibility.value.ok) {
    blocks.push(compatibility.value.message);
  }
  if (!selectedLLM.value) {
    blocks.push('未选择 Judge LLM 配置');
  }
  return blocks;
});

const executionWarnings = computed(() => {
  const warnings: string[] = [];
  if (draft.value.evaluation_mode === 'endpoint' && selectedEndpoint.value && endpointTestStatus.value !== 'success') {
    warnings.push('建议先试跑被测接口，确认请求模板、鉴权和字段映射都可用');
  }
  if (draft.value.evaluation_mode === 'endpoint' && endpointTestStatus.value === 'success' && !endpointResponseParsed.value) {
    warnings.push('接口试跑成功但没有解析出 response 字段，评测可能无法评分');
  }
  if (selectedLLM.value && llmTestStatus.value !== 'success') {
    warnings.push('建议先测试 Judge LLM 连接，避免任务开始后才失败');
  }
  if (!draft.value.last_debug_success) {
    warnings.push('建议先完成评测流程验证，确认 Prompt、变量和 Judge 返回都符合预期');
  }
  return warnings;
});

const canProceed = (key: string) => {
  if (key === 'mode') return true;
  if (key === 'dataset') return datasetReady.value;
  if (key === 'endpoint') return draft.value.evaluation_mode !== 'endpoint' || Boolean(draft.value.endpoint_target_id);
  if (key === 'scenario') return Boolean(draft.value.scenario_id) && selectedScenarioMetricCount.value > 0 && compatibility.value.ok;
  if (key === 'llm') return Boolean(draft.value.llm_config_id);
  if (key === 'prompt') return selectedScenarioMetricCount.value > 0;
  if (key === 'run') return Boolean(draft.value.task_id);
  if (key === 'report') return Boolean(isTaskDone.value);
  if (key === 'review') return Boolean(isTaskDone.value);
  return false;
};

const getStepStatus = (index: number): 'wait' | 'process' | 'finish' | 'error' => {
  const key = steps.value[index]?.key;
  if (index === currentStep.value) {
    if (key === 'dataset' && selectedDataset.value && selectedDataset.value.row_count <= 0) return 'error';
    if (key === 'scenario' && draft.value.dataset_id && draft.value.scenario_id && !compatibility.value.ok) return 'error';
    if (key === 'scenario' && selectedScenario.value && selectedScenarioMetricCount.value === 0) return 'error';
    return 'process';
  }
  if (index < currentStep.value && canProceed(key)) return 'finish';
  return 'wait';
};

const goNext = () => {
  if (currentStep.value < steps.value.length - 1) currentStep.value += 1;
};

const goPrev = () => {
  if (currentStep.value > 0) currentStep.value -= 1;
};

const handleModeChange = (mode: EvaluationMode) => {
  draft.value = {
    ...draft.value,
    evaluation_mode: mode,
    endpoint_target_id: mode === 'endpoint' ? draft.value.endpoint_target_id : undefined,
    last_debug_success: undefined,
  };
};

const updateMetricOverride = (metricDefinitionId: number, patch: Partial<MetricOverrideDraft>) => {
  const existing = draft.value.metric_overrides || [];
  const current = existing.find((item) => item.metric_definition_id === metricDefinitionId);
  const nextItem = { metric_definition_id: metricDefinitionId, ...(current || {}), ...patch };
  draft.value = {
    ...draft.value,
    last_debug_success: undefined,
    metric_overrides: [
      nextItem,
      ...existing.filter((item) => item.metric_definition_id !== metricDefinitionId),
    ],
  };
};

const copyVariable = async (variable: string) => {
  try {
    await navigator.clipboard.writeText(variable);
    message.success(`已复制 ${variable}`);
  } catch {
    message.warning('复制失败，请手动复制变量');
  }
};

const handleTestEndpoint = async () => {
  if (!selectedEndpoint.value) {
    message.warning('请先选择被测接口');
    return;
  }
  testingEndpoint.value = true;
  endpointTestStatus.value = 'idle';
  endpointTestResult.value = null;
  try {
    const result = await api.testEndpointTarget(selectedEndpoint.value.id, {
      row_data: { user_input: endpointTestInput.value || selectedEndpoint.value.default_test_input || DEFAULT_TEST_INPUT },
    });
    endpointTestResult.value = result;
    if (result.success) {
      endpointTestStatus.value = 'success';
      message.success('接口试跑成功');
    } else {
      endpointTestStatus.value = 'failed';
      message.error(`接口试跑失败: ${result.message || '未知错误'}`);
    }
  } catch {
    endpointTestStatus.value = 'failed';
    message.error('接口试跑请求失败');
  } finally {
    testingEndpoint.value = false;
  }
};

const handleTestLLM = async () => {
  if (!selectedLLM.value) {
    message.warning('请先选择 LLM 配置');
    return;
  }
  testingLLM.value = true;
  llmTestStatus.value = 'idle';
  llmTestMessage.value = '';
  try {
    const result = await api.testLLMConfig(selectedLLM.value.id);
    llmTestMessage.value = result.message || '';
    if (result.success) {
      llmTestStatus.value = 'success';
      message.success('LLM 连接测试成功');
    } else {
      llmTestStatus.value = 'failed';
      message.error(result.message || 'LLM 连接测试失败');
    }
  } catch {
    llmTestStatus.value = 'failed';
    llmTestMessage.value = 'LLM 连接测试请求失败';
    message.error('LLM 连接测试请求失败');
  } finally {
    testingLLM.value = false;
  }
};

const buildEvaluationPayload = () => {
  const timestamp = new Date().toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  });
  const payload: Record<string, any> = {
    name: `工作台评测 ${timestamp}`,
    evaluation_mode: draft.value.evaluation_mode,
    dataset_id: draft.value.dataset_id,
    scenario_id: draft.value.scenario_id,
    llm_config_id: draft.value.llm_config_id,
    result_save_mode: 'task_only',
    metric_overrides: draft.value.metric_overrides || [],
  };
  if (draft.value.evaluation_mode === 'endpoint' && selectedEndpoint.value) {
    payload.endpoint_target_id = selectedEndpoint.value.id;
    payload.target_config = {
      endpoint_url: selectedEndpoint.value.endpoint_url,
      transport_mode: selectedEndpoint.value.transport_mode || 'json',
      authorization: '',
      extra_headers: selectedEndpoint.value.extra_headers || '{}',
      request_body_template: selectedEndpoint.value.request_body_template,
    };
    payload.response_mapping = selectedEndpoint.value.response_mapping || {};
  }
  return payload;
};

const handleDebugEvaluation = async () => {
  if (executionBlocks.value.length > 0) {
    message.warning(executionBlocks.value[0]);
    return;
  }
  debugging.value = true;
  try {
    const result = await api.debugEvaluation(buildEvaluationPayload());
    debugResult.value = result;
    debugModalOpen.value = true;
    draft.value = { ...draft.value, last_debug_success: Boolean(result.success) };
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

const createEvaluation = async () => {
  if (executionBlocks.value.length > 0) {
    message.warning(executionBlocks.value[0]);
    return;
  }
  const payload = buildEvaluationPayload();
  creating.value = true;
  try {
    const created = await api.createEvaluation(payload);
    draft.value = { ...draft.value, task_id: created.id };
    tasks.value = [created, ...tasks.value.filter((item) => item.id !== created.id)];
    openConsole(created.id);
    message.success('评测任务已创建');
    currentStep.value = stepIndex('run');
  } catch {
    message.error('创建评测任务失败');
  } finally {
    creating.value = false;
  }
};

const taskPercent = computed(() => {
  const task = currentTask.value;
  return task?.total_rows
    ? Math.min(100, Math.round(((task.completed_rows || 0) / task.total_rows) * 100))
    : Math.round((task?.progress || 0) * 100);
});

const renderJsonBlock = (value: any) =>
  h('pre', {
    style: {
      maxHeight: '280px',
      overflow: 'auto',
      whiteSpace: 'pre-wrap',
      wordBreak: 'break-word',
      background: '#f5f5f5',
      borderRadius: '6px',
      padding: '12px',
      margin: 0,
    },
  }, typeof value === 'string' ? value : JSON.stringify(value ?? {}, null, 2));

const consoleLineColor = (line: string): string => {
  if (line.includes('✓')) return '#4ec9b0';
  if (line.includes('✗')) return '#f44747';
  if (line.includes('⚠')) return '#dcdcaa';
  if (line.includes('══')) return '#569cd6';
  if (line.includes('──')) return '#808080';
  if (line.includes('▸')) return '#9cdcfe';
  return '#d4d4d4';
};

const currentKey = computed(() => steps.value[currentStep.value]?.key);

const datasetVariables = computed(() =>
  (selectedDataset.value?.field_schema || []).map((field) => ({
    key: `dataset.${field.name}`,
    label: field.description ? `${field.name} · ${field.description}` : field.name,
  }))
);

const endpointVariables = computed(() =>
  draft.value.evaluation_mode === 'endpoint'
    ? [
        ...Array.from(endpointProducedFields.value).map((field) => ({ key: `endpoint.${field}`, label: field })),
        { key: 'endpoint.raw_response', label: 'raw_response' },
        { key: 'endpoint.status_code', label: 'status_code' },
        { key: 'endpoint.latency_ms', label: 'latency_ms' },
        { key: 'endpoint.request_body', label: 'request_body' },
      ]
    : []
);

const metricVariables = [
  'metric.name',
  'metric.display_name',
  'metric.description',
  'metric.metric_type',
  'metric.score_range',
  'metric.pass_threshold',
  'metric.weight',
];

const promptPreview = computed(() => {
  const datasetData = sampleRow.value?.data || {};
  const endpointData = {
    ...(endpointTestResult.value?.extracted_fields || {}),
    raw_response: endpointTestResult.value?.raw_response,
    status_code: endpointTestResult.value?.status_code,
    latency_ms: endpointTestResult.value?.latency_ms,
    request_body: endpointTestResult.value?.request_body,
  };
  const metricData = {
    name: selectedScenarioMetric.value?.metric_definition?.name,
    display_name: selectedScenarioMetric.value?.metric_definition?.display_name,
    description: selectedScenarioMetric.value?.metric_definition?.config?.description,
    metric_type: selectedScenarioMetric.value?.metric_definition?.metric_type,
    score_range: getMetricScoreRange(selectedScenarioMetric.value?.metric_definition),
    pass_threshold: effectivePassThreshold.value,
    weight: effectiveWeight.value,
  };
  const previewContext = {
    ...datasetData,
    ...endpointData,
    dataset: datasetData,
    endpoint: endpointData,
    metric: metricData,
  };
  return renderPromptPreview(effectivePromptTemplate.value, previewContext);
});

const missingVariables = computed(() => {
  const datasetData = sampleRow.value?.data || {};
  const endpointData = {
    ...(endpointTestResult.value?.extracted_fields || {}),
    raw_response: endpointTestResult.value?.raw_response,
    status_code: endpointTestResult.value?.status_code,
    latency_ms: endpointTestResult.value?.latency_ms,
    request_body: endpointTestResult.value?.request_body,
  };
  const metricData = {
    name: selectedScenarioMetric.value?.metric_definition?.name,
    display_name: selectedScenarioMetric.value?.metric_definition?.display_name,
    description: selectedScenarioMetric.value?.metric_definition?.config?.description,
    metric_type: selectedScenarioMetric.value?.metric_definition?.metric_type,
    score_range: getMetricScoreRange(selectedScenarioMetric.value?.metric_definition),
    pass_threshold: effectivePassThreshold.value,
    weight: effectiveWeight.value,
  };
  const previewContext = {
    ...datasetData,
    ...endpointData,
    dataset: datasetData,
    endpoint: endpointData,
    metric: metricData,
  };
  const referencedVariables = extractPromptVariables(effectivePromptTemplate.value);
  return referencedVariables.filter((variable) => {
    const value = resolvePromptVariable(previewContext, variable);
    return value === undefined || value === null || value === '' || (Array.isArray(value) && value.length === 0);
  });
});

const onConsoleScroll = () => {
  const el = consoleBoxRef.value;
  if (!el) return;
  const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 40;
  userScrolledUp = !atBottom;
};
</script>

<template>
  <Spin :spinning="loading">
    <Space direction="vertical" :size="16" style="width: 100%">
      <div>
        <Title :level="3" style="margin-bottom: 4px">评测实验工作台</Title>
        <Text type="secondary">按一次完整 AI 评测实验的顺序完成准备、执行、报告和人工复核。</Text>
      </div>
      <Alert
        v-if="!currentTask && draft.task_id"
        type="warning"
        show-icon
        :message="`未找到上次工作台任务 #${draft.task_id}`"
        description="工作台已恢复上次草稿，但该任务没有出现在评测任务列表中。可以进入评测执行查看全部历史任务，或重新创建本次实验。"
      >
        <template #action>
          <Button size="small" @click="router.push('/evaluations')">去评测执行</Button>
        </template>
      </Alert>
      <Alert
        v-if="!draft.task_id && activeTasks.length > 0"
        type="info"
        show-icon
        :message="`当前有 ${activeTasks.length} 个评测任务正在执行或等待中`"
        description="这些任务来自后端任务列表，即使不是当前工作台草稿创建，也可以到评测执行查看进度和日志。"
      >
        <template #action>
          <Button size="small" @click="router.push('/evaluations')">查看任务</Button>
        </template>
      </Alert>

      <Row :gutter="16" align="top">
        <Col :xs="24" :lg="7" :xl="6">
          <Card title="实验流程">
            <Steps
              direction="vertical"
              :current="currentStep"
              :items="steps.map((step, index) => ({
                title: step.title,
                icon: step.icon(),
                status: getStepStatus(index),
                description: index < currentStep && canProceed(step.key) ? '已完成' : undefined,
              }))"
              @change="(val: number) => (currentStep = val)"
            />
          </Card>
          <Card title="当前实验摘要" size="small" style="margin-top: 16px">
            <Timeline
              :items="[
                { color: 'blue', children: draft.evaluation_mode === 'endpoint' ? '接口实时评测' : '已有结果评测' },
                { color: datasetReady ? 'green' : draft.dataset_id ? 'orange' : 'gray', children: selectedDataset ? `${selectedDataset.name} · ${selectedDataset.row_count} 条` : '未选择数据集' },
                ...(draft.evaluation_mode === 'endpoint' ? [{ color: draft.endpoint_target_id ? 'green' : 'gray', children: selectedEndpoint?.name || '未选择被测接口' }] : []),
                { color: draft.scenario_id && selectedScenarioMetricCount > 0 && compatibility.ok ? 'green' : draft.scenario_id ? 'orange' : 'gray', children: selectedScenario?.name || '未选择评测标准' },
                { color: draft.llm_config_id ? 'green' : 'gray', children: selectedLLM?.name || '未选择 Judge LLM' },
                { color: selectedScenarioMetricCount > 0 ? 'green' : 'gray', children: `Prompt 模板 ${promptOverrideCount} 个本次覆盖` },
                { color: draft.last_debug_success ? 'green' : 'gray', children: draft.last_debug_success ? '流程验证通过' : '未完成流程验证' },
                { color: isTaskDone ? 'green' : draft.task_id ? 'orange' : 'gray', children: currentTask?.name || '未创建任务' },
              ]"
            />
          </Card>
        </Col>
        <Col :xs="24" :lg="17" :xl="18">
          <Card style="min-height: 520px">
            <template #extra>
              <Space>
                <Button :disabled="currentStep === 0" @click="goPrev">上一步</Button>
                <Button
                  type="primary"
                  :disabled="currentStep === steps.length - 1 || !canProceed(steps[currentStep]?.key || '')"
                  @click="goNext"
                >
                  下一步
                </Button>
              </Space>
            </template>

            <template v-if="currentKey === 'mode'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">选择评测模式</Title>
                <Radio.Group
                  :value="draft.evaluation_mode"
                  option-type="button"
                  button-style="solid"
                  :options="[
                    { label: '已有结果评测', value: 'offline' },
                    { label: '接口实时评测', value: 'endpoint' },
                  ]"
                  @change="(e: any) => handleModeChange(e.target.value)"
                />
                <Alert
                  type="info"
                  show-icon
                  :message="draft.evaluation_mode === 'endpoint' ? '接口实时评测' : '已有结果评测'"
                  :description="draft.evaluation_mode === 'endpoint'
                    ? '测试同学只需要准备输入集、被测接口和评估标准，平台会先调用业务接口，再复用现有 Judge 指标评分。'
                    : '数据集中已经包含 response、retrieved_contexts 等被测输出字段，平台直接对已有结果评分。'"
                />
              </Space>
            </template>

            <template v-else-if="currentKey === 'dataset'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">准备测试数据</Title>
                <Radio.Group
                  :value="datasetSource"
                  option-type="button"
                  button-style="solid"
                  :options="[
                    { label: '使用已有数据集', value: 'existing' },
                    { label: '新建数据集', value: 'create' },
                    { label: '上传文档自动生成', value: 'document' },
                  ]"
                  @change="(e: any) => (datasetSource = e.target.value)"
                />
                <template v-if="datasetSource === 'existing'">
                  <Select
                    show-search
                    option-filter-prop="label"
                    style="width: 520px; max-width: 100%"
                    placeholder="选择已有数据集"
                    :value="draft.dataset_id"
                    :options="datasets.map((dataset) => ({
                      label: `${dataset.name} · ${dataset.sample_type} · ${dataset.row_count} 条`,
                      value: dataset.id,
                    }))"
                    @change="(v: any) => { draft = { ...draft, dataset_id: v, last_debug_success: undefined }; }"
                  />
                </template>
                <Card v-else-if="datasetSource === 'create'" size="small">
                  <Space direction="vertical" :size="12">
                    <Text>先创建数据集字段结构；创建成功后继续在本节点导入数据或添加一行。</Text>
                    <Button type="primary" @click="datasetModalOpen = true">打开新建数据集弹窗</Button>
                  </Space>
                </Card>
                <Card v-else size="small" title="上传文档自动生成测试数据">
                  <Space direction="vertical" :size="12">
                    <Text>
                      上传知识库、产品文档或业务材料后，系统会自动解析分片，生成 user_input、reference 等测试数据字段，并同步为普通数据集。
                    </Text>
                    <Alert
                      type="info"
                      show-icon
                      message="这是测试数据来源之一"
                      description="当前实现复用文档生成任务页面；生成完成后回到这里选择新生成的数据集继续评测。"
                    />
                    <Button type="primary" @click="router.push('/datasets/rag-builder')">
                      <template #icon><FileSearchOutlined /></template>
                      去上传文档生成测试数据
                    </Button>
                  </Space>
                </Card>
                <Alert
                  v-if="datasets.length === 0"
                  type="warning"
                  show-icon
                  message="还没有数据集"
                  description="可在当前节点新建数据集，表单与数据管理页面保持一致。"
                />
                <Alert
                  type="info"
                  show-icon
                  :message="draft.evaluation_mode === 'endpoint' ? '接口实时评测的数据准备要求' : '已有结果评测的数据准备要求'"
                  :description="draft.evaluation_mode === 'endpoint'
                    ? '至少需要有输入字段，例如 user_input；如果指标会参考答案或业务标准，建议同时准备 reference、rubrics 等字段。接口返回的 response 可由被测接口映射产生。'
                    : '数据集中需要已经包含被测输出，例如 response；如果指标依赖召回、工具或参考答案，还需要 retrieved_contexts、tool_calls、reference 等字段。'"
                />
                <template v-if="selectedDataset">
                  <Card size="small">
                    <Descriptions size="small" :column="2">
                      <Descriptions.Item label="数据集">{{ selectedDataset.name }}</Descriptions.Item>
                      <Descriptions.Item label="样本类型">{{ selectedDataset.sample_type }}</Descriptions.Item>
                      <Descriptions.Item label="样本数">
                        <Tag :color="selectedDataset.row_count > 0 ? 'green' : 'orange'">{{ selectedDataset.row_count }}</Tag>
                      </Descriptions.Item>
                      <Descriptions.Item label="字段">
                        <Space wrap>
                          <Tag v-for="field in selectedDataset.field_schema || []" :key="field.name">{{ field.name }}</Tag>
                        </Space>
                      </Descriptions.Item>
                    </Descriptions>
                  </Card>
                  <Alert
                    v-if="selectedDataset.row_count <= 0"
                    type="warning"
                    show-icon
                    message="数据集还没有数据行"
                    description="只有创建字段结构还不能开始评测，请在下面导入文件或手动添加一行测试数据。"
                  />
                  <DatasetRowsPanel
                    :dataset="selectedDataset"
                    compact
                    @dataset-updated="handleDatasetUpdated"
                  />
                </template>
              </Space>
            </template>

            <template v-else-if="currentKey === 'endpoint'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">配置被测接口</Title>
                <Radio.Group
                  :value="endpointSource"
                  option-type="button"
                  button-style="solid"
                  :options="[
                    { label: '使用已有接口', value: 'existing' },
                    { label: '新建被测接口', value: 'create' },
                  ]"
                  @change="(e: any) => (endpointSource = e.target.value)"
                />
                <template v-if="endpointSource === 'existing'">
                  <Select
                    show-search
                    option-filter-prop="label"
                    style="width: 560px; max-width: 100%"
                    placeholder="选择已保存被测接口"
                    :value="draft.endpoint_target_id"
                    :options="endpointTargets.map((target) => ({
                      label: `${target.name} · ${target.transport_mode.toUpperCase()} · ${target.response_mapping?.response_path || '-'}`,
                      value: target.id,
                    }))"
                    @change="(v: any) => {
                      draft = { ...draft, endpoint_target_id: v, last_debug_success: undefined };
                      const target = endpointTargets.find((item) => item.id === v);
                      endpointTestInput = target?.default_test_input || DEFAULT_TEST_INPUT;
                      endpointTestStatus = 'idle';
                      endpointTestResult = null;
                    }"
                  />
                </template>
                <Card v-else size="small">
                  <Space direction="vertical" :size="12">
                    <Text>新建接口时请配置请求模板、鉴权和响应字段映射；创建成功后会自动选中并进入试跑。</Text>
                    <Button type="primary" @click="endpointModalOpen = true">打开新建被测接口弹窗</Button>
                  </Space>
                </Card>
                <Alert
                  v-if="endpointTargets.length === 0"
                  type="warning"
                  show-icon
                  message="还没有被测接口"
                  description="可在当前节点新建被测接口，表单与被测接口管理页面保持一致。"
                />
                <template v-if="selectedEndpoint">
                  <Card size="small">
                    <Descriptions size="small" :column="2">
                      <Descriptions.Item label="接口名称">{{ selectedEndpoint.name }}</Descriptions.Item>
                      <Descriptions.Item label="返回方式">{{ selectedEndpoint.transport_mode }}</Descriptions.Item>
                      <Descriptions.Item label="接口地址" :span="2">{{ selectedEndpoint.endpoint_url }}</Descriptions.Item>
                      <Descriptions.Item label="回答字段">{{ selectedEndpoint.response_mapping?.response_path || '-' }}</Descriptions.Item>
                      <Descriptions.Item label="上下文字段">{{ selectedEndpoint.response_mapping?.retrieved_contexts_path || '-' }}</Descriptions.Item>
                    </Descriptions>
                  </Card>
                  <TextArea
                    :value="endpointTestInput"
                    :auto-size="{ minRows: 3, maxRows: 5 }"
                    placeholder="输入一条试跑问题"
                    @change="(e: any) => (endpointTestInput = e.target.value)"
                  />
                  <Button :loading="testingEndpoint" @click="handleTestEndpoint">
                    <template #icon><ApiOutlined /></template>
                    试跑接口
                  </Button>
                  <Alert
                    v-if="endpointTestStatus !== 'idle'"
                    :type="endpointTestStatus === 'success' ? (endpointResponseParsed ? 'success' : 'warning') : 'error'"
                    show-icon
                    :message="endpointTestStatus === 'success'
                      ? endpointResponseParsed
                        ? '接口试跑成功，已解析出 response'
                        : '接口试跑成功，但未解析出 response'
                      : '接口试跑失败'"
                    :description="endpointTestStatus === 'success'
                      ? '下面展示本次试跑的请求体、原始响应摘要和字段映射结果。'
                      : endpointTestResult?.message || '请检查接口地址、鉴权、请求模板或网络可达性。'"
                  />
                  <Card v-if="endpointTestResult" size="small" title="试跑结果">
                    <Space direction="vertical" style="width: 100%" :size="12">
                      <div>
                        <Text strong>请求体</Text>
                        <pre style="max-height: 180px; overflow: auto; white-space: pre-wrap">{{ JSON.stringify(endpointTestResult.request_body || {}, null, 2) }}</pre>
                      </div>
                      <div>
                        <Text strong>解析字段</Text>
                        <pre style="max-height: 180px; overflow: auto; white-space: pre-wrap">{{ JSON.stringify(endpointTestResult.extracted_fields || {}, null, 2) }}</pre>
                      </div>
                      <div v-if="endpointTestResult.raw_response">
                        <Text strong>原始响应摘要</Text>
                        <pre style="max-height: 180px; overflow: auto; white-space: pre-wrap">{{ typeof endpointTestResult.raw_response === 'string'
                          ? endpointTestResult.raw_response.slice(0, 2000)
                          : JSON.stringify(endpointTestResult.raw_response, null, 2).slice(0, 2000) }}</pre>
                      </div>
                      <Alert
                        v-if="endpointTestResult.mapping_errors && Object.keys(endpointTestResult.mapping_errors).length > 0"
                        type="warning"
                        show-icon
                        message="字段映射存在问题"
                        :description="JSON.stringify(endpointTestResult.mapping_errors)"
                      />
                    </Space>
                  </Card>
                </template>
              </Space>
            </template>

            <template v-else-if="currentKey === 'scenario'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">选择评测标准</Title>
                <Radio.Group
                  :value="scenarioSource"
                  option-type="button"
                  button-style="solid"
                  :options="[
                    { label: '使用已有场景', value: 'existing' },
                    { label: '新建评测场景', value: 'create' },
                  ]"
                  @change="(e: any) => (scenarioSource = e.target.value)"
                />
                <template v-if="scenarioSource === 'existing'">
                  <Space direction="vertical" :size="12" style="width: 100%">
                    <Space wrap>
                      <Select
                        show-search
                        option-filter-prop="label"
                        style="width: 560px; max-width: 100%"
                        placeholder="选择评测场景"
                        :value="draft.scenario_id"
                        :options="scenarios.map((scenario) => ({
                          label: `${scenario.name} · ${scenario.scene_type} · ${scenario.metrics?.length || 0} 个指标`,
                          value: scenario.id,
                        }))"
                        @change="(v: any) => {
                          const nextScenario = scenarios.find((scenario) => scenario.id === v);
                          draft = {
                            ...draft,
                            scenario_id: v,
                            selected_metric_definition_id: nextScenario?.metrics?.[0]?.metric_definition_id,
                            metric_overrides: [],
                            last_debug_success: undefined,
                          };
                        }"
                      />
                      <Button @click="fetchAll">刷新资源</Button>
                    </Space>
                    <Alert
                      type="info"
                      show-icon
                      message="这里选择的是评测场景，不是单个指标"
                      :description="`新建指标后，需要在“新建评测场景”或“场景管理”中把该指标加入场景，执行评测时才会使用。当前已加载 ${metrics.length} 个指标定义、${scenarios.length} 个场景。`"
                    />
                  </Space>
                </template>
                <Card v-else size="small">
                  <Space direction="vertical" :size="12">
                    <Alert
                      type="info"
                      show-icon
                      message="这里是快速创建"
                      description="可以完成场景名称、样本类型和指标选择；复杂规则、场景级提示词覆盖可到场景管理继续编辑。"
                    />
                    <Button type="primary" @click="openScenarioCreateModal">打开新建评测场景弹窗</Button>
                  </Space>
                </Card>
                <Alert
                  v-if="scenarios.length === 0"
                  type="warning"
                  show-icon
                  message="还没有评测场景"
                  description="可在当前节点快速创建评测场景，复杂配置可到场景管理继续编辑。"
                />
                <template v-if="selectedScenario">
                  <Card size="small">
                    <Descriptions size="small" :column="2">
                      <Descriptions.Item label="场景">{{ selectedScenario.name }}</Descriptions.Item>
                      <Descriptions.Item label="样本类型">{{ selectedScenario.sample_type }}</Descriptions.Item>
                      <Descriptions.Item label="指标数">
                        <Tag :color="selectedScenarioMetricCount > 0 ? 'green' : 'orange'">{{ selectedScenarioMetricCount }}</Tag>
                      </Descriptions.Item>
                      <Descriptions.Item label="场景覆盖规则">{{ customPromptCount }}</Descriptions.Item>
                    </Descriptions>
                    <Divider style="margin: 12px 0" />
                    <Space wrap>
                      <Tag
                        v-for="metric in selectedScenario.metrics || []"
                        :key="metric.metric_definition_id"
                        :color="metric.prompt_override ? 'processing' : 'default'"
                      >
                        {{ metric.metric_definition?.display_name || metric.metric_definition?.name || metric.metric_definition_id }}
                        {{ metric.pass_threshold != null ? ` ≥${metric.pass_threshold}` : '' }}
                      </Tag>
                    </Space>
                  </Card>
                  <Alert
                    :type="compatibility.ok ? 'success' : 'warning'"
                    show-icon
                    :message="compatibility.ok ? '数据集与场景字段匹配' : '数据集与场景不匹配'"
                    :description="compatibility.message"
                  />
                  <Alert
                    v-if="selectedScenarioMetricCount === 0"
                    type="warning"
                    show-icon
                    message="当前场景没有指标"
                    description="评测标准必须至少包含 1 个指标，否则无法执行评分。"
                  />
                </template>
              </Space>
            </template>

            <template v-else-if="currentKey === 'llm'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">配置 Judge LLM</Title>
                <Radio.Group
                  :value="llmSource"
                  option-type="button"
                  button-style="solid"
                  :options="[
                    { label: '使用已有配置', value: 'existing' },
                    { label: '新建 LLM 配置', value: 'create' },
                  ]"
                  @change="(e: any) => (llmSource = e.target.value)"
                />
                <template v-if="llmSource === 'existing'">
                  <Select
                    show-search
                    option-filter-prop="label"
                    style="width: 560px; max-width: 100%"
                    placeholder="选择评测裁判使用的 LLM 配置"
                    :value="draft.llm_config_id"
                    :options="llmConfigs.map((config) => ({
                      label: `${config.name} · ${config.model_name}`,
                      value: config.id,
                    }))"
                    @change="(v: any) => {
                      draft = { ...draft, llm_config_id: v, last_debug_success: undefined };
                      llmTestStatus = 'idle';
                      llmTestMessage = '';
                    }"
                  />
                </template>
                <Card v-else size="small">
                  <Space direction="vertical" :size="12">
                    <Text>新建 Judge LLM 后会自动选中；建议继续测试连接，确认 API Key、模型名和地址可用。</Text>
                    <Button type="primary" @click="llmModalOpen = true">打开新建 LLM 配置弹窗</Button>
                  </Space>
                </Card>
                <Alert
                  v-if="llmConfigs.length === 0"
                  type="warning"
                  show-icon
                  message="还没有 LLM 配置"
                  description="可在当前节点新建 LLM 配置，表单与 LLM 配置管理页面保持一致。"
                />
                <template v-if="selectedLLM">
                  <Card size="small">
                    <Descriptions size="small" :column="2">
                      <Descriptions.Item label="配置名">{{ selectedLLM.name }}</Descriptions.Item>
                      <Descriptions.Item label="模型">{{ selectedLLM.model_name }}</Descriptions.Item>
                      <Descriptions.Item label="服务商">{{ selectedLLM.provider || '-' }}</Descriptions.Item>
                      <Descriptions.Item label="默认配置">{{ selectedLLM.is_default ? '是' : '否' }}</Descriptions.Item>
                    </Descriptions>
                  </Card>
                  <Space wrap>
                    <Button :loading="testingLLM" @click="handleTestLLM">测试 LLM 连接</Button>
                    <Tag v-if="llmTestStatus === 'success'" color="green">连接成功</Tag>
                    <Tag v-if="llmTestStatus === 'failed'" color="red">连接失败</Tag>
                    <Text v-if="llmTestMessage" :type="llmTestStatus === 'failed' ? 'danger' : 'secondary'">{{ llmTestMessage }}</Text>
                  </Space>
                </template>
              </Space>
            </template>

            <template v-else-if="currentKey === 'prompt'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">配置 Prompt 模板</Title>
                <Alert
                  type="info"
                  show-icon
                  message="这里编辑的是本次实验实例"
                  description="不会修改指标定义或场景模板；评测流程验证和正式批量评测都会使用这里传入的覆盖规则，并冻结到任务快照。"
                />
                <Alert v-if="!selectedScenarioMetric" type="warning" show-icon message="当前场景没有可编辑指标" />
                <template v-if="selectedScenarioMetric">
                  <Row :gutter="16" align="top">
                    <Col :xs="24" :lg="6">
                      <Card size="small" title="指标">
                        <Space direction="vertical" style="width: 100%">
                          <Button
                            v-for="scenarioMetric in selectedScenarioMetrics"
                            :key="scenarioMetric.metric_definition_id"
                            :type="scenarioMetric.metric_definition_id === selectedScenarioMetric.metric_definition_id ? 'primary' : 'default'"
                            block
                            @click="draft = { ...draft, selected_metric_definition_id: scenarioMetric.metric_definition_id }"
                          >
                            {{ scenarioMetric.metric_definition?.display_name || scenarioMetric.metric_definition?.name || scenarioMetric.metric_definition_id }}
                          </Button>
                        </Space>
                      </Card>
                    </Col>
                    <Col :xs="24" :lg="11">
                      <Space direction="vertical" :size="12" style="width: 100%">
                        <Card size="small" :title="selectedScenarioMetric.metric_definition?.display_name || 'Prompt 模板'">
                          <Space direction="vertical" :size="12" style="width: 100%">
                            <Text type="secondary">
                              默认来自场景覆盖规则；没有覆盖时来自指标定义。当前本次实验已改写 {{ promptOverrideCount }} 个指标模板。
                            </Text>
                            <TextArea
                              :value="effectivePromptTemplate"
                              :auto-size="{ minRows: 10, maxRows: 18 }"
                              placeholder="在这里编辑本次实验使用的业务评判规则"
                              @change="(e: any) => updateMetricOverride(selectedScenarioMetric.metric_definition_id, {
                                prompt_override: e.target.value,
                              })"
                            />
                            <Space wrap>
                              <Text>通过阈值</Text>
                              <InputNumber
                                :min="0"
                                :max="1"
                                :step="0.05"
                                :value="effectivePassThreshold ?? undefined"
                                placeholder="不设置"
                                @change="(v: any) => updateMetricOverride(selectedScenarioMetric.metric_definition_id, {
                                  pass_threshold: v === null ? null : Number(v),
                                })"
                              />
                              <Text>权重</Text>
                              <InputNumber
                                :min="0"
                                :step="0.1"
                                :value="effectiveWeight ?? 1"
                                @change="(v: any) => updateMetricOverride(selectedScenarioMetric.metric_definition_id, {
                                  weight: v === null ? null : Number(v),
                                })"
                              />
                              <Button @click="updateMetricOverride(selectedScenarioMetric.metric_definition_id, {
                                prompt_override: getMetricPromptTemplate(selectedScenarioMetric),
                                pass_threshold: selectedScenarioMetric.pass_threshold,
                                weight: selectedScenarioMetric.weight,
                              })">
                                恢复场景默认
                              </Button>
                            </Space>
                          </Space>
                        </Card>
                        <Card size="small" title="模板渲染预览">
                          <Alert
                            v-if="missingVariables.length > 0"
                            type="warning"
                            show-icon
                            message="当前样本缺少部分变量"
                            :description="missingVariables.map((item) => `{${item}}`).join('、')"
                            style="margin-bottom: 12px"
                          />
                          <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ promptPreview }}</pre>
                        </Card>
                      </Space>
                    </Col>
                    <Col :xs="24" :lg="7">
                      <Space direction="vertical" :size="12" style="width: 100%">
                        <Card size="small" title="测试数据字段">
                          <Space wrap>
                            <Button
                              v-for="item in datasetVariables"
                              :key="item.key"
                              size="small"
                              @click="copyVariable(`{${item.key}}`)"
                            >
                              <template #icon><CopyOutlined /></template>
                              {{ item.label }}
                            </Button>
                          </Space>
                          <Text v-if="datasetVariables.length === 0" type="secondary">暂无可用变量</Text>
                        </Card>
                        <Card size="small" title="接口输出字段">
                          <Space wrap>
                            <Button
                              v-for="item in endpointVariables"
                              :key="item.key"
                              size="small"
                              @click="copyVariable(`{${item.key}}`)"
                            >
                              <template #icon><CopyOutlined /></template>
                              {{ item.label }}
                            </Button>
                          </Space>
                          <Text v-if="endpointVariables.length === 0" type="secondary">暂无可用变量</Text>
                        </Card>
                        <Card size="small" title="指标字段">
                          <Space wrap>
                            <Button
                              v-for="item in metricVariables"
                              :key="item"
                              size="small"
                              @click="copyVariable(`{${item}}`)"
                            >
                              <template #icon><CopyOutlined /></template>
                              {{ item.replace('metric.', '') }}
                            </Button>
                          </Space>
                        </Card>
                        <Card size="small" title="兼容旧变量">
                          <Space wrap>
                            <Button
                              v-for="item in ['user_input', 'response', 'reference', 'rubrics', 'retrieved_contexts']"
                              :key="item"
                              size="small"
                              @click="copyVariable(`{${item}}`)"
                            >
                              <template #icon><CopyOutlined /></template>
                              {{ item }}
                            </Button>
                          </Space>
                        </Card>
                      </Space>
                    </Col>
                  </Row>
                </template>
              </Space>
            </template>

            <template v-else-if="currentKey === 'run'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">执行评测</Title>
                <Alert
                  :type="executionBlocks.length === 0 ? 'success' : 'warning'"
                  show-icon
                  :message="executionBlocks.length === 0 ? '阻塞项已通过' : '还有阻塞项需要处理'"
                  :description="executionBlocks.length === 0
                    ? '点击开始评测后会创建一条评测任务，并在后台执行。'
                    : executionBlocks.join('；')"
                />
                <Alert
                  v-if="executionWarnings.length > 0"
                  type="info"
                  show-icon
                  message="建议检查项"
                  :description="executionWarnings.join('；')"
                />
                <Card size="small" title="实验配置确认">
                  <Descriptions size="small" :column="2">
                    <Descriptions.Item label="模式">{{ draft.evaluation_mode === 'endpoint' ? '接口实时评测' : '已有结果评测' }}</Descriptions.Item>
                    <Descriptions.Item label="数据集">
                      {{ selectedDataset ? `${selectedDataset.name}（${selectedDataset.row_count} 条）` : '-' }}
                    </Descriptions.Item>
                    <Descriptions.Item label="被测接口">{{ draft.evaluation_mode === 'endpoint' ? selectedEndpoint?.name || '-' : '不需要' }}</Descriptions.Item>
                    <Descriptions.Item label="评测标准">
                      {{ selectedScenario ? `${selectedScenario.name}（${selectedScenarioMetricCount} 个指标）` : '-' }}
                    </Descriptions.Item>
                    <Descriptions.Item label="Judge LLM">{{ selectedLLM?.name || '-' }}</Descriptions.Item>
                    <Descriptions.Item label="结果保存">只存任务结果</Descriptions.Item>
                  </Descriptions>
                </Card>
                <Space>
                  <Button :loading="debugging" :disabled="executionBlocks.length > 0" @click="handleDebugEvaluation">
                    <template #icon><CodeOutlined /></template>
                    评测流程验证
                  </Button>
                  <Button
                    type="primary"
                    :loading="creating"
                    :disabled="executionBlocks.length > 0"
                    @click="createEvaluation"
                  >
                    <template #icon><PlayCircleOutlined /></template>
                    开始评测
                  </Button>
                  <Button @click="router.push('/evaluations')">
                    <template #icon><CodeOutlined /></template>
                    查看历史任务
                  </Button>
                </Space>
                <Card v-if="currentTask" size="small" title="当前任务进度">
                  <Space direction="vertical" style="width: 100%">
                    <Space>
                      <Text strong>{{ currentTask.name }}</Text>
                      <Tag :color="statusColorMap[currentTask.status] || 'default'">
                        {{ statusLabelMap[currentTask.status] || currentTask.status }}
                      </Tag>
                      <Text type="secondary">
                        {{ currentTask.completed_rows || 0 }}/{{ currentTask.total_rows || 0 }}
                      </Text>
                    </Space>
                    <Progress
                      :percent="taskPercent"
                      :status="currentTask.status === 'failed' ? 'exception' : currentTask.status === 'completed' ? 'success' : 'active'"
                    />
                    <Text v-if="currentTask.error_message" type="danger">{{ currentTask.error_message }}</Text>
                    <Button v-if="consoleTaskId !== currentTask.id" @click="openConsole(currentTask.id)">
                      <template #icon><CodeOutlined /></template>
                      查看实时日志
                    </Button>
                  </Space>
                </Card>
                <div v-if="consoleTaskId !== null">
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
                      <Text style="color: #ccc; font-size: 13px">评测日志 - 任务 #{{ consoleTaskId }}</Text>
                      <Tag
                        :color="
                          consoleStatus === 'running' ? 'orange' :
                          consoleStatus === 'completed' ? 'green' :
                          consoleStatus === 'failed' ? 'red' : 'blue'
                        "
                        style="font-size: 11px"
                      >
                        {{ statusLabelMap[consoleStatus] || consoleStatus || '加载中' }}
                      </Tag>
                    </Space>
                    <Button type="text" size="small" @click="closeConsole">
                      <CloseOutlined style="color: #999" />
                    </Button>
                  </div>
                  <div
                    ref="consoleBoxRef"
                    @scroll="onConsoleScroll"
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
                  >
                    <template v-if="consoleLogs">
                      <div
                        v-for="(line, index) in consoleLogs.split('\n')"
                        :key="`${index}-${line}`"
                        :style="{ color: consoleLineColor(line), minHeight: '20px' }"
                      >
                        {{ line }}
                      </div>
                    </template>
                    <div v-else style="color: #808080">等待日志输出...</div>
                  </div>
                </div>
              </Space>
            </template>

            <template v-else-if="currentKey === 'report'">
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">查看报告</Title>
                <Alert
                  v-if="isTaskDone"
                  type="success"
                  show-icon
                  message="评测已完成，可以查看报告"
                  description="报告中会区分样本通过率、指标通过率，并支持逐条明细和基线对比。"
                />
                <Alert
                  v-else
                  type="info"
                  show-icon
                  message="评测完成后会在这里进入报告"
                  :description="currentTask ? `当前任务状态：${statusLabelMap[currentTask.status] || currentTask.status}` : '请先执行评测任务。'"
                />
                <Space>
                  <Button
                    type="primary"
                    :disabled="!isTaskDone || !draft.task_id"
                    @click="router.push(`/reports/${draft.task_id}`)"
                  >
                    <template #icon><BarChartOutlined /></template>
                    查看本次报告
                  </Button>
                  <Button @click="router.push('/reports')">进入报告列表</Button>
                </Space>
              </Space>
            </template>

            <template v-else>
              <Space direction="vertical" :size="16" style="width: 100%">
                <Title :level="4">人工复核 / 盲测</Title>
                <Alert
                  type="info"
                  show-icon
                  message="自动评测后建议对关键失败样本做人工复核"
                  description="如果需要比较两个模型或两个接口版本，可以进入人工盲测；如果只是确认失败原因，可以先在报告逐条明细中做人工复核。"
                />
                <Space>
                  <Button :disabled="!isTaskDone || !draft.task_id" @click="router.push(`/reports/${draft.task_id}`)">
                    <template #icon><FileSearchOutlined /></template>
                    去报告逐条复核
                  </Button>
                  <Button @click="router.push('/blind-tests')">
                    <template #icon><SwapOutlined /></template>
                    进入人工盲测
                  </Button>
                </Space>
              </Space>
            </template>
          </Card>
        </Col>
      </Row>
    </Space>
  </Spin>

  <Modal
    title="评测流程验证结果"
    :open="debugModalOpen"
    :width="980"
    @cancel="debugModalOpen = false"
  >
    <template #footer>
      <Button type="primary" @click="debugModalOpen = false">知道了</Button>
    </template>
    <Space v-if="debugResult" direction="vertical" :size="16" style="width: 100%">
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
            <Text type="secondary">耗时 {{ debugResult.execution_time_ms || 0 }} ms</Text>
            <Text type="secondary">样本行 #{{ debugResult.dataset_row?.row_index ?? '-' }}</Text>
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
        <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(debugResult.dataset_row?.data || debugResult.row_data, null, 2) }}</pre>
      </Card>
      <Card v-if="debugResult.endpoint_trace" size="small" title="2. 被测接口调用结果">
        <Space direction="vertical" :size="12" style="width: 100%">
          <Descriptions size="small" :column="3">
            <Descriptions.Item label="状态">{{ debugResult.endpoint_trace.status || '-' }}</Descriptions.Item>
            <Descriptions.Item label="HTTP 状态码">{{ debugResult.endpoint_trace.status_code || '-' }}</Descriptions.Item>
            <Descriptions.Item label="耗时">{{ debugResult.endpoint_trace.latency_ms || '-' }} ms</Descriptions.Item>
          </Descriptions>
          <Text strong>请求体</Text>
          <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(debugResult.endpoint_trace.request_body, null, 2) }}</pre>
          <Text strong>映射字段</Text>
          <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(debugResult.endpoint_trace.extracted_fields, null, 2) }}</pre>
          <Text strong>原始响应</Text>
          <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(debugResult.endpoint_trace.raw_response || debugResult.endpoint_trace.error, null, 2) }}</pre>
        </Space>
      </Card>
      <Card size="small" title="3. Judge Prompt 与返回结果">
        <Space direction="vertical" :size="16" style="width: 100%">
          <Card v-for="trace in debugResult.judge_traces || []" :key="trace.metric_name" size="small" :title="trace.metric_display_name || trace.metric_name">
            <Space direction="vertical" :size="12" style="width: 100%">
              <Alert v-if="trace.error" type="error" show-icon :message="trace.error" />
              <Alert
                v-if="trace.warnings?.length > 0"
                type="warning"
                show-icon
                message="Prompt/字段风险"
                :description="trace.warnings.join('；')"
              />
              <Text strong>完整 Judge Prompt</Text>
              <pre v-if="trace.prompt_messages" style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(trace.prompt_messages, null, 2) }}</pre>
              <Text v-else type="secondary">该指标不需要 Judge LLM Prompt</Text>
              <Text strong>Judge 原始返回</Text>
              <pre v-if="trace.judge_raw_response" style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(trace.judge_raw_response, null, 2) }}</pre>
              <Text v-else type="secondary">无模型原始返回</Text>
              <Text strong>解析结果</Text>
              <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(trace.parsed_result, null, 2) }}</pre>
            </Space>
          </Card>
        </Space>
      </Card>
      <Card size="small" title="4. 指标汇总">
        <pre style="max-height: 280px; overflow: auto; white-space: pre-wrap; word-break: break-word; background: #f5f5f5; border-radius: 6px; padding: 12px; margin: 0">{{ JSON.stringify(debugResult.metric_scores, null, 2) }}</pre>
      </Card>
    </Space>
  </Modal>

  <DatasetCreateModal
    :open="datasetModalOpen"
    :initial-sample-type="selectedScenario?.sample_type || 'single_turn'"
    @cancel="datasetModalOpen = false"
    @created="(dataset: Dataset) => {
      datasets = [dataset, ...datasets.filter((item) => item.id !== dataset.id)];
      draft = { ...draft, dataset_id: dataset.id };
      datasetSource = 'existing';
    }"
  />
  <EndpointTargetModal
    :open="endpointModalOpen"
    @cancel="endpointModalOpen = false"
    @saved="(target: EndpointTarget) => {
      endpointTargets = [target, ...endpointTargets.filter((item) => item.id !== target.id)];
      draft = { ...draft, endpoint_target_id: target.id };
      endpointTestInput = target.default_test_input || DEFAULT_TEST_INPUT;
      endpointSource = 'existing';
      endpointTestStatus = 'idle';
      endpointTestResult = null;
    }"
  />
  <ScenarioQuickCreateModal
    :open="scenarioModalOpen"
    :metrics="metrics"
    :initial-sample-type="selectedDataset?.sample_type || 'single_turn'"
    @cancel="scenarioModalOpen = false"
    @created="(scenario: EvalScenario) => {
      scenarios = [scenario, ...scenarios.filter((item) => item.id !== scenario.id)];
      draft = {
        ...draft,
        scenario_id: scenario.id,
        selected_metric_definition_id: scenario.metrics?.[0]?.metric_definition_id,
        metric_overrides: [],
        last_debug_success: undefined,
      };
      scenarioSource = 'existing';
    }"
  />
  <LLMConfigModal
    :open="llmModalOpen"
    @cancel="llmModalOpen = false"
    @saved="(config: LLMConfig) => {
      llmConfigs = [config, ...llmConfigs.filter((item) => item.id !== config.id)];
      draft = { ...draft, llm_config_id: config.id };
      llmSource = 'existing';
      llmTestStatus = 'idle';
      llmTestMessage = '';
    }"
  />
</template>

