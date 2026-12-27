<script setup lang="ts">
import { ref } from 'vue';
import { Modal, Space, Typography, Upload, message } from 'ant-design-vue';
import { InboxOutlined } from '@ant-design/icons-vue';
import * as api from '../services/api';

const props = defineProps<{
  open: boolean;
  datasetId: number;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'success'): void;
}>();

const { Text } = Typography;
const { Dragger } = Upload;

const file = ref<File | null>(null);
const uploading = ref(false);
const resultCount = ref<number | null>(null);

const handleUpload = async () => {
  if (!file.value) {
    message.error('请先选择文件');
    return;
  }
  uploading.value = true;
  try {
    const result = await api.importDataset(props.datasetId, file.value);
    const count = result.imported_count ?? result.count ?? 0;
    const skippedDuplicates = result.skipped_duplicates ?? 0;
    resultCount.value = count;
    message.success(`成功导入 ${count} 条数据${skippedDuplicates ? `，去重跳过 ${skippedDuplicates} 条` : ''}`);
    emit('success');
  } catch {
    message.error('导入失败，请检查文件格式');
  } finally {
    uploading.value = false;
  }
};

const handleClose = () => {
  file.value = null;
  resultCount.value = null;
  emit('close');
};
</script>

<template>
  <Modal
    title="导入数据"
    :open="props.open"
    :ok-text="'确认导入'"
    cancel-text="取消"
    :confirm-loading="uploading"
    :ok-button-props="{ disabled: !file }"
    @ok="handleUpload"
    @cancel="handleClose"
  >
    <Dragger
      accept=".csv,.json"
      :multiple="false"
      :show-upload-list="false"
      style="margin-bottom: 16px"
      :before-upload="(f: any) => {
        file = f;
        resultCount = null;
        return false;
      }"
    >
      <p style="font-size: 32px; color: #1677ff; margin: 8px 0">
        <InboxOutlined />
      </p>
      <p style="font-size: 16px; margin: 8px 0">点击或拖拽文件到此区域</p>
      <p style="color: rgba(0,0,0,0.45)">支持 .csv 和 .json 文件，导入时会自动去重</p>
    </Dragger>

    <Space v-if="file" direction="vertical" style="width: 100%">
      <Text>
        已选择文件: <Text strong>{{ file.name }}</Text> ({{ (file.size / 1024).toFixed(1) }} KB)
      </Text>
    </Space>

    <div v-if="resultCount !== null" style="margin-top: 12px">
      <Text type="success">已成功导入 {{ resultCount }} 条数据</Text>
    </div>
  </Modal>
</template>
