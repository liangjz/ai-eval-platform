<script setup lang="ts">
import { h, onMounted, ref } from 'vue';
import { Alert, Button, Card, Descriptions, Modal, Popconfirm, Space, Spin, Table, Tag, Typography, message } from 'ant-design-vue';
import { DeleteOutlined, EditOutlined, ExperimentOutlined, PlusOutlined } from '@ant-design/icons-vue';
import type { EndpointTarget } from '../types';
import * as api from '../services/api';
import EndpointTargetModal from '../components/resource/EndpointTargetModal.vue';

const DEFAULT_TEST_INPUT = '请用三句话介绍一下 DeepSeek，并说明它适合做哪些 AI 应用测试。';

const targets = ref<EndpointTarget[]>([]);
const loading = ref(false);
const modalOpen = ref(false);
const editingTarget = ref<EndpointTarget | null>(null);
const testingId = ref<number | null>(null);

const fetchTargets = async () => {
  loading.value = true;
  try {
    const data = await api.listEndpointTargets();
    targets.value = Array.isArray(data) ? data : [];
  } catch {
    message.error('加载被测接口失败');
  } finally {
    loading.value = false;
  }
};

onMounted(fetchTargets);

const openCreateModal = () => {
  editingTarget.value = null;
  modalOpen.value = true;
};

const openEditModal = (target: EndpointTarget) => {
  editingTarget.value = target;
  modalOpen.value = true;
};

const handleDelete = async (target: EndpointTarget) => {
  try {
    await api.deleteEndpointTarget(target.id);
    message.success('被测接口已删除');
    fetchTargets();
  } catch {
    message.error('删除失败');
  }
};

const handleTest = async (target: EndpointTarget) => {
  testingId.value = target.id;
  try {
    const result = await api.testEndpointTarget(target.id, {
      row_data: { user_input: target.default_test_input || DEFAULT_TEST_INPUT },
    });
    if (result.success) {
      Modal.success({
        width: 860,
        title: '接口试跑成功',
        content: () =>
          h(Space, { direction: 'vertical', style: { width: '100%' }, size: 12 }, [
            h(Descriptions, { size: 'small', column: 2 }, {
              default: () => [
                h(Descriptions.Item, { label: 'HTTP 状态码' }, { default: () => result.status_code || '-' }),
                h(Descriptions.Item, { label: '耗时' }, { default: () => `${result.latency_ms || '-'} ms` }),
              ],
            }),
            h(Typography.Text, { strong: true }, { default: () => '请求体' }),
            h('pre', { class: 'result-json-block' }, result.request_body),
            h(Typography.Text, { strong: true }, { default: () => '解析字段' }),
            h('pre', { class: 'result-json-block' }, JSON.stringify(result.extracted_fields || {}, null, 2)),
          ]),
      });
    } else {
      message.error(`接口试跑失败: ${result.message}`);
    }
  } catch {
    message.error('接口试跑请求失败');
  } finally {
    testingId.value = null;
  }
};

const columns = [
  { title: '被测接口', key: 'name', width: 260 },
  { title: '接口地址', dataIndex: 'endpoint_url', key: 'endpoint_url', width: 360, ellipsis: true },
  { title: '字段映射', key: 'mapping', width: 280 },
  { title: '操作', key: 'actions', width: 220 },
];
</script>

<template>
  <Spin :spinning="loading">
    <Space style="width: 100%; justify-content: space-between; margin-bottom: 16px">
      <div>
        <Typography.Title :level="4" style="margin-bottom: 4px">被测接口管理</Typography.Title>
        <Typography.Text type="secondary">保存业务接口、模型接口和字段映射，评测执行时直接选择复用，并冻结为任务快照。</Typography.Text>
      </div>
      <Button type="primary" @click="openCreateModal">
        <template #icon><PlusOutlined /></template>
        新建被测接口
      </Button>
    </Space>

    <Alert
      type="info"
      show-icon
      style="margin-bottom: 16px"
      message="推荐把 DeepSeek、业务 RAG、Agent 服务都维护成被测接口"
      description="接口配置包含请求模板和响应字段映射。新建评测任务时选择接口后会自动带出配置，历史任务仍保留当时快照。"
    />

    <Card>
      <a-table
        row-key="id"
        :columns="columns"
        :data-source="targets"
        :scroll="{ x: 1120 }"
        :pagination="{ pageSize: 10, showTotal: (total: number) => `共 ${total} 个接口` }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'name'">
            <Space direction="vertical" :size="0">
              <Typography.Text strong>{{ record.name }}</Typography.Text>
              <Space :size="6" wrap>
                <Tag :color="record.transport_mode === 'sse' ? 'purple' : 'blue'">
                  {{ record.transport_mode === 'sse' ? 'SSE' : 'JSON' }}
                </Tag>
                <Typography.Text type="secondary" style="font-size: 12px">{{ record.description || '未填写说明' }}</Typography.Text>
              </Space>
            </Space>
          </template>
          <template v-else-if="column.key === 'endpoint_url'">
            <Typography.Text copyable>{{ record.endpoint_url }}</Typography.Text>
          </template>
          <template v-else-if="column.key === 'mapping'">
            <Space direction="vertical" :size="2">
              <Typography.Text code>{{ record.response_mapping?.response_path || '未配置回答字段' }}</Typography.Text>
              <template v-if="record.response_mapping?.retrieved_contexts_path || record.response_mapping?.tool_calls_path">
                <Typography.Text type="secondary" style="font-size: 12px">
                  {{ record.response_mapping?.retrieved_contexts_path ? `ctx: ${record.response_mapping.retrieved_contexts_path}` : '' }}
                  {{ record.response_mapping?.tool_calls_path ? ` tool: ${record.response_mapping.tool_calls_path}` : '' }}
                </Typography.Text>
              </template>
            </Space>
          </template>
          <template v-else-if="column.key === 'actions'">
            <Space :size="6">
              <Button size="small" :loading="testingId === record.id" @click="handleTest(record)">
                <template #icon><ExperimentOutlined /></template>
                试跑
              </Button>
              <Button size="small" @click="openEditModal(record)">
                <template #icon><EditOutlined /></template>
                编辑
              </Button>
              <Popconfirm title="确认删除此被测接口？" @confirm="handleDelete(record)">
                <Button size="small" danger>
                  <template #icon><DeleteOutlined /></template>
                  删除
                </Button>
              </Popconfirm>
            </Space>
          </template>
        </template>
      </a-table>
    </Card>

    <EndpointTargetModal
      :open="modalOpen"
      :target="editingTarget"
      @cancel="modalOpen = false; editingTarget = null"
      @saved="modalOpen = false; editingTarget = null; fetchTargets()"
    />
  </Spin>
</template>
