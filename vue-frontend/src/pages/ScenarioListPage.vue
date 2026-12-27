<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import {
  Alert,
  Badge,
  Button,
  Card,
  Col,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Row,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from 'ant-design-vue';
import {
  DeleteOutlined,
  EditOutlined,
  MessageOutlined,
  NodeIndexOutlined,
  PlusOutlined,
  RobotOutlined,
} from '@ant-design/icons-vue';
import type { FormInstance } from 'ant-design-vue';
import type { EvalScenario, MetricDefinition, ScenarioMetric } from '../types';
import * as api from '../services/api';
import MetricHelpButton from '../components/MetricHelpButton.vue';
import MetricHelpDrawer from '../components/MetricHelpDrawer.vue';
import MetricHelpIcon from '../components/MetricHelpIcon.vue';
import {
  getMetricInfo,
  getMetricLayer,
  getMetricLayerIndex,
  groupMetricNames,
  isMetricAvailableForScene,
} from '../utils/metricLayers';

interface SelectedMetric {
  metric_definition_id: number;
  weight: number;
  pass_threshold: number | null;
  prompt_override?: string | null;
}

interface ScenarioMetricEntry {
  key: string;
  metricName: string;
  label: string;
  scenarioMetric: any;
}

const presetCards = [
  {
    key: 'rag',
    title: 'RAG 评测',
    scene_type: 'rag',
    description: '评测检索增强生成的准确性、忠实度和上下文相关性',
    icon: NodeIndexOutlined,
    color: '#1677ff',
  },
  {
    key: 'agent',
    title: 'Agent 评测',
    scene_type: 'agent',
    description: '评测 Agent 工具调用能力、任务完成度和推理正确性',
    icon: RobotOutlined,
    color: '#52c41a',
  },
  {
    key: 'multi_turn',
    title: '多轮对话评测',
    scene_type: 'multi_turn',
    description: '评测多轮对话中的连贯性、上下文理解和回复质量',
    icon: MessageOutlined,
    color: '#722ed1',
  },
];

const sceneTypeOptions = [
  { label: 'RAG', value: 'rag' },
  { label: 'Agent', value: 'agent' },
  { label: '多轮对话', value: 'multi_turn' },
  { label: '通用', value: 'general' },
];

const sampleTypeByScene: Record<string, string[]> = {
  rag: ['single_turn'],
  agent: ['single_turn', 'multi_turn'],
  multi_turn: ['multi_turn'],
  general: ['single_turn', 'multi_turn'],
};

const scenarios = ref<EvalScenario[]>([]);
const presetScenarios = ref<EvalScenario[]>([]);
const metrics = ref<MetricDefinition[]>([]);
const loading = ref(false);
const modalOpen = ref(false);
const editingScenario = ref<EvalScenario | null>(null);
const submitting = ref(false);
const formRef = ref<FormInstance | null>(null);
const formModel = reactive<Record<string, any>>({
  name: '',
  description: '',
  scene_type: 'rag',
  sample_type: 'single_turn',
});
const helpMetric = ref<string | null>(null);
const selectedSceneType = ref<string>('rag');
const selectedMetrics = ref<SelectedMetric[]>([]);

const fetchData = async () => {
  loading.value = true;
  try {
    const [scenarioData, metricData] = await Promise.all([
      api.listScenarios(),
      api.listMetrics(),
    ]);
    const allScenarios: EvalScenario[] = Array.isArray(scenarioData) ? scenarioData : [];
    presetScenarios.value = allScenarios.filter((s) => s.is_preset);
    scenarios.value = allScenarios.filter((s) => !s.is_preset);
    metrics.value = Array.isArray(metricData) ? metricData : [];
  } catch {
    message.error('加载数据失败');
  } finally {
    loading.value = false;
  }
};

onMounted(fetchData);

const resetModalState = () => {
  modalOpen.value = false;
  editingScenario.value = null;
  Object.assign(formModel, {
    name: '',
    description: '',
    scene_type: 'rag',
    sample_type: 'single_turn',
  });
  selectedSceneType.value = 'rag';
  selectedMetrics.value = [];
};

const openCreateModal = () => {
  editingScenario.value = null;
  Object.assign(formModel, { name: '', description: '', scene_type: 'rag', sample_type: 'single_turn' });
  selectedSceneType.value = 'rag';
  selectedMetrics.value = [];
  modalOpen.value = true;
};

const openEditModal = (scenario: EvalScenario) => {
  editingScenario.value = scenario;
  selectedSceneType.value = scenario.scene_type;
  Object.assign(formModel, {
    name: scenario.name,
    description: scenario.description || '',
    scene_type: scenario.scene_type,
    sample_type: scenario.sample_type,
  });
  selectedMetrics.value = (scenario.metrics || []).map((scenarioMetric) => ({
    metric_definition_id: scenarioMetric.metric_definition_id,
    weight: scenarioMetric.weight ?? 1.0,
    pass_threshold: scenarioMetric.pass_threshold ?? null,
    prompt_override: scenarioMetric.prompt_override || null,
  }));
  modalOpen.value = true;
};

const handleSave = async () => {
  try {
    await formRef.value?.validate();
    if (selectedMetrics.value.length === 0) {
      message.error('请至少选择一个评测指标');
      return;
    }
    submitting.value = true;
    const payload = {
      name: formModel.name,
      description: formModel.description || '',
      scene_type: formModel.scene_type,
      sample_type: formModel.sample_type,
      metrics: selectedMetrics.value,
    };
    if (editingScenario.value) {
      await api.updateScenario(editingScenario.value.id, payload);
      message.success('场景已更新，新建任务会使用最新配置');
    } else {
      await api.createScenario(payload);
      message.success('场景创建成功');
    }
    resetModalState();
    fetchData();
  } catch (error: any) {
    if (!error?.errorFields) {
      message.error(editingScenario.value ? '更新失败' : '创建失败');
    }
  } finally {
    submitting.value = false;
  }
};

const handleDelete = async (id: number) => {
  try {
    await api.deleteScenario(id);
    message.success('删除成功');
    fetchData();
  } catch {
    message.error('删除失败');
  }
};

const filteredMetrics = computed(() =>
  metrics.value
    .filter((m) => isMetricAvailableForScene(m, selectedSceneType.value))
    .sort((a, b) => {
      const layerDiff = getMetricLayerIndex(a.name) - getMetricLayerIndex(b.name);
      if (layerDiff !== 0) return layerDiff;
      return a.display_name.localeCompare(b.display_name, 'zh-CN');
    })
);

const getMetricDisplayName = (metricDefId: number) => {
  const def = metrics.value.find((m) => m.id === metricDefId);
  return def?.display_name || `指标#${metricDefId}`;
};

const getScenarioMetricName = (scenarioMetric: any) =>
  scenarioMetric.metric_definition?.name || `metric_${scenarioMetric.metric_definition_id}`;

const getScenarioMetricLabel = (scenarioMetric: any) => {
  const metricName = getScenarioMetricName(scenarioMetric);
  const info = getMetricInfo(metricName);
  if (info.displayName !== metricName) {
    return info.shortName;
  }
  return (
    scenarioMetric.metric_definition?.display_name ||
    getMetricDisplayName(scenarioMetric.metric_definition_id)
  );
};

const getScenarioMetricEntries = (metricList: any[] = []): ScenarioMetricEntry[] =>
  metricList.map((scenarioMetric: any, index: number) => {
    const metricName = getScenarioMetricName(scenarioMetric);
    return {
      key: `${scenarioMetric?.id || scenarioMetric?.metric_definition_id || metricName}-${index}`,
      metricName,
      label: getScenarioMetricLabel(scenarioMetric),
      scenarioMetric,
    };
  });

const getScenarioMetricCount = (metricList: any[] = []) =>
  getScenarioMetricEntries(metricList).length;

const getScenarioMetricGroups = (metricList: any[] = []) => {
  const entries = getScenarioMetricEntries(metricList);
  const layerOrder = Array.from(new Set(entries.map((entry) => getMetricLayer(entry.metricName).key)))
    .sort((a, b) => {
      const aMetric =
        entries.find((entry) => getMetricLayer(entry.metricName).key === a)?.metricName || '';
      const bMetric =
        entries.find((entry) => getMetricLayer(entry.metricName).key === b)?.metricName || '';
      return getMetricLayerIndex(aMetric) - getMetricLayerIndex(bMetric);
    });

  return layerOrder.map((layerKey) => {
    const layerEntries = entries.filter(
      (entry) => getMetricLayer(entry.metricName).key === layerKey
    );
    return {
      ...getMetricLayer(layerEntries[0].metricName),
      entries: layerEntries,
    };
  });
};

const columns = [
  { title: '名称', dataIndex: 'name', key: 'name', width: 180 },
  { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true },
  { title: '场景类型', dataIndex: 'scene_type', key: 'scene_type', width: 100 },
  { title: '样本类型', dataIndex: 'sample_type', key: 'sample_type', width: 100 },
  { title: '评测指标', dataIndex: 'metrics', key: 'metrics_display' },
  { title: '创建时间', dataIndex: 'created_at', key: 'created_at', width: 160 },
  { title: '操作', key: 'actions', width: 150 },
];

const sampleTypeLabel = (t: string) => (t === 'single_turn' ? '单轮' : '多轮');
const formatTime = (v?: string) => (v ? new Date(v).toLocaleString('zh-CN') : '-');

const metricOptionLabel = (m: MetricDefinition) => {
  const desc = m.config?.description || '';
  const layer = getMetricLayer(m.name);
  return {
    label: m.display_name,
    value: m.id,
    desc,
    layer,
    searchText: [
      m.display_name,
      m.name,
      m.category,
      m.metric_type,
      desc,
      m.is_builtin ? '内置 builtin' : '自定义 custom',
    ]
      .filter(Boolean)
      .join(' ')
      .toLowerCase(),
  };
};

const metricSelectOptions = computed(() => filteredMetrics.value.map(metricOptionLabel));

const handleMetricSelectChange = (ids: number[]) => {
  selectedMetrics.value = ids.map((mid) => {
    const existing = selectedMetrics.value.find((s) => s.metric_definition_id === mid);
    return (
      existing ?? {
        metric_definition_id: mid,
        weight: 1.0,
        pass_threshold: null,
        prompt_override: null,
      }
    );
  });
};

const metricSelectValue = computed(() =>
  selectedMetrics.value.map((m) => m.metric_definition_id)
);

const selectedMetricGroups = computed(() => {
  const names = selectedMetrics.value
    .map((sm) => metrics.value.find((m) => m.id === sm.metric_definition_id)?.name || '')
    .filter(Boolean);
  return groupMetricNames(names);
});

const selectedMetricDefs = (group: any) =>
  group.metrics.map((metricName: string) => {
    const def = metrics.value.find((m) => m.name === metricName);
    const sm = selectedMetrics.value.find((m) => m.metric_definition_id === def?.id);
    return { def, sm };
  });

const updateSelectedWeight = (mid: number, v: number | null) => {
  selectedMetrics.value = selectedMetrics.value.map((m) =>
    m.metric_definition_id === mid ? { ...m, weight: v ?? 1 } : m
  );
};

const updateSelectedThreshold = (mid: number, v: number | null) => {
  selectedMetrics.value = selectedMetrics.value.map((m) =>
    m.metric_definition_id === mid ? { ...m, pass_threshold: v } : m
  );
};

const updateSelectedPrompt = (mid: number, v: string) => {
  selectedMetrics.value = selectedMetrics.value.map((m) =>
    m.metric_definition_id === mid ? { ...m, prompt_override: v || null } : m
  );
};

const sampleTypeOptions = computed(() =>
  (sampleTypeByScene[selectedSceneType.value] || ['single_turn']).map((t) => ({
    label: t === 'single_turn' ? '单轮对话' : '多轮对话',
    value: t,
  }))
);

const handleSceneTypeChange = (val: string) => {
  selectedSceneType.value = val;
  const types = sampleTypeByScene[val] || ['single_turn'];
  formModel.sample_type = types[0];
  selectedMetrics.value = [];
};
</script>

<template>
  <Spin :spinning="loading">
    <div style="display: flex; justify-content: space-between; align-items: center">
      <Typography.Title :level="4" style="margin: 0">场景管理</Typography.Title>
      <MetricHelpButton />
    </div>
    <MetricHelpDrawer
      :open="!!helpMetric"
      :metric-name="helpMetric"
      @close="helpMetric = null"
    />

    <Typography.Title :level="5" style="margin-top: 24px">预置模板</Typography.Title>
    <Row :gutter="16" style="margin-bottom: 32px">
      <Col v-for="preset in presetCards" :key="preset.key" :span="8">
        <Card hoverable style="text-align: center; height: 100%">
          <div style="margin-bottom: 12px">
            <component :is="preset.icon" :style="{ fontSize: '32px', color: preset.color }" />
          </div>
          <Typography.Title :level="5" style="margin: 0">{{ preset.title }}</Typography.Title>
          <Typography.Paragraph type="secondary" style="margin-top: 8px; margin-bottom: 12px">
            {{ preset.description }}
          </Typography.Paragraph>
          <template v-if="presetScenarios.find((s) => s.scene_type === preset.scene_type)">
            <Space direction="vertical" :size="8">
              <Badge
                :count="`${getScenarioMetricCount(presetScenarios.find((s) => s.scene_type === preset.scene_type)?.metrics || [])} 个指标`"
                :style="{ backgroundColor: '#1677ff' }"
              />
              <Tag v-if="(presetScenarios.find((s) => s.scene_type === preset.scene_type)?.metrics || []).length === 0">无指标</Tag>
              <div v-for="group in getScenarioMetricGroups(presetScenarios.find((s) => s.scene_type === preset.scene_type)?.metrics || [])" :key="group.key" style="text-align: left">
                <div
                  :style="{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: '8px',
                    marginBottom: '6px',
                    padding: '3px 8px',
                    borderLeft: `3px solid ${group.headerBorder}`,
                    background: group.headerBg,
                    color: group.headerText,
                    borderRadius: '4px',
                    fontSize: '12px',
                    fontWeight: 500,
                  }"
                >
                  <span>{{ group.name }}</span>
                  <span>{{ group.entries.length }} 项</span>
                </div>
                <Space :size="[4, 4]" wrap style="width: 100%">
                  <Tag
                    v-for="entry in group.entries"
                    :key="entry.key"
                    :color="group.color"
                    style="margin-right: 0"
                  >
                    {{ entry.label }}
                    <MetricHelpIcon
                      :metric-name="entry.metricName"
                      @click="helpMetric = entry.metricName"
                    />
                  </Tag>
                </Space>
              </div>
            </Space>
          </template>
        </Card>
      </Col>
    </Row>

    <div style="display: flex; justify-content: space-between; margin-bottom: 16px">
      <Typography.Title :level="5" style="margin: 0">自定义场景</Typography.Title>
      <Button type="primary" @click="openCreateModal">
        <template #icon><PlusOutlined /></template>
        新建场景
      </Button>
    </div>

    <a-table row-key="id" :columns="columns" :data-source="scenarios" :pagination="false">
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'scene_type'">
          <Tag color="blue">{{ record.scene_type }}</Tag>
        </template>
        <template v-else-if="column.key === 'sample_type'">
          <Tag color="purple">{{ sampleTypeLabel(record.sample_type) }}</Tag>
        </template>
        <template v-else-if="column.key === 'metrics_display'">
          <Space direction="vertical" :size="6" style="width: 100%">
            <Badge
              :count="`${getScenarioMetricCount(record.metrics || [])} 个指标`"
              :style="{ backgroundColor: '#1677ff' }"
            />
            <Tag v-if="!record.metrics || record.metrics.length === 0">无指标</Tag>
            <div v-for="group in getScenarioMetricGroups(record.metrics || [])" :key="group.key" style="text-align: left">
              <div
                :style="{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: '8px',
                  marginBottom: '6px',
                  padding: '5px 10px',
                  borderLeft: `3px solid ${group.headerBorder}`,
                  background: group.headerBg,
                  color: group.headerText,
                  borderRadius: '4px',
                  fontSize: '13px',
                  fontWeight: 500,
                }"
              >
                <span>{{ group.name }}</span>
                <span>{{ group.entries.length }} 项</span>
              </div>
              <Space :size="[4, 4]" wrap style="width: 100%">
                <Tag
                  v-for="entry in group.entries"
                  :key="entry.key"
                  :color="group.color"
                  style="margin-right: 0"
                >
                  {{ entry.label }}
                  <span v-if="entry.scenarioMetric?.pass_threshold != null" style="color: #999; margin-left: 4px">
                    ≥{{ entry.scenarioMetric.pass_threshold }}
                  </span>
                  <span v-if="entry.scenarioMetric?.prompt_override" style="color: #1677ff; margin-left: 4px">
                    场景覆盖
                  </span>
                  <MetricHelpIcon
                    :metric-name="entry.metricName"
                    @click="helpMetric = entry.metricName"
                  />
                </Tag>
              </Space>
            </div>
          </Space>
        </template>
        <template v-else-if="column.key === 'created_at'">
          {{ formatTime(record.created_at) }}
        </template>
        <template v-else-if="column.key === 'actions'">
          <Space :size="8">
            <Button size="small" @click="openEditModal(record)">
              <template #icon><EditOutlined /></template>
              编辑
            </Button>
            <Popconfirm title="确认删除此场景？" @confirm="handleDelete(record.id)">
              <Button size="small" danger>
                <template #icon><DeleteOutlined /></template>
                删除
              </Button>
            </Popconfirm>
          </Space>
        </template>
      </template>
    </a-table>

    <Modal
      :title="editingScenario ? '编辑评测场景' : '新建评测场景'"
      :open="modalOpen"
      :confirm-loading="submitting"
      :width="720"
      :ok-text="editingScenario ? '保存' : '创建'"
      cancel-text="取消"
      @ok="handleSave"
      @cancel="resetModalState"
    >
      <Typography.Paragraph
        v-if="editingScenario"
        type="secondary"
        style="margin-top: 0; margin-bottom: 12px"
      >
        修改只影响之后新建的评测任务；已有任务会继续使用创建任务时保存的场景快照。
      </Typography.Paragraph>
      <Form ref="formRef" :model="formModel" layout="vertical" style="margin-top: 16px">
        <Form.Item
          name="name"
          label="场景名称"
          :rules="[{ required: true, message: '请输入场景名称' }]"
        >
          <Input v-model:value="formModel.name" placeholder="例如: 客服问答 RAG 评测" />
        </Form.Item>
        <Form.Item name="description" label="描述">
          <Input.TextArea v-model:value="formModel.description" :rows="2" placeholder="场景描述" />
        </Form.Item>
        <Form.Item name="scene_type" label="场景类型" :rules="[{ required: true }]">
          <Select
            v-model:value="formModel.scene_type"
            :options="sceneTypeOptions"
            @change="(val: any) => handleSceneTypeChange(String(val))"
          />
        </Form.Item>
        <Form.Item name="sample_type" label="样本类型" :rules="[{ required: true }]">
          <Select v-model:value="formModel.sample_type" :options="sampleTypeOptions" />
        </Form.Item>
      </Form>

      <div style="margin-top: 8px">
        <Typography.Text strong>评测指标</Typography.Text>
        <Select
          mode="multiple"
          show-search
          placeholder="选择评测指标"
          style="width: 100%; margin-top: 8px; margin-bottom: 12px"
          option-label-prop="label"
          option-filter-prop="searchText"
          :filter-option="(input: string, option: any) => String(option?.searchText || '').includes(input.trim().toLowerCase())"
          :options="metricSelectOptions"
          :value="metricSelectValue"
          @change="(ids: any) => handleMetricSelectChange((ids || []) as number[])"
        >
          <template #option="{ value: _, label, data }">
            <div>
              <div style="font-weight: 500">
                <Tag :color="data.layer.color" style="margin-right: 6px">{{ data.layer.name }}</Tag>
                {{ label }}
                <Typography.Text
                  v-if="data.info.defaultEnabled === false"
                  type="secondary"
                  style="margin-left: 6px; font-size: 12px"
                >
                  默认不启用
                </Typography.Text>
              </div>
              <div v-if="data.desc" style="font-size: 12px; color: #888; line-height: 1.4">
                {{ data.desc }}
              </div>
            </div>
          </template>
        </Select>

        <Card v-if="selectedMetrics.length > 0" size="small" title="指标配置">
          <Alert
            type="info"
            show-icon
            style="margin-bottom: 12px"
            message="这里填写场景覆盖规则"
            description="指标管理里维护默认评分规则；这里留空时使用指标默认规则，填写后只在当前场景覆盖该指标规则。适合写当前业务线、接口版本或测试目标的特殊扣分/通过标准。系统仍会统一要求评测模型返回 score 和 reason。"
          />
          <Space direction="vertical" style="width: 100%" :size="12">
            <div v-for="group in selectedMetricGroups" :key="group.key">
              <div style="margin-bottom: 8px">
                <Tag :color="group.color">{{ group.name }}</Tag>
                <Typography.Text type="secondary" style="font-size: 12px">
                  {{ group.description }}
                </Typography.Text>
              </div>
              <div
                v-for="{ def, sm } in selectedMetricDefs(group)"
                :key="sm?.metric_definition_id"
                style="
                  margin-bottom: 12px;
                  padding: 12px;
                  border: 1px solid #f0f0f0;
                  border-radius: 6px;
                  background: #fff;
                "
              >
                <div
                  style="
                    display: flex;
                    align-items: center;
                    margin-bottom: 8px;
                    gap: 12px;
                    flex-wrap: wrap;
                  "
                >
                  <span style="width: 220px; flex-shrink: 0">
                    {{ def.display_name }}
                    <MetricHelpIcon :metric-name="def.name" @click="helpMetric = def.name" />
                  </span>
                  <span>权重:</span>
                  <InputNumber
                    :min="0"
                    :max="10"
                    :step="0.1"
                    :value="sm.weight"
                    style="width: 80px"
                    @change="(v: any) => updateSelectedWeight(sm.metric_definition_id, v === null ? null : Number(v))"
                  />
                  <span>通过阈值:</span>
                  <InputNumber
                    :min="0"
                    :max="1"
                    :step="0.05"
                    :value="sm.pass_threshold ?? undefined"
                    placeholder="可选"
                    style="width: 80px"
                    @change="(v: any) => updateSelectedThreshold(sm.metric_definition_id, v === null ? null : Number(v))"
                  />
                  <Tag v-if="sm.prompt_override" color="processing">已覆盖默认规则</Tag>
                </div>
                <Input.TextArea
                  :rows="3"
                  allow-clear
                  placeholder="可选：填写该指标在当前场景下的覆盖规则。例如当前业务必须覆盖哪些规则、哪些情况必须扣分、低于多少分算失败。留空则使用指标管理中的默认评分规则。"
                  :value="sm.prompt_override || ''"
                  @change="(e: any) => updateSelectedPrompt(sm.metric_definition_id, e.target.value)"
                />
              </div>
            </div>
          </Space>
        </Card>
      </div>
    </Modal>
  </Spin>
</template>
