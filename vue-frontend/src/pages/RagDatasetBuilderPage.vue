<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Form,
  Input,
  InputNumber,
  Modal,
  Radio,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  Upload,
  message,
} from 'ant-design-vue';
import {
  ArrowLeftOutlined,
  DatabaseOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
  UploadOutlined,
} from '@ant-design/icons-vue';
import { useRouter } from 'vue-router';
import type { FormInstance } from 'ant-design-vue';
import type {
  LLMConfig,
  PaginatedResponse,
  RagDatasetChunk,
  RagDatasetJob,
  RagDatasetSample,
} from '../types';
import * as api from '../services/api';

const router = useRouter();

const statusColorMap: Record<string, string> = {
  draft: 'default',
  running: 'processing',
  completed: 'success',
  partial: 'warning',
  failed: 'error',
};

const chunkQualityColorMap: Record<string, string> = {
  good: 'success',
  medium: 'processing',
  low: 'warning',
  filtered: 'default',
};

const getErrorMessage = (error: any, fallback: string) => {
  const detail = error?.response?.data?.detail;
  if (typeof detail === 'string' && detail.trim()) {
    return detail;
  }
  if (Array.isArray(detail) && detail.length > 0) {
    return detail.map((item) => item?.msg || JSON.stringify(item)).join('; ');
  }
  return fallback;
};

const jobs = ref<RagDatasetJob[]>([]);
const llmConfigs = ref<LLMConfig[]>([]);
const loading = ref(false);
const detailLoading = ref(false);
const submitting = ref(false);
const uploading = ref(false);
const selectedJobId = ref<number | null>(null);
const selectedJob = ref<RagDatasetJob | null>(null);
const chunkItems = ref<RagDatasetChunk[]>([]);
const samples = ref<RagDatasetSample[]>([]);
const samplesTotal = ref(0);
const samplePage = ref(1);
const samplePageSize = ref(20);
const sampleStatus = ref<string | undefined>(undefined);
const chunkPreview = ref<RagDatasetChunk | null>(null);
const sampleChunkPreview = ref<RagDatasetChunk[]>([]);
const sampleChunkPreviewTitle = ref('');
const pendingFiles = ref<File[]>([]);
const jobFormRef = ref<FormInstance | null>(null);
const formModel = reactive<Record<string, any>>({
  name: '',
  description: '',
  question_llm_config_id: undefined,
  question_count_mode: 'auto',
  requested_question_count: undefined,
});

let pollTimer: number | null = null;

const fetchJobs = async () => {
  loading.value = true;
  try {
    const [jobData, llmData] = await Promise.all([
      api.listRagDatasetJobs(),
      api.listLLMConfigs(),
    ]);
    const items: RagDatasetJob[] = Array.isArray(jobData) ? jobData : [];
    jobs.value = items;
    llmConfigs.value = Array.isArray(llmData) ? llmData : [];
    if (!selectedJobId.value && items.length > 0) {
      selectedJobId.value = items[0].id;
    }
  } catch {
    message.error('加载文档生成测试数据任务失败');
  } finally {
    loading.value = false;
  }
};

const fetchJobDetail = async () => {
  if (!selectedJobId.value) {
    selectedJob.value = null;
    chunkItems.value = [];
    samples.value = [];
    samplesTotal.value = 0;
    return;
  }
  detailLoading.value = true;
  try {
    const [job, chunkResp, sampleResp]: [
      RagDatasetJob,
      { items: RagDatasetChunk[] },
      PaginatedResponse<RagDatasetSample>,
    ] = await Promise.all([
      api.getRagDatasetJob(selectedJobId.value),
      api.listRagDatasetJobChunks(selectedJobId.value),
      api.listRagDatasetJobSamples(
        selectedJobId.value,
        samplePage.value,
        samplePageSize.value,
        sampleStatus.value
      ),
    ]);
    selectedJob.value = job;
    chunkItems.value = chunkResp.items || [];
    samples.value = sampleResp.items || [];
    samplesTotal.value = sampleResp.total || 0;
  } catch {
    message.error('加载任务详情失败');
  } finally {
    detailLoading.value = false;
  }
};

onMounted(() => {
  fetchJobs();
});

watch(selectedJobId, () => {
  fetchJobDetail();
});

watch([samplePage, samplePageSize, sampleStatus], () => {
  fetchJobDetail();
});

