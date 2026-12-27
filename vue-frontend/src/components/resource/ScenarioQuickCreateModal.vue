<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { Alert, Form, Input, InputNumber, Modal, Select, Space, message } from 'ant-design-vue';
import type { EvalScenario, MetricDefinition } from '../../types';
import * as api from '../../services/api';

const props = defineProps<{
  open: boolean;
  metrics: MetricDefinition[];
  initialSampleType?: string;
}>();

const emit = defineEmits<{
  (e: 'cancel'): void;
  (e: 'created', scenario: EvalScenario): void;
}>();

const sceneTypeOptions = [
  { label: 'RAG', value: 'rag' },
  { label: 'Agent', value: 'agent' },
  { label: '多轮对话', value: 'multi_turn' },
  { label: '通用', value: 'general' },
];

const sampleTypeOptions = [
  { label: '单轮对话', value: 'single_turn' },
  { label: '多轮对话', value: 'multi_turn' },
];

const getMetricSearchText = (metric: MetricDefinition) =>
  [
    metric.display_name,
    metric.name,
    metric.category,
    metric.metric_type,
    metric.is_builtin ? '内置 builtin' : '自定义 custom',
    metric.config?.description,
  ]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();

const formRef = ref();
const submitting = ref(false);

const metricOptions = computed(() =>
  props.metrics.map((metric) => ({
    label: `${metric.display_name} · ${metric.name} · ${metric.category} · ${metric.metric_type}`,
    value: metric.id,
    searchText: getMetricSearchText(metric),
  }))
);

watch(
  () => props.open,
  (open) => {
    if (!open) return;
    formRef.value?.resetFields();
    formRef.value?.setFieldsValue({
      scene_type: 'general',
      sample_type: props.initialSampleType || 'single_turn',
      pass_threshold: 0.7,
      metric_ids: props.metrics.length > 0 ? [props.metrics[0].id] : [],
    });
  }
);

const submit = async () => {
  try {
    const values = await formRef.value?.validateFields();
    submitting.value = true;
    const created = await api.createScenario({
      name: values.name,
      description: values.description || '',
      scene_type: values.scene_type,
      sample_type: values.sample_type,
      metrics: (values.metric_ids || []).map((metricId: number) => ({
        metric_definition_id: metricId,
        weight: 1.0,
        pass_threshold: values.pass_threshold ?? null,
        prompt_override: null,
      })),
    });
    message.success('场景创建成功');
    emit('created', created);
    emit('cancel');
  } catch (error: any) {
    if (!error?.errorFields) message.error('创建场景失败');
  } finally {
    submitting.value = false;
  }
};
</script>

<template>
  <Modal
    title="新建评测场景"
    :open="open"
    :confirm-loading="submitting"
    ok-text="创建"
    cancel-text="取消"
    :width="760"
    destroy-on-close
    @ok="submit"
    @cancel="emit('cancel')"
  >
    <Form ref="formRef" layout="vertical">
      <Form.Item name="name" label="场景名称" :rules="[{ required: true, message: '请输入场景名称' }]">
        <Input placeholder="例如: 客服问答 RAG 评测" />
      </Form.Item>
      <Form.Item name="description" label="描述">
        <Input.TextArea :rows="2" placeholder="场景描述" />
      </Form.Item>
      <Space align="start" style="width: 100%" :size="16">
        <Form.Item name="scene_type" label="场景类型" :rules="[{ required: true }]" style="width: 180px">
          <Select :options="sceneTypeOptions" />
        </Form.Item>
        <Form.Item name="sample_type" label="样本类型" :rules="[{ required: true }]" style="width: 180px">
          <Select :options="sampleTypeOptions" />
        </Form.Item>
        <Form.Item name="pass_threshold" label="默认通过阈值" style="width: 160px">
          <InputNumber :min="0" :max="1" :step="0.05" style="width: 100%" />
        </Form.Item>
      </Space>
      <Form.Item name="metric_ids" label="评测指标" :rules="[{ required: true, message: '请至少选择一个指标' }]">
        <Select
          mode="multiple"
          show-search
          option-filter-prop="searchText"
          :filter-option="(input: string, option: any) =>
            String(option?.searchText || '').includes(input.trim().toLowerCase())
          "
          placeholder="选择指标"
          :options="metricOptions"
        />
      </Form.Item>
      <Alert
        type="info"
        show-icon
        message="快速创建场景"
        description="这里复用场景创建的核心字段；如需配置每个指标的场景覆盖规则、阈值和评分提示词，请到场景管理页完善。"
      />
    </Form>
  </Modal>
</template>
