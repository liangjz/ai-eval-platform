<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { Button, Popconfirm, Spin, Tag, Typography, message } from 'ant-design-vue';
import { DeleteOutlined, FileSearchOutlined, PlusOutlined } from '@ant-design/icons-vue';
import { useRouter } from 'vue-router';
import type { Dataset } from '../types';
import * as api from '../services/api';
import DatasetCreateModal from '../components/resource/DatasetCreateModal.vue';

const router = useRouter();
const datasets = ref<Dataset[]>([]);
const loading = ref(false);
const modalOpen = ref(false);

const sampleTypeColorMap: Record<string, string> = {
  single_turn: 'blue',
  multi_turn: 'purple',
};

const fetchDatasets = async () => {
  loading.value = true;
  try {
    const data = await api.listDatasets();
    datasets.value = Array.isArray(data) ? data : [];
  } catch {
    message.error('加载数据集列表失败');
  } finally {
    loading.value = false;
  }
};

onMounted(fetchDatasets);

const handleDelete = async (id: number) => {
  try {
    await api.deleteDataset(id);
    message.success('删除成功');
    fetchDatasets();
  } catch {
    message.error('删除失败');
  }
};

const formatTime = (v?: string) => (v ? new Date(v).toLocaleString('zh-CN') : '-');

const columns = [
  { title: '名称', dataIndex: 'name', key: 'name' },
  { title: '类型', dataIndex: 'sample_type', key: 'sample_type', width: 120 },
  { title: '行数', dataIndex: 'row_count', key: 'row_count', width: 80 },
  { title: '创建时间', dataIndex: 'created_at', key: 'created_at', width: 180 },
  { title: '操作', key: 'actions', width: 100 },
];
</script>

<template>
  <Spin :spinning="loading">
    <div style="display: flex; justify-content: space-between; margin-bottom: 16px">
      <Typography.Title :level="4" style="margin: 0">数据集管理</Typography.Title>
      <div>
        <Button style="margin-right: 8px" @click="router.push('/datasets/rag-builder')">
          <template #icon><FileSearchOutlined /></template>
          上传文档生成测试数据
        </Button>
        <Button type="primary" @click="modalOpen = true">
          <template #icon><PlusOutlined /></template>
          新建数据集
        </Button>
      </div>
    </div>

    <a-table
      row-key="id"
      :columns="columns"
      :data-source="datasets"
      :pagination="false"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'name'">
          <a @click="router.push(`/datasets/${record.id}`)">{{ record.name }}</a>
        </template>
        <template v-else-if="column.key === 'sample_type'">
          <Tag :color="sampleTypeColorMap[record.sample_type] || 'default'">
            {{ record.sample_type }}
          </Tag>
        </template>
        <template v-else-if="column.key === 'created_at'">
          {{ formatTime(record.created_at) }}
        </template>
        <template v-else-if="column.key === 'actions'">
          <Popconfirm title="确认删除此数据集？" @confirm="handleDelete(record.id)">
            <Button size="small" danger>
              <template #icon><DeleteOutlined /></template>
              删除
            </Button>
          </Popconfirm>
        </template>
      </template>
    </a-table>

    <DatasetCreateModal
      :open="modalOpen"
      @cancel="modalOpen = false"
      @created="modalOpen = false; fetchDatasets()"
    />
  </Spin>
</template>