watch(
  selectedJob,
  (job) => {
    if (pollTimer) {
      window.clearInterval(pollTimer);
      pollTimer = null;
    }
    if (job && ['running'].includes(job.status)) {
      pollTimer = window.setInterval(() => {
        fetchJobs();
        fetchJobDetail();
      }, 3000);
    }
  },
  { immediate: true }
);

onBeforeUnmount(() => {
  if (pollTimer) {
    window.clearInterval(pollTimer);
    pollTimer = null;
  }
});

const handleCreateJob = async () => {
  try {
    await jobFormRef.value?.validate();
    submitting.value = true;
    const job = await api.createRagDatasetJob({
      name: formModel.name,
      description: formModel.description || '',
      question_llm_config_id: formModel.question_llm_config_id,
      question_count_mode: formModel.question_count_mode,
      requested_question_count:
        formModel.question_count_mode === 'custom' ? formModel.requested_question_count : null,
    });
    message.success('已创建文档生成测试数据任务');
    selectedJobId.value = job.id;
    pendingFiles.value = [];
    Object.assign(formModel, {
      name: '',
      description: '',
      question_llm_config_id: undefined,
      question_count_mode: 'auto',
      requested_question_count: undefined,
    });
    fetchJobs();
  } catch (error: any) {
    if (!error?.errorFields) {
      message.error(getErrorMessage(error, '创建任务失败'));
    }
  } finally {
    submitting.value = false;
  }
};

const handleUploadDocuments = async () => {
  if (!selectedJobId.value || pendingFiles.value.length === 0) {
    message.warning('请先选择任务并添加文档');
    return;
  }
  uploading.value = true;
  try {
    await api.uploadRagDatasetJobDocuments(selectedJobId.value, pendingFiles.value);
    message.success(`已上传 ${pendingFiles.value.length} 个文档`);
    pendingFiles.value = [];
    fetchJobs();
    fetchJobDetail();
  } catch (error: any) {
    message.error(getErrorMessage(error, '文档上传失败'));
  } finally {
    uploading.value = false;
  }
};

const handleStart = async () => {
  if (!selectedJobId.value) return;
  try {
    await api.startRagDatasetJob(selectedJobId.value);
    message.success('已启动生成任务');
    fetchJobDetail();
  } catch (error: any) {
    message.error(getErrorMessage(error, '启动生成任务失败'));
  }
};

const handleRetryFailed = async () => {
  if (!selectedJobId.value) return;
  try {
    await api.retryFailedRagDatasetJob(selectedJobId.value);
    message.success('已启动失败重试');
    fetchJobDetail();
  } catch (error: any) {
    message.error(getErrorMessage(error, '启动失败重试失败'));
  }
};

const docName = (documentId: number) =>
  selectedJob.value?.documents.find((item) => item.id === documentId)?.filename ||
  `文档 #${documentId}`;

const relatedChunks = (record: RagDatasetSample) =>
  chunkItems.value.filter((chunk) => record.source_chunk_ids?.includes(chunk.chunk_key));

const chunkColumns = [
  { title: '分片', dataIndex: 'chunk_key', key: 'chunk_key', width: 180 },
  { title: '文档', key: 'document_id', width: 160 },
  { title: '建议条数', dataIndex: 'suggested_question_count', key: 'suggested', width: 90 },
  { title: '分配条数', dataIndex: 'allocated_question_count', key: 'allocated', width: 90 },
  { title: '质量', key: 'quality', width: 120 },
  { title: '状态', dataIndex: 'generation_status', key: 'generation_status', width: 110 },
  { title: '内容预览', key: 'preview' },
];

const sampleColumns = [
  { title: '#', dataIndex: 'id', key: 'id', width: 70 },
  { title: '状态', dataIndex: 'status', key: 'status', width: 100 },
  { title: '问题', dataIndex: 'question', key: 'question', width: 280, ellipsis: true },
  { title: '标准答案', dataIndex: 'reference', key: 'reference', width: 280, ellipsis: true },
  { title: '引用 chunk', key: 'source_chunks', width: 130 },
  { title: '失败原因', dataIndex: 'error_message', key: 'error_message', width: 220, ellipsis: true },
];

const selectedJobRunning = computed(() => selectedJob.value?.status === 'running');
const canViewDataset = computed(() => !!selectedJob.value?.dataset_id);

const uploadFileList = computed(() =>
  pendingFiles.value.map((file) => ({
    uid: file.name,
    name: file.name,
    status: 'done' as const,
  }))
);

