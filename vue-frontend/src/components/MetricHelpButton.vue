<script setup lang="ts">
import { ref } from 'vue';
import { Button, Drawer, Table, Tag, Typography } from 'ant-design-vue';
import { QuestionCircleOutlined } from '@ant-design/icons-vue';
import { METRIC_HELP } from '../utils/metricHelpData';
import MetricHelpDrawer from './MetricHelpDrawer.vue';

const open = ref(false);
const selectedMetric = ref<string | null>(null);

const allMetrics = Object.values(METRIC_HELP);

const columns = [
  { title: '指标', dataIndex: 'displayName', key: 'displayName', width: 220 },
  { title: '类别', dataIndex: 'category', key: 'category', width: 80 },
  { title: '比较对象', dataIndex: 'compareSubject', key: 'compareSubject', ellipsis: true },
  { title: '分数', dataIndex: 'scoreRange', key: 'scoreRange', width: 120, ellipsis: true },
];

const closeAll = () => {
  open.value = false;
  selectedMetric.value = null;
};
</script>

<template>
  <Button type="link" style="font-size: 13px" @click="open = true">
    <template #icon><QuestionCircleOutlined /></template>
    指标说明
  </Button>
  <Drawer title="评测指标说明" :open="open" :width="750" @close="closeAll">
    <Typography.Paragraph type="secondary" style="margin-bottom: 16px">
      点击指标名称查看详细的计算方法和示例。LLM 类指标由平台原生 Judge 调用评测用 LLM 打分并返回理由；确定性指标由后端代码直接计算。
    </Typography.Paragraph>
    <a-table
      row-key="name"
      :columns="columns"
      :data-source="allMetrics"
      :pagination="false"
      size="small"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'displayName'">
          <Button type="link" style="padding: 0" @click="selectedMetric = record.name">
            {{ record.displayName }}
          </Button>
        </template>
        <template v-else-if="column.key === 'category'">
          <Tag color="blue">{{ record.category }}</Tag>
        </template>
      </template>
    </a-table>
    <MetricHelpDrawer
      :open="!!selectedMetric"
      :metric-name="selectedMetric"
      @close="selectedMetric = null"
    />
  </Drawer>
</template>
