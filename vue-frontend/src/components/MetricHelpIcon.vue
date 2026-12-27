<script setup lang="ts">
import { Tooltip } from 'ant-design-vue';
import { QuestionCircleOutlined } from '@ant-design/icons-vue';
import { METRIC_HELP } from '../utils/metricHelpData';

const props = defineProps<{
  metricName: string;
}>();

const emit = defineEmits<{
  (e: 'click'): void;
}>();

const tip = METRIC_HELP[props.metricName]
  ? `点击查看评分标准和计算方式：${METRIC_HELP[props.metricName].compareSubject}`
  : '点击查看指标详情';
</script>

<template>
  <Tooltip :title="tip" placement="top">
    <QuestionCircleOutlined
      style="color: #1677ff; cursor: pointer; margin-left: 4px; font-size: 13px"
      @click.stop="emit('click')"
    />
  </Tooltip>
</template>
