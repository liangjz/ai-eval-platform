<script setup lang="ts">
import { Checkbox, InputNumber, Tag, Space, Typography } from 'ant-design-vue';
import type { MetricDefinition } from '../types';

const props = defineProps<{
  availableMetrics: MetricDefinition[];
  selectedMetrics: Array<{
    metric_definition_id: number;
    weight: number;
    pass_threshold: number | null;
  }>;
}>();

const emit = defineEmits<{
  (e: 'change', metrics: Array<{ metric_definition_id: number; weight: number; pass_threshold: number | null }>): void;
}>();

const { Text } = Typography;

const isSelected = (metricId: number) =>
  props.selectedMetrics.some((m) => m.metric_definition_id === metricId);

const handleToggle = (metricId: number, checked: boolean) => {
  if (checked) {
    emit('change', [
      ...props.selectedMetrics,
      { metric_definition_id: metricId, weight: 1.0, pass_threshold: null },
    ]);
  } else {
    emit('change', props.selectedMetrics.filter((m) => m.metric_definition_id !== metricId));
  }
};

const handleWeightChange = (metricId: number, weight: number) => {
  emit('change', props.selectedMetrics.map((m) =>
    m.metric_definition_id === metricId ? { ...m, weight } : m
  ));
};

const handleThresholdChange = (metricId: number, pass_threshold: number | null) => {
  emit('change', props.selectedMetrics.map((m) =>
    m.metric_definition_id === metricId ? { ...m, pass_threshold } : m
  ));
};
</script>

<template>
  <div v-if="props.availableMetrics.length === 0" style="padding: 16px 0">
    <Text type="secondary">当前场景类型没有可用的评测指标</Text>
  </div>
  <div v-else style="margin-top: 12px">
    <div
      v-for="metric in props.availableMetrics"
      :key="metric.id"
      style="padding: 8px 0; border-bottom: 1px solid #f0f0f0"
    >
      <div style="display: flex; align-items: center; flex-wrap: wrap; gap: 8px">
        <Checkbox
          :checked="isSelected(metric.id)"
          @change="(e: any) => handleToggle(metric.id, e.target.checked)"
        >
          <Space>
            <Text strong>{{ metric.display_name }}</Text>
            <Tag color="blue">{{ metric.category }}</Tag>
          </Space>
        </Checkbox>

        <template v-if="isSelected(metric.id)">
          <Space style="margin-left: auto">
            <Text type="secondary">权重:</Text>
            <InputNumber
              :min="0"
              :max="10"
              :step="0.1"
              size="small"
              style="width: 72px"
              :value="props.selectedMetrics.find((m) => m.metric_definition_id === metric.id)?.weight"
              @change="(v: any) => handleWeightChange(metric.id, v ?? 1)"
            />
            <Text type="secondary">通过阈值:</Text>
            <InputNumber
              :min="0"
              :max="1"
              :step="0.05"
              size="small"
              style="width: 72px"
              placeholder="可选"
              :value="props.selectedMetrics.find((m) => m.metric_definition_id === metric.id)?.pass_threshold ?? undefined"
              @change="(v: any) => handleThresholdChange(metric.id, v)"
            />
          </Space>
        </template>
      </div>
    </div>
  </div>
</template>