const chunkPreviewLabel = computed(() => {
  if (sampleChunkPreview.value.length > 0) {
    return sampleChunkPreviewTitle.value;
  }
  if (chunkPreview.value) {
    return `Chunk 预览 · ${chunkPreview.value.chunk_key}`;
  }
  return 'Chunk 预览';
});

const chunkPreviewModalOpen = computed(
  () => !!chunkPreview.value || sampleChunkPreview.value.length > 0
);

const closeChunkPreview = () => {
  chunkPreview.value = null;
  sampleChunkPreview.value = [];
  sampleChunkPreviewTitle.value = '';
};

const statusOptions = [
  { label: 'completed', value: 'completed' },
  { label: 'failed', value: 'failed' },
  { label: 'pending', value: 'pending' },
];

const llmOptions = computed(() =>
  llmConfigs.value.map((item) => ({ label: item.name, value: item.id }))
);

const jobColumns = [
  { title: '名称', dataIndex: 'name', key: 'name', ellipsis: true },
  { title: '状态', dataIndex: 'status', key: 'status', width: 100 },
];
</script>

<template>
  <Spin :spinning="loading">
    <Space style="margin-bottom: 16px">
      <Button @click="router.push('/datasets')">
        <template #icon><ArrowLeftOutlined /></template>
        返回数据集
      </Button>
      <Typography.Title :level="4" style="margin: 0">文档生成测试数据</Typography.Title>
    </Space>

    <Alert
      type="info"
      show-icon
      style="margin-bottom: 16px"
      message="上传知识库文档，自动解析分片并生成测试数据（问题 + 参考答案），同步为普通评测数据集。"
    />

    <div
      style="
        display: grid;
        grid-template-columns: 360px minmax(0, 1fr);
        gap: 16px;
        align-items: start;
      "
    >
      <Space direction="vertical" :size="16" style="width: 100%">
        <Card title="新建生成任务">
          <Form ref="jobFormRef" :model="formModel" layout="vertical">
            <Form.Item
              name="name"
              label="任务名称"
              :rules="[{ required: true, message: '请输入任务名称' }]"
            >
              <Input v-model:value="formModel.name" placeholder="例如：员工手册文档测试数据生成" />
            </Form.Item>
            <Form.Item name="description" label="描述">
              <Input.TextArea v-model:value="formModel.description" :rows="2" placeholder="可选说明" />
            </Form.Item>
            <Form.Item
              name="question_llm_config_id"
              label="生成模型"
              :rules="[{ required: true, message: '请选择生成模型' }]"
            >
              <Select
                v-model:value="formModel.question_llm_config_id"
                placeholder="选择用于生成数据和标准答案的模型"
                :options="llmOptions"
              />
            </Form.Item>
            <Form.Item name="question_count_mode" label="数量策略" :rules="[{ required: true }]">
              <Radio.Group v-model:value="formModel.question_count_mode">
                <Radio.Button value="auto">自动建议</Radio.Button>
                <Radio.Button value="custom">自定义总数</Radio.Button>
              </Radio.Group>
            </Form.Item>
            <Form.Item
              v-if="formModel.question_count_mode === 'custom'"
              name="requested_question_count"
              label="总条数"
              :rules="[{ required: true, message: '请输入总条数' }]"
            >
              <InputNumber v-model:value="formModel.requested_question_count" :min="1" :max="200" style="width: 100%" />
            </Form.Item>
          </Form>
          <Button type="primary" block :loading="submitting" @click="handleCreateJob">
            创建任务
          </Button>
        </Card>

        <Card title="任务列表">
          <a-table
            row-key="id"
            size="small"
            :pagination="false"
            :data-source="jobs"
            :columns="jobColumns"
            :row-class-name="(record: RagDatasetJob) => (record.id === selectedJobId ? 'ant-table-row-selected' : '')"
            :custom-row="(record: RagDatasetJob) => ({ onClick: () => (selectedJobId = record.id) })"
          >
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'status'">
                <Tag :color="statusColorMap[record.status] || 'default'">{{ record.status }}</Tag>
              </template>
            </template>
          </a-table>
        </Card>
      </Space>

      <Spin :spinning="detailLoading">
        <template v-if="selectedJob">
          <Space direction="vertical" :size="16" style="width: 100%">
            <Card :title="selectedJob.name">
              <template #extra>
                <Space>
                  <Button
                    type="primary"
                    :disabled="selectedJobRunning || selectedJob.documents.length === 0"
                    @click="handleStart"
                  >
                    <template #icon><PlayCircleOutlined /></template>
                    开始生成
                  </Button>
                  <Button :disabled="selectedJobRunning" @click="handleRetryFailed">
                    <template #icon><ReloadOutlined /></template>
                    重试失败项
                  </Button>
                  <Button v-if="canViewDataset" @click="router.push(`/datasets/${selectedJob.dataset_id}`)">
                    <template #icon><DatabaseOutlined /></template>
                    查看数据集
                  </Button>
                </Space>
              </template>
              <Descriptions :column="4" size="small">
                <Descriptions.Item label="状态">
                  <Tag :color="statusColorMap[selectedJob.status] || 'default'">
                    {{ selectedJob.status }}
                  </Tag>
                </Descriptions.Item>
                <Descriptions.Item label="文档数">{{ selectedJob.total_documents }}</Descriptions.Item>
                <Descriptions.Item label="分片数">{{ selectedJob.total_chunks }}</Descriptions.Item>
                <Descriptions.Item label="建议条数">
                  {{ selectedJob.suggested_question_count ?? '-' }}
                </Descriptions.Item>
                <Descriptions.Item label="总样本">{{ selectedJob.total_samples }}</Descriptions.Item>
                <Descriptions.Item label="成功">{{ selectedJob.completed_samples }}</Descriptions.Item>
                <Descriptions.Item label="失败">{{ selectedJob.failed_samples }}</Descriptions.Item>
              </Descriptions>
              <Alert
                v-if="selectedJob.error_message"
                type="error"
                show-icon
                style="margin-top: 16px"
                :message="selectedJob.error_message"
              />
            </Card>

            <Card
              title="上传知识库文档"
            >
              <template #extra>
                <Typography.Text type="secondary">
                  支持 txt / md / csv / json，docx / pdf 在本地安装依赖后可用
                </Typography.Text>
              </template>
              <Upload
                multiple
                :before-upload="(file: File) => { pendingFiles.push(file); return false; }"
                :file-list="uploadFileList as any"
                :on-remove="(file: any) => { pendingFiles = pendingFiles.filter((item) => item.name !== file.name); }"
              >
                <Button>
                  <template #icon><UploadOutlined /></template>
                  选择文档
                </Button>
              </Upload>
              <Space style="margin-top: 12px">
                <Button
                  type="primary"
                  :loading="uploading"
                  :disabled="pendingFiles.length === 0"
                  @click="handleUploadDocuments"
                >
                  上传到当前任务
                </Button>
                <Typography.Text type="secondary">
                  当前已选 {{ pendingFiles.length }} 个文件
                </Typography.Text>
              </Space>
            </Card>

            <Card title="文档分片预览">
              <template #extra>
                <Typography.Text type="secondary">点击"查看 chunk"可预览内容</Typography.Text>
              </template>
              <a-table
                row-key="id"
                size="small"
                :data-source="chunkItems"
                :columns="chunkColumns"
                :pagination="{ pageSize: 8 }"
              >
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'document_id'">
                    {{ docName(record.document_id) }}
                  </template>
                  <template v-else-if="column.key === 'quality'">
                    <Tag :color="chunkQualityColorMap[record.quality_label] || 'default'">
                      {{ record.quality_label }} · {{ record.quality_score }}
                    </Tag>
                  </template>
                  <template v-else-if="column.key === 'generation_status'">
                    <Tag :color="statusColorMap[record.generation_status] || 'default'">
                      {{ record.generation_status }}
                    </Tag>
                  </template>
                  <template v-else-if="column.key === 'preview'">
                    <Button type="link" size="small" @click="chunkPreview = record">
                      查看 chunk
                    </Button>
                  </template>
                </template>
              </a-table>
            </Card>

            <Card title="生成样本">
              <template #extra>
                <Select
                  allow-clear
                  placeholder="状态筛选"
                  style="width: 160px"
                  :value="sampleStatus"
                  :options="statusOptions"
                  @change="(v: any) => { sampleStatus = v || undefined; samplePage = 1; }"
                />
              </template>
              <a-table
                row-key="id"
                size="small"
                :data-source="samples"
                :columns="sampleColumns"
                :scroll="{ x: 'max-content' }"
                :pagination="{
                  current: samplePage,
                  pageSize: samplePageSize,
                  total: samplesTotal,
                  showSizeChanger: true,
                  onChange: (page: number, pageSize: number) => {
                    samplePage = page;
                    samplePageSize = pageSize;
                  },
                }"
              >
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'status'">
                    <Tag :color="statusColorMap[record.status] || 'default'">{{ record.status }}</Tag>
                  </template>
                  <template v-else-if="column.key === 'source_chunks'">
                    <Button
                      type="link"
                      size="small"
                      :disabled="relatedChunks(record).length === 0"
                      @click="
                        sampleChunkPreview = relatedChunks(record);
                        sampleChunkPreviewTitle = `样本 #${record.id} 引用 chunk`;
                      "
                    >
                      查看 ({{ relatedChunks(record).length }})
                    </Button>
                  </template>
                  <template v-else-if="column.key === 'error_message'">
                    <template v-if="record.error_message">{{ record.error_message }}</template>
                    <Typography.Text v-else type="secondary">-</Typography.Text>
                  </template>
                </template>
              </a-table>
            </Card>

            <Card title="任务日志">
              <pre
                style="
                  margin: 0;
                  max-height: 240px;
                  overflow: auto;
                  white-space: pre-wrap;
                  word-break: break-word;
                  font-size: 12px;
                  background: #fafafa;
                  padding: 12px;
                  border-radius: 6px;
                "
              >{{ selectedJob.logs || '暂无日志' }}</pre>
            </Card>
          </Space>
        </template>
        <Card v-else>
          <Typography.Text type="secondary">左侧创建或选择一个任务开始。</Typography.Text>
        </Card>
      </Spin>
    </div>

    <Modal
      :title="chunkPreviewLabel"
      :open="chunkPreviewModalOpen"
      :width="820"
      @cancel="closeChunkPreview"
    >
      <template #footer>
        <Button @click="closeChunkPreview">关闭</Button>
      </template>
      <template v-if="sampleChunkPreview.length > 0">
        <Space direction="vertical" :size="12" style="width: 100%">
          <Card
            v-for="item in sampleChunkPreview"
            :key="item.id"
            size="small"
            :title="item.chunk_key"
          >
            <template #extra>
              <Typography.Text type="secondary">{{ item.char_count }} chars</Typography.Text>
            </template>
            <Descriptions size="small" :column="3" style="margin-bottom: 12px">
              <Descriptions.Item label="建议条数">{{ item.suggested_question_count }}</Descriptions.Item>
              <Descriptions.Item label="分配条数">{{ item.allocated_question_count }}</Descriptions.Item>
              <Descriptions.Item label="状态">{{ item.generation_status }}</Descriptions.Item>
            </Descriptions>
            <pre
              style="
                margin: 0;
                max-height: 220px;
                overflow: auto;
                white-space: pre-wrap;
                word-break: break-word;
                font-size: 13px;
                line-height: 1.6;
                background: #fafafa;
                padding: 12px;
                border-radius: 6px;
              "
            >{{ item.content }}</pre>
          </Card>
        </Space>
      </template>
      <template v-else-if="chunkPreview">
        <Descriptions size="small" :column="3" style="margin-bottom: 16px">
          <Descriptions.Item label="建议条数">{{ chunkPreview.suggested_question_count }}</Descriptions.Item>
          <Descriptions.Item label="分配条数">{{ chunkPreview.allocated_question_count }}</Descriptions.Item>
          <Descriptions.Item label="状态">{{ chunkPreview.generation_status }}</Descriptions.Item>
          <Descriptions.Item label="质量">
            <Tag :color="chunkQualityColorMap[chunkPreview.quality_label] || 'default'">
              {{ chunkPreview.quality_label }} · {{ chunkPreview.quality_score }}
            </Tag>
          </Descriptions.Item>
        </Descriptions>
        <div v-if="chunkPreview.quality_reasons?.length > 0" style="margin-bottom: 16px">
          <Typography.Text strong>质量判断：</Typography.Text>
          <Space :size="[4, 4]" wrap>
            <Tag v-for="item in chunkPreview.quality_reasons" :key="item">{{ item }}</Tag>
          </Space>
        </div>
        <Alert
          v-if="chunkPreview.generation_error"
          type="error"
          show-icon
          style="margin-bottom: 16px"
          :message="chunkPreview.generation_error"
        />
        <pre
          style="
            margin: 0;
            max-height: 480px;
            overflow: auto;
            white-space: pre-wrap;
            word-break: break-word;
            font-size: 13px;
            line-height: 1.6;
            background: #fafafa;
            padding: 12px;
            border-radius: 6px;
          "
        >{{ chunkPreview.content }}</pre>
      </template>
      <template v-else>
        <div style="text-align: right">
          <Button @click="closeChunkPreview">关闭</Button>
        </div>
      </template>
    </Modal>
  </Spin>
</template>
