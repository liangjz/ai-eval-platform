<script setup lang="ts">
import { onMounted, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import {
  Alert, Button, Card, Input, Progress, Select, Space, Table, Tag, Tooltip, Typography, message,
} from 'ant-design-vue';
import { FileTextOutlined, QuestionCircleOutlined, ReloadOutlined } from '@ant-design/icons-vue';
import type { ReportListItem, ReportListResponse } from '../types';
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

const items = ref<ReportListItem[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = ref(10);
const status = ref<string | undefined>(undefined);
const evaluationMode = ref<string | undefined>(undefined);
const keyword = ref('');
const loading = ref(false);

const fetchReports = async (nextPage = page.value, nextPageSize = pageSize.value) => {
  loading.value = true;
  try {
    const data: ReportListResponse = await api.listReports({
      page: nextPage,
      page_size: nextPageSize,
      status: status.value,
      evaluation_mode: evaluationMode.value,
      keyword: keyword.value || undefined,
    });
    items.value = data.items || [];
    total.value = data.total || 0;
    page.value = data.page || nextPage;
    pageSize.value = data.page_size || nextPageSize;
  } catch {
    message.error('加载评测报告失败');
  } finally {
    loading.value = false;
  }
};

onMounted(() => fetchReports(1, pageSize.value));

watch([status, evaluationMode], () => {
  fetchReports(1, pageSize.value);
});

const formatDate = (value?: string | null) => (value ? new Date(value).toLocaleString('zh-CN') : '-');

const columns = [
  { title: '报告任务', key: 'task', width: 260 },
  { title: '数据集 / 场景', key: 'dataset', width: 260 },
  { title: '评测模式', key: 'mode', width: 150 },
  { title: '状态', dataIndex: 'status', key: 'status', width: 110 },
  { title: '样本通过率', key: 'pass_rate', width: 180 },
  { title: '进度', key: 'progress', width: 130 },
  { title: '完成时间', dataIndex: 'finished_at', key: 'finished_at', width: 180 },
  { title: '操作', key: 'actions', width: 150 },
];
</script>

<template>
  <div>
    <Space style="width: 100%; justify-content: space-between; margin-bottom: 16px">
      <div>
        <Typography.Title :level="4" style="margin-bottom: 4px">评测报告</Typography.Title>
        <Typography.Text type="secondary">集中查看评测任务的报告摘要、样本通过率、失败数和接口实时评测结果。</Typography.Text>
      </div>
      <Button @click="fetchReports(page, pageSize)">
        <template #icon><ReloadOutlined /></template>
        刷新
      </Button>
    </Space>

    <Card style="margin-bottom: 16px">
      <Space wrap>
        <Input.Search
          v-model:value="keyword"
          allow-clear
          placeholder="搜索任务名称"
          style="width: 260px"
          @search="fetchReports(1, pageSize)"
        />
        <Select
          v-model:value="status"
          allow-clear
          placeholder="状态"
          style="width: 160px"
          :options="[
            { label: '已完成', value: 'completed' },
            { label: '运行中', value: 'running' },
            { label: '等待中', value: 'pending' },
            { label: '失败', value: 'failed' },
            { label: '已取消', value: 'cancelled' },
          ]"
        />
        <Select
          v-model:value="evaluationMode"
          allow-clear
          placeholder="评测模式"
          style="width: 180px"
          :options="[
            { label: '已有结果评测', value: 'offline' },
            { label: '接口实时评测', value: 'endpoint' },
          ]"
        />
      </Space>
    </Card>

    <Alert
      type="info"
      show-icon
      style="margin-bottom: 16px"
      message="只有已完成任务可查看详情报告"
      description="运行中任务会先显示进度和当前统计，完成后可以进入报告详情做样本分析、人工复核和基线对比。"
    />

    <Card>
      <a-table
        row-key="eval_id"
        :loading="loading"
        :columns="columns"
        :data-source="items"
        :pagination="{
          current: page,
          pageSize,
          total,
          showSizeChanger: true,
          showTotal: (count: number) => `共 ${count} 份报告`,
          onChange: (nextPage: number, nextPageSize: number) => fetchReports(nextPage, nextPageSize),
        }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'task'">
            <Space direction="vertical" :size="0">
              <Typography.Text strong>{{ record.task_name }}</Typography.Text>
              <Typography.Text type="secondary" style="font-size: 12px">
                #{{ record.eval_id }} · {{ formatDate(record.created_at) }}
              </Typography.Text>
            </Space>
          </template>
          <template v-else-if="column.key === 'dataset'">
            <Space direction="vertical" :size="0">
              <Typography.Text>{{ record.dataset_name || '-' }}</Typography.Text>
              <Typography.Text type="secondary" style="font-size: 12px">{{ record.scenario_name || '-' }}</Typography.Text>
            </Space>
          </template>
          <template v-else-if="column.key === 'mode'">
            <Space direction="vertical" :size="0">
              <Tag :color="record.evaluation_mode === 'endpoint' ? 'purple' : 'default'">
                {{ record.evaluation_mode === 'endpoint' ? '接口实时评测' : '已有结果评测' }}
              </Tag>
              <Typography.Text v-if="record.endpoint_name" type="secondary" style="font-size: 12px">
                {{ record.endpoint_name }}
              </Typography.Text>
            </Space>
          </template>
          <template v-else-if="column.key === 'status'">
            <Tag :color="statusColorMap[record.status] || 'default'">{{ statusLabelMap[record.status] || record.status }}</Tag>
          </template>
          <template v-else-if="column.key === 'pass_rate'">
            <Space direction="vertical" :size="2" style="width: 100%">
              <Progress
                :percent="Math.round((record.pass_rate || 0) * 100)"
                size="small"
                :status="record.status === 'failed' ? 'exception' : record.status === 'completed' ? 'success' : 'active'"
              />
              <Typography.Text type="secondary" style="font-size: 12px">
                通过 {{ record.pass_count }} / 失败 {{ record.fail_count }} / 异常 {{ record.error_count }}
              </Typography.Text>
            </Space>
          </template>
          <template v-else-if="column.key === 'progress'">
            {{ record.completed_rows || 0 }}/{{ record.total_rows || record.total_count || 0 }}
          </template>
          <template v-else-if="column.key === 'finished_at'">
            {{ formatDate(record.finished_at) }}
          </template>
          <template v-else-if="column.key === 'actions'">
            <Button
              type="link"
              :disabled="record.status !== 'completed'"
              @click="router.push(`/reports/${record.eval_id}`)"
            >
              <template #icon><FileTextOutlined /></template>
              查看报告
            </Button>
          </template>
        </template>
      </a-table>
    </Card>
  </div>
</template>
