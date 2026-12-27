<script setup lang="ts">
import { computed } from 'vue';
import { Button, Divider, Drawer, Tag, Typography } from 'ant-design-vue';
import { METRIC_HELP } from '../utils/metricHelpData';

const props = defineProps<{
  open: boolean;
  metricName: string | null;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
}>();

const info = computed(() =>
  props.metricName ? METRIC_HELP[props.metricName] : null
);
</script>

<template>
  <Drawer
    :title="info ? info.displayName : '指标说明'"
    :open="props.open"
    :width="600"
    @close="emit('close')"
  >
    <template v-if="info">
      <Tag color="blue" style="margin-bottom: 12px">{{ info.category }}</Tag>

      <Typography.Title :level="5">比较对象</Typography.Title>
      <Typography.Paragraph>
        <Typography.Text code style="font-size: 14px; line-height: 2">
          {{ info.compareSubject }}
        </Typography.Text>
      </Typography.Paragraph>

      <Divider />

      <Typography.Title :level="5">计算方法</Typography.Title>
      <Typography.Paragraph>
        <pre
          style="
            background: #f5f5f5;
            padding: 12px;
            border-radius: 6px;
            font-size: 13px;
            line-height: 1.8;
            white-space: pre-wrap;
          "
        >{{ info.compareMethod }}</pre>
      </Typography.Paragraph>

      <Divider />

      <Typography.Title :level="5">分数范围</Typography.Title>
      <Typography.Paragraph>
        <Typography.Text strong>{{ info.scoreRange }}</Typography.Text>
      </Typography.Paragraph>

      <Divider />

      <Typography.Title :level="5">所需数据字段</Typography.Title>
      <Typography.Paragraph>
        <Tag
          v-for="f in info.requiredFields"
          :key="f"
          color="geekblue"
          style="margin-bottom: 4px"
        >
          {{ f }}
        </Tag>
      </Typography.Paragraph>

      <Divider />

      <Typography.Title :level="5">通俗示例</Typography.Title>
      <Typography.Paragraph>
        <pre
          style="
            background: #fffbe6;
            padding: 12px;
            border-radius: 6px;
            border: 1px solid #ffe58f;
            font-size: 13px;
            line-height: 1.8;
            white-space: pre-wrap;
          "
        >{{ info.example }}</pre>
      </Typography.Paragraph>
    </template>
    <Typography.Paragraph v-else>
      该指标为自定义指标，暂无内置说明。请参考创建指标时填写的 definition 或 prompt 了解评判逻辑。
    </Typography.Paragraph>
  </Drawer>
</template>
