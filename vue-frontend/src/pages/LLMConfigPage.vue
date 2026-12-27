<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { Table, Button, Space, message, Popconfirm, Tag, Typography, Badge, Spin } from 'ant-design-vue';
import { PlusOutlined, DeleteOutlined, EditOutlined, ExperimentOutlined } from '@ant-design/icons-vue';
import type { LLMConfig } from '../types';
import * as api from '../services/api';
import LLMConfigModal from '../components/resource/LLMConfigModal.vue';

const configs = ref<LLMConfig[]>([]);
const loading = ref(false);
const modalOpen = ref(false);
const editingConfig = ref<LLMConfig | null>(null);
const testingId = ref<number | null>(null);

const fetchConfigs = async () => {
  loading.value = true;
  try {
    const data = await api.listLLMConfigs();
    configs.value = Array.isArray(data) ? data : [];
  } catch {
    message.error('加载 LLM 配置失败');
  } finally {
    loading.value = false;
  }
};

onMounted(fetchConfigs);

const openCreateModal = () => {
  editingConfig.value = null;
  modalOpen.value = true;
};

const openEditModal = (record: LLMConfig) => {
  editingConfig.value = record;
  modalOpen.value = true;
};

const handleDelete = async (id: number) => {
  try {
    await api.deleteLLMConfig(id);
    message.success('删除成功');
    fetchConfigs();
  } catch {
    message.error('删除失败');
  }
};

const handleTest = async (id: number) => {
  testingId.value = id;
  try {
    const result = await api.testLLMConfig(id);
    if (result.success) {
      message.success(`连接测试成功${result.latency_ms ? ` (${result.latency_ms}ms)` : ''}`);
    } else {
      message.error(`连接测试失败: ${result.message}`);
    }
  } catch {
    message.error('测试请求失败');
  } finally {
    testingId.value = null;
  }
};

const columns = [
  { title: '名称', dataIndex: 'name', key: 'name', width: 160 },
  { title: '提供商', dataIndex: 'provider', key: 'provider', width: 120 },
  { title: '模型', dataIndex: 'model_name', key: 'model_name', width: 160 },
  { title: 'API 地址', dataIndex: 'api_base_url', key: 'api_base_url', ellipsis: true },
  { title: '状态', dataIndex: 'is_default', key: 'is_default', width: 100 },
  { title: '操作', key: 'actions', width: 280 },
];
</script>

<template>
  <Spin :spinning="loading">
    <div style="display: flex; justify-content: space-between; margin-bottom: 16px">
      <Typography.Title :level="4" style="margin: 0">LLM 配置管理</Typography.Title>
      <Button type="primary" @click="openCreateModal">
        <template #icon><PlusOutlined /></template>
        新增 LLM
      </Button>
    </div>

    <a-table
      :columns="columns"
      :data-source="configs"
      :pagination="false"
      row-key="id"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'provider'">
          <Tag color="blue">{{ record.provider || '-' }}</Tag>
        </template>
        <template v-else-if="column.key === 'is_default'">
          <Badge :status="record.is_default ? 'success' : 'default'" :text="record.is_default ? '默认' : '备用'" />
        </template>
        <template v-else-if="column.key === 'actions'">
          <Space>
            <Button
              size="small"
              :loading="testingId === record.id"
              @click="handleTest(record.id)"
            >
              <template #icon><ExperimentOutlined /></template>
              测试连接
            </Button>
            <Button size="small" @click="openEditModal(record)">
              <template #icon><EditOutlined /></template>
              编辑
            </Button>
            <Popconfirm title="确认删除此配置？" @confirm="handleDelete(record.id)">
              <Button size="small" danger>
                <template #icon><DeleteOutlined /></template>
                删除
              </Button>
            </Popconfirm>
          </Space>
        </template>
      </template>
    </a-table>

    <LLMConfigModal
      :open="modalOpen"
      :config="editingConfig"
      @cancel="modalOpen = false; editingConfig = null"
      @saved="modalOpen = false; editingConfig = null; fetchConfigs()"
    />
  </Spin>
</template>
