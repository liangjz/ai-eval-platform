<script setup lang="ts">
import { computed, defineComponent, h, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import {
  Alert, Button, Card, Col, Descriptions, Divider, Drawer, Input, Modal, Row, Select,
  Space, Spin, Statistic, Table, Tag, Textarea, Tooltip, Typography, message,
} from 'ant-design-vue';
import {
  ArrowLeftOutlined, CheckCircleOutlined, CloseCircleOutlined, DatabaseOutlined,
  ExclamationCircleOutlined, InfoCircleOutlined, QuestionCircleOutlined,
} from '@ant-design/icons-vue';
import type {
  Dataset, DatasetRow, EvalRowResult, EvalTask, PaginatedResponse,
  ReportCompareResponse, ReportCompareRowItem, ReportSummary,
} from '../types';
import * as api from '../services/api';
import MetricHelpDrawer from '../components/MetricHelpDrawer.vue';
import MetricHelpIcon from '../components/MetricHelpIcon.vue';
import { getMetricInfo, groupMetricNames } from '../utils/metricLayers';
import type { MetricLayer } from '../utils/metricLayers';

type MetricGroup = MetricLayer & { metrics: string[] };

const { Title, Text, Paragraph } = Typography;
const route = useRoute();
const router = useRouter();
const evalId = Number(route.params.id);

const formatScore = (score: any, metricName: string): { display: string; color: string; explain: string } => {
  if (score === null || score === undefined) return { display: 'N/A', color: '#999', explain: '指标计算出错，无法得出分数' };
  if (typeof score === 'string') {
    const pass = ['pass', 'yes', 'true', '1'].includes(score.toLowerCase());
    return { display: score, color: pass ? '#52c41a' : '#ff4d4f', explain: pass ? '通过' : '不通过' };
  }
  const num = Number(score);
  const isBinary = ['agent_goal_accuracy', 'harmfulness', 'coherence'].includes(metricName);
  if (isBinary) {
    return num >= 0.5
      ? { display: `${num}（是）`, color: '#52c41a', explain: '满足条件' }
      : { display: `${num}（否）`, color: '#ff4d4f', explain: '不满足条件' };
  }
  const pct = (num * 100).toFixed(1);
  let level = '优秀'; let color = '#52c41a';
  if (num < 0.5) { level = '较差'; color = '#ff4d4f'; }
  else if (num < 0.7) { level = '一般'; color = '#faad14'; }
  else if (num < 0.9) { level = '良好'; color = '#1677ff'; }
  return { display: `${pct}%`, color, explain: `${level}（${num.toFixed(4)} / 1.0）` };
};

const FIELD_META: Record<string, { label: string; group: string; tip: string }> = {
  user_input:            { label: '测试问题 / 对话记录', group: 'input', tip: '你设计的测试用例输入' },
  response:              { label: '被测系统的回答', group: 'output', tip: '从你的 RAG/Agent 系统收集的回答，评测引擎对它打分' },
  retrieved_contexts:    { label: '被测系统检索到的上下文', group: 'output', tip: '从你的 RAG 检索模块收集的文档片段，忠实度指标会检查回答是否基于这些内容' },
  retrieved_context_ids: { label: '被测系统召回的文档 ID', group: 'output', tip: '从你的 RAG 检索模块收集的文档唯一标识，用于 HitRate@K 和 MRR 等确定性检索指标' },
  reference:             { label: '标准答案（你写的）', group: 'ref', tip: '你人工标注的正确答案，评测 LLM 用它来衡量回答质量' },
  reference_tool_calls:  { label: '期望的工具调用（你写的）', group: 'ref', tip: '你标注的 Agent 应该调用哪些工具，工具调用准确度指标会拿实际调用与这里对比' },
  reference_topics:      { label: '允许的话题范围（你写的）', group: 'ref', tip: '你标注的对话应围绕的话题，话题遵守度指标会检查 AI 是否跑题' },
  reference_contexts:    { label: '参考上下文（你写的）', group: 'ref', tip: '你标注的理想检索结果' },
  reference_context_ids: { label: '期望召回的文档 ID（你写的）', group: 'ref', tip: '你标注的正确文档唯一标识，用于判断检索是否命中以及排序是否合理' },
};

const HelpTitle = (label: string, tip: string) =>
  h(Space, { size: 4 }, [
    h('span', label),
    h(Tooltip, { title: tip }, () => h(QuestionCircleOutlined, { style: { color: '#8c8c8c', fontSize: '12px' } })),
  ]);

const layerHeaderCell = (group: MetricLayer, level: 'group' | 'metric' = 'group') => ({
  style: {
    background: level === 'group' ? group.headerBg : group.subHeaderBg,
    borderBottom: `2px solid ${group.headerBorder}`,
    color: group.headerText,
    fontWeight: 600,
  },
});

const renderLayerHeaderTitle = (group: MetricLayer) =>
  h('div', { style: { lineHeight: '1.25' } }, [
    h('div', h(Tag, { color: group.color, style: { marginRight: '6px' } }, () => group.name)),
    group.description
      ? h('div', {
          style: {
            marginTop: '3px',
            color: group.headerText,
            fontSize: '11px',
            fontWeight: 400,
            opacity: 0.82,
            whiteSpace: 'normal',
          },
        }, `（${group.description}）`)
      : null,
  ]);

const metricHelp = (metric: string) =>
  h(MetricHelpIcon, { metricName: metric, onClick: () => (helpMetric.value = metric) });

const DataFieldsView = defineComponent({
  name: 'DataFieldsView',
  props: { data: { type: Object, required: true } },
  setup(props) {
    const classify = () => {
      const entries = Object.entries(props.data as Record<string, any>);
      const inputFields = entries.filter(([k]) => FIELD_META[k]?.group === 'input' || k === 'user_input');
      const outputFields = entries.filter(([k]) => FIELD_META[k]?.group === 'output' || ['response', 'retrieved_contexts'].includes(k));
      const refFields = entries.filter(([k]) => FIELD_META[k]?.group === 'ref' || k.startsWith('reference'));
      const classified = new Set([...inputFields, ...outputFields, ...refFields].map(([k]) => k));
      const otherFields = entries.filter(([k]) => !classified.has(k));
      return { inputFields, outputFields, refFields, otherFields };
    };
    const renderValue = (value: any) => {
      if (value === null || value === undefined) return h(Text, { type: 'secondary' }, () => '（空）');
      if (typeof value === 'object') {
        return h('pre', {
          style: {
            margin: 0, fontSize: '12px', maxHeight: '180px', overflow: 'auto',
            background: '#f9f9f9', padding: '8px', borderRadius: '4px',
            whiteSpace: 'pre-wrap', wordBreak: 'break-word',
          },
        }, JSON.stringify(value, null, 2));
      }
      return h(Text, { style: { whiteSpace: 'pre-wrap', wordBreak: 'break-word' } }, () => String(value));
    };
    const renderGroup = (title: string, desc: string, color: string, fields: [string, any][]) => {
      if (fields.length === 0) return null;
      return h('div', { style: { marginBottom: '20px' } }, [
        h('div', { style: { marginBottom: '8px' } }, [
          h(Tag, { color, style: { fontSize: '12px' } }, () => title),
          h(Text, { type: 'secondary', style: { fontSize: '12px' } }, () => desc),
        ]),
        fields.map(([key, value]) => {
          const meta = FIELD_META[key];
          return h('div', { key, style: { marginBottom: '12px', paddingLeft: '4px', borderLeft: '3px solid #f0f0f0', paddingBottom: '4px' } }, [
            h('div', { style: { marginBottom: '4px' } }, [
              h(Text, { strong: true, style: { fontSize: '13px' } }, () => meta?.label || key),
              meta?.tip
                ? h(Tooltip, { title: meta.tip }, () => h(QuestionCircleOutlined, { style: { color: '#1677ff', marginLeft: '6px', fontSize: '12px' } }))
                : null,
            ]),
            h('div', { style: { paddingLeft: '4px' } }, renderValue(value)),
          ]);
        }),
      ]);
    };
    return () => {
      const { inputFields, outputFields, refFields, otherFields } = classify();
      return h('div', [
        h(Alert, {
          message: '离线评测模式下，以下所有字段都是你填入数据集的。区别在于数据的原始来源不同。',
          type: 'info', showIcon: true, style: { marginBottom: '16px', fontSize: '12px' },
        }),
        renderGroup('📝 测试输入', '你设计的测试问题', 'blue', inputFields),
        renderGroup('🤖 被测系统输出', '从你的 AI 系统运行结果中收集，填入数据集。评测引擎对这些内容打分', 'purple', outputFields),
        renderGroup('✅ 人工标注的标准答案', '你写的正确答案，评测 LLM 拿 AI 输出与这里对比来打分', 'orange', refFields),
        otherFields.length > 0 ? renderGroup('📎 其他', '', 'default', otherFields) : null,
      ]);
    };
  },
});

const summary = ref<ReportSummary | null>(null);
const rows = ref<EvalRowResult[]>([]);
const rowsTotal = ref(0);
const page = ref(1);
const pageSize = ref(20);
const statusFilter = ref<string | undefined>(undefined);
const loading = ref(false);
const rowsLoading = ref(false);
const drawerOpen = ref(false);
const selectedRow = ref<EvalRowResult | null>(null);
const detailLoading = ref(false);
const helpMetric = ref<string | null>(null);
const reviewSaving = ref(false);
const datasetModalOpen = ref(false);
const datasetPreview = ref<Dataset | null>(null);
const datasetRows = ref<DatasetRow[]>([]);
const datasetRowsTotal = ref(0);
const datasetPage = ref(1);
const datasetPageSize = ref(10);
const datasetPreviewLoading = ref(false);
const previewRow = ref<DatasetRow | null>(null);
const compareTasks = ref<EvalTask[]>([]);
const baselineEvalId = ref<number | undefined>(undefined);
const compareLoading = ref(false);
const compareData = ref<ReportCompareResponse | null>(null);
const manualReview = ref({
  manual_status: undefined as string | undefined,
  manual_score: undefined as number | undefined,
  manual_tags: '',
  manual_note: '',
});

const fetchSummary = async () => {
  loading.value = true;
  try {
    summary.value = await api.getReportSummary(evalId);
  } catch {
    message.error('加载报告失败');
  } finally {
    loading.value = false;
  }
};

const fetchRows = async () => {
  rowsLoading.value = true;
  try {
    const data: PaginatedResponse<EvalRowResult> = await api.getReportRows(evalId, page.value, pageSize.value, statusFilter.value);
    rows.value = data.items || [];
    rowsTotal.value = data.total || 0;
  } catch {
    message.error('加载明细失败');
  } finally {
    rowsLoading.value = false;
  }
};

const loadCompareTasks = async () => {
  if (!summary.value?.eval_task) return;
  try {
    const tasks: EvalTask[] = await api.listEvaluations();
    const st = summary.value.eval_task;
    compareTasks.value = (Array.isArray(tasks) ? tasks : []).filter(
      (task) =>
        task.id !== evalId &&
        task.status === 'completed' &&
        task.dataset_id === st.dataset_id &&
        task.scenario_id === st.scenario_id
    );
  } catch {
    compareTasks.value = [];
  }
};

const loadCompare = async (nextBaselineEvalId: number) => {
  baselineEvalId.value = nextBaselineEvalId;
  compareLoading.value = true;
  try {
    compareData.value = await api.compareReport(evalId, nextBaselineEvalId);
  } catch (error: any) {
    compareData.value = null;
    const detail = error?.response?.data?.detail;
    message.error(detail || '加载基线对比失败');
  } finally {
    compareLoading.value = false;
  }
};

const openDetail = async (row: EvalRowResult) => {
  drawerOpen.value = true;
  detailLoading.value = true;
  try {
    const detail = await api.getReportRowDetail(evalId, row.id);
    selectedRow.value = detail;
    manualReview.value = {
      manual_status: detail.manual_status || undefined,
      manual_score: detail.manual_score ?? undefined,
      manual_tags: (detail.manual_tags || []).join(', '),
      manual_note: detail.manual_note || '',
    };
  } catch {
    selectedRow.value = row;
    manualReview.value = {
      manual_status: row.manual_status || undefined,
      manual_score: row.manual_score ?? undefined,
      manual_tags: (row.manual_tags || []).join(', '),
      manual_note: row.manual_note || '',
    };
  } finally {
    detailLoading.value = false;
  }
};

const saveManualReview = async () => {
  if (!selectedRow.value) return;
  reviewSaving.value = true;
  try {
    const payload = {
      manual_status: manualReview.value.manual_status || null,
      manual_score: manualReview.value.manual_score ?? null,
      manual_tags: manualReview.value.manual_tags
        ? manualReview.value.manual_tags.split(',').map((item) => item.trim()).filter(Boolean)
        : [],
      manual_note: manualReview.value.manual_note || null,
    };
    const updated = await api.updateReportRowReview(evalId, selectedRow.value.id, payload);
    selectedRow.value = updated;
    rows.value = rows.value.map((item) => (item.id === updated.id ? updated : item));
    await fetchSummary();
    message.success('人工复核已保存');
  } catch {
    message.error('保存人工复核失败');
  } finally {
    reviewSaving.value = false;
  }
};

const passRateColor = (r: number) => (r >= 0.8 ? '#52c41a' : r >= 0.6 ? '#faad14' : '#ff4d4f');
const deltaColor = (v?: number | null) => (v == null ? '#999' : v > 0 ? '#52c41a' : v < 0 ? '#ff4d4f' : '#666');
const formatPercent = (v?: number | null) => (v == null ? '-' : `${(v * 100).toFixed(1)}%`);
const formatDelta = (v?: number | null) => {
  if (v == null) return '-';
  const prefix = v > 0 ? '+' : '';
  return `${prefix}${(v * 100).toFixed(1)}%`;
};

const metricNames = computed(() => (summary.value ? Object.keys(summary.value.metric_summary || {}) : []));
const evalTask = computed(() => summary.value?.eval_task);
const datasetUrl = computed(() =>
  evalTask.value?.dataset_id ? `/datasets/${evalTask.value.dataset_id}` : undefined
);

const getDatasetRowUrl = (row?: { dataset_row?: DatasetRow | null; row_index?: number | null } | null) => {
  const datasetId = row?.dataset_row?.dataset_id || evalTask.value?.dataset_id;
  if (!datasetId) return undefined;
  const params = new URLSearchParams();
  if (row?.dataset_row?.id) params.set('rowId', String(row.dataset_row.id));
  const rowIndex = row?.dataset_row?.row_index ?? row?.row_index;
  if (rowIndex !== undefined && rowIndex !== null) params.set('rowIndex', String(rowIndex));
  const query = params.toString();
  return `/datasets/${datasetId}${query ? `?${query}` : ''}`;
};

const loadDatasetPreview = async (
  datasetId: number,
  nextPage = datasetPage.value,
  nextPageSize = datasetPageSize.value
) => {
  datasetPreviewLoading.value = true;
  try {
    const [datasetData, rowsData] = await Promise.all([
      api.getDataset(datasetId),
      api.listDatasetRows(datasetId, nextPage, nextPageSize),
    ]);
    datasetPreview.value = datasetData;
    datasetRows.value = rowsData.items || [];
    datasetRowsTotal.value = rowsData.total || 0;
  } catch {
    message.error('加载数据集预览失败');
  } finally {
    datasetPreviewLoading.value = false;
  }
};

const openDatasetPreview = async (row?: EvalRowResult | null) => {
  const datasetId = row?.dataset_row?.dataset_id || evalTask.value?.dataset_id;
  if (!datasetId) return;
  const nextPageSize = 10;
  const rowIndex = row?.dataset_row?.row_index ?? row?.row_index;
  const nextPage = rowIndex !== undefined && rowIndex !== null
    ? Math.floor(rowIndex / nextPageSize) + 1
    : 1;
  previewRow.value = row?.dataset_row || null;
  datasetPage.value = nextPage;
  datasetPageSize.value = nextPageSize;
  datasetModalOpen.value = true;
  await loadDatasetPreview(datasetId, nextPage, nextPageSize);
};

const detailColumns = computed(() => [
  { title: '#', dataIndex: 'row_index', key: 'row_index', width: 50 },
  {
    title: '状态', key: 'status', width: 70,
    customRender: ({ record }: { record: EvalRowResult }) =>
      record.error ? h(Tag, { color: 'warning' }, () => '异常') :
      record.is_pass === true ? h(Tag, { color: 'success' }, () => '通过') :
      record.is_pass === false ? h(Tag, { color: 'error' }, () => '不通过') : h(Tag, {}, () => '-'),
  },
  {
    title: '人工复核',
    key: 'manual_status',
    width: 110,
    customRender: ({ record }: { record: EvalRowResult }) => {
      const colorMap: Record<string, string> = {
        pass: 'success',
        fail: 'error',
        needs_fix: 'warning',
        needs_review: 'processing',
      };
      const labelMap: Record<string, string> = {
        pass: '人工通过',
        fail: '人工驳回',
        needs_fix: '需修复',
        needs_review: '待复核',
      };
      const ms = record.manual_status;
      return ms
        ? h(Tag, { color: (colorMap[ms] || 'default') }, () => labelMap[ms] || ms)
        : h(Text, { type: 'secondary' }, () => '未复核');
    },
  },
  ...(groupMetricNames(metricNames.value) as MetricGroup[]).map((group) => ({
    title: renderLayerHeaderTitle(group),
    key: group.key,
    onHeaderCell: () => layerHeaderCell(group, 'group'),
    children: group.metrics.map((metric) => ({
      title: h(Space, { size: 4 }, [
        h('span', getMetricInfo(metric).shortName),
        metricHelp(metric),
      ]),
      key: metric,
      width: 130,
      onHeaderCell: () => layerHeaderCell(group, 'metric'),
      customRender: ({ record }: { record: EvalRowResult }) => {
        const ms = record.metric_scores?.[metric];
        if (!ms) return h(Text, { type: 'secondary' }, () => '-');
        const { display, color } = formatScore(ms.score, metric);
        return h(Text, { style: { color, fontWeight: 500 } }, () => display);
      },
    })),
  })),
  {
    title: '耗时', dataIndex: 'execution_time_ms', key: 'time', width: 70,
    customRender: ({ record }: { record: EvalRowResult }) =>
      record.execution_time_ms != null ? `${record.execution_time_ms}ms` : '-',
  },
  {
    title: '操作', key: 'actions', width: 150,
    customRender: ({ record }: { record: EvalRowResult }) => {
      const rowUrl = getDatasetRowUrl(record);
      return h(Space, { size: 4 }, [
        h(Button, { type: 'link', size: 'small', onClick: () => openDetail(record) }, () => '详情'),
        rowUrl
          ? h(Button, { type: 'link', size: 'small', onClick: () => openDatasetPreview(record) }, () => '原始行')
          : null,
      ]);
    },
  },
]);

const statusLabel = (status?: string | null) => {
  const labelMap: Record<string, string> = { pass: '通过', fail: '不通过', error: '异常', unknown: '未知' };
  const colorMap: Record<string, string> = { pass: 'success', fail: 'error', error: 'warning', unknown: 'default' };
  return status ? h(Tag, { color: colorMap[status] || 'default' }, () => labelMap[status] || status) : h(Text, { type: 'secondary' }, () => '-');
};

const durationText = computed(() => {
  const task = evalTask.value;
  if (!task?.started_at || !task?.finished_at) return null;
  return Math.round((new Date(task.finished_at).getTime() - new Date(task.started_at).getTime()) / 1000);
});

const evaluatedRows = computed(() => evalTask.value?.total_rows ?? summary.value?.total_count);
const currentDatasetRows = computed(() => evalTask.value?.dataset?.row_count);
const datasetChangedAfterRun = computed(() =>
  typeof currentDatasetRows.value === 'number' &&
  typeof evaluatedRows.value === 'number' &&
  currentDatasetRows.value !== evaluatedRows.value
);

const overviewState = computed(() => {
  if (!summary.value) return null;
  const metricSummary = summary.value.metric_summary || {};
  const metricGroups = groupMetricNames(Object.keys(metricSummary)) as MetricGroup[];
  return { metricSummary, metricGroups };
});

const compareRowsColumns = (groupKey: string) => [
  { title: '#', dataIndex: 'row_index', key: 'row_index', width: 70 },
  { title: '基线状态', dataIndex: 'baseline_status', key: 'baseline_status', width: 100, customRender: ({ record }: { record: ReportCompareRowItem }) => statusLabel(record.baseline_status) },
  { title: '当前状态', dataIndex: 'current_status', key: 'current_status', width: 100, customRender: ({ record }: { record: ReportCompareRowItem }) => statusLabel(record.current_status) },
  {
    title: '主要指标变化',
    key: 'metric_delta',
    customRender: ({ record }: { record: ReportCompareRowItem }) => {
      const entries = Object.entries(record.metric_deltas || {}).slice(0, 4);
      if (entries.length === 0) return h(Text, { type: 'secondary' }, () => '-');
      return h(Space, { size: [4, 4], wrap: true }, entries.map(([metric, item]) =>
        h(Tag, {
          key: metric,
          color: item.delta == null ? 'default' : item.delta >= 0 ? 'green' : 'red',
        }, () => `${getMetricInfo(metric).shortName || metric}: ${formatDelta(item.delta)}`)
      ));
    },
  },
  {
    title: '操作',
    key: 'actions',
    width: 90,
    customRender: ({ record }: { record: ReportCompareRowItem }) =>
      record.current_result_id
        ? h(Button, {
            type: 'link',
            size: 'small',
            onClick: async () => {
              const rows = compareData.value?.row_changes?.[groupKey] || [];
              const row = rows.find((item) => item.current_result_id === record.current_result_id);
              if (row?.current_result_id) {
                await openDetail({
                  id: row.current_result_id,
                  eval_task_id: evalId,
                  row_index: row.row_index,
                  metric_scores: {},
                  is_pass: null,
                  execution_time_ms: null,
                  error: null,
                  dataset_row: row.dataset_row || undefined,
                  created_at: new Date().toISOString(),
                } as EvalRowResult);
              }
            },
          }, () => '详情')
        : '-',
  },
];

const datasetFieldNames = computed(() => {
  if (datasetPreview.value?.field_schema?.length) {
    return datasetPreview.value.field_schema.map((field) => field.name);
  }
  return Array.from(new Set(datasetRows.value.flatMap((row) => Object.keys(row.data || {}))));
});

const renderDatasetPreviewValue = (value: any) => {
  if (value === null || value === undefined) return h(Text, { type: 'secondary' }, () => '-');
  const text = typeof value === 'string' ? value : JSON.stringify(value);
  return h(Text, { style: { fontSize: '12px' } }, () => (text.length > 80 ? `${text.slice(0, 80)}...` : text));
};

const datasetPreviewColumns = computed(() => [
  { title: '#', dataIndex: 'row_index', key: 'row_index', width: 60 },
  ...datasetFieldNames.value.map((fieldName) => ({
    title: FIELD_META[fieldName]?.label || fieldName,
    key: fieldName,
    width: 180,
    ellipsis: true,
    customRender: ({ record }: { record: DatasetRow }) => renderDatasetPreviewValue(record.data?.[fieldName]),
  })),
]);

const overviewMetricColumns = (group: MetricGroup) => [
  {
    title: '指标', dataIndex: 'metric', key: 'metric', width: 200,
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) => h(Space, [
      h(Text, { strong: true }, () => getMetricInfo(record.metric).shortName),
      metricHelp(record.metric),
    ]),
  },
  {
    title: '比较方式', key: 'compare', onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) => h(Text, { type: 'secondary' }, () => getMetricInfo(record.metric).short),
  },
  {
    title: '平均分', dataIndex: 'mean', key: 'mean', width: 100, onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) =>
      record.mean != null ? h(Text, { strong: true }, () => `${(record.mean * 100).toFixed(1)}%`) : '-',
  },
  {
    title: '最低 / 最高', key: 'range', width: 120, onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) =>
      record.min != null ? `${(record.min * 100).toFixed(1)}% ~ ${(record.max * 100).toFixed(1)}%` : '-',
  },
  {
    title: HelpTitle('指标通过率', '按单个指标统计：该指标得分达到阈值的样本数 / 该指标成功出分的样本数。它和顶部样本通过率不是同一个统计口径。'),
    dataIndex: 'pass_rate',
    key: 'pass_rate',
    width: 120,
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) =>
      record.pass_rate != null
        ? h(Text, { style: { color: passRateColor(record.pass_rate) } }, () => `${(record.pass_rate * 100).toFixed(1)}%`)
        : '-',
  },
];

const scoreGroups = computed(() => {
  if (!selectedRow.value) return [];
  return groupMetricNames(Object.keys(selectedRow.value.metric_scores || {}));
});

const scoreGroupRows = (group: MetricGroup) => {
  const scores = selectedRow.value?.metric_scores || {};
  return group.metrics.map((metric) => {
    const result = scores[metric] || { score: null, reason: '' };
    const info = getMetricInfo(metric);
    const { display, color, explain } = formatScore(result.score, metric);
    return { metric, info, result, display, color, explain };
  });
};

const scoreGroupColumns = (group: MetricGroup) => [
  {
    title: '指标', width: 140, dataIndex: 'metric',
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) => h(Space, { size: 4, align: 'start' }, [
      h('div', [
        h(Text, { strong: true }, () => record.info.shortName || record.metric),
        h('div', { style: { fontSize: '11px', color: '#999', lineHeight: '1.3', marginTop: '2px' } }, record.info.short),
      ]),
      metricHelp(record.metric),
    ]),
  },
  {
    title: '得分', width: 90, dataIndex: 'display',
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) =>
      h(Text, { style: { color: record.color, fontWeight: 600, fontSize: '15px' } }, () => record.display),
  },
  {
    title: '等级', width: 70, dataIndex: 'explain',
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) => {
      const level = String(record.explain).split('（')[0];
      const tagColor = record.color === '#52c41a' ? 'success' : record.color === '#ff4d4f' ? 'error' : record.color === '#faad14' ? 'warning' : 'processing';
      return h(Tag, { color: tagColor }, () => level);
    },
  },
  {
    title: '评判标准', dataIndex: 'subjects', ellipsis: false,
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) =>
      h(Text, { type: 'secondary', style: { fontSize: '12px', lineHeight: '1.5' } }, () => record.info.subjects || '自定义指标'),
  },
  {
    title: group.key === 'retrieval_unit' ? '计算说明' : 'LLM 评判理由',
    dataIndex: 'reason',
    onHeaderCell: () => layerHeaderCell(group, 'metric'),
    customRender: ({ record }: { record: any }) =>
      record.result.reason
        ? h(Text, { style: { fontSize: '12px', lineHeight: '1.5' } }, () => record.result.reason)
        : h(Text, { type: 'secondary', style: { fontSize: '12px' } }, () => '未返回理由'),
  },
];

const compareMetricColumns = [
  { title: '指标', dataIndex: 'metric', key: 'metric', customRender: ({ record }: { record: any }) => getMetricInfo(record.metric).shortName || record.metric },
  { title: '基线均分', dataIndex: 'baseline_mean', key: 'baseline_mean', customRender: ({ record }: { record: any }) => formatPercent(record.baseline_mean) },
  { title: '当前均分', dataIndex: 'current_mean', key: 'current_mean', customRender: ({ record }: { record: any }) => formatPercent(record.current_mean) },
  {
    title: '均分变化', dataIndex: 'mean_delta', key: 'mean_delta',
    customRender: ({ record }: { record: any }) => h(Text, { style: { color: deltaColor(record.mean_delta) } }, () => formatDelta(record.mean_delta)),
  },
  {
    title: HelpTitle('基线指标通过率', '基线评测中，该单个指标达到阈值的样本占比。'),
    dataIndex: 'baseline_pass_rate', key: 'baseline_pass_rate',
    customRender: ({ record }: { record: any }) => formatPercent(record.baseline_pass_rate),
  },
  {
    title: HelpTitle('当前指标通过率', '当前评测中，该单个指标达到阈值的样本占比。'),
    dataIndex: 'current_pass_rate', key: 'current_pass_rate',
    customRender: ({ record }: { record: any }) => formatPercent(record.current_pass_rate),
  },
  {
    title: HelpTitle('指标通过率变化', '当前指标通过率减去基线指标通过率。'),
    dataIndex: 'pass_rate_delta', key: 'pass_rate_delta',
    customRender: ({ record }: { record: any }) => h(Text, { style: { color: deltaColor(record.pass_rate_delta) } }, () => formatDelta(record.pass_rate_delta)),
  },
];

const compareRowGroups: Record<string, string> = {
  new_failures: '新增失败',
  fixed: '已修复',
  still_failing: '持续失败',
  new_errors: '新增异常',
  still_passing: '持续通过',
};

const compareRowColors: Record<string, string> = {
  new_failures: 'red',
  fixed: 'green',
  still_failing: 'orange',
  new_errors: 'warning',
  still_passing: 'blue',
};

onMounted(() => {
  fetchSummary();
  fetchRows();
});

watch(summary, (val) => {
  if (val) loadCompareTasks();
});

watch([statusFilter, page, pageSize], () => {
  fetchRows();
});
</script>

<template>
  <div>
    <Spin :spinning="loading">
      <Space style="margin-bottom: 16px">
        <Button @click="router.push('/evaluations')">
          <template #icon><ArrowLeftOutlined /></template>
          返回评测列表
        </Button>
        <Title :level="4" style="margin: 0">评测报告</Title>
      </Space>

      <Tabs defaultActiveKey="overview">
        <TabPane key="overview" tab="评测总览">
          <template v-if="summary">
            <Row :gutter="16" style="margin-bottom: 24px">
              <Col :span="6">
                <Card>
                  <Statistic
                    :title="HelpTitle('样本通过率', '按样本维度统计：一条样本需要满足本次场景下所有参与准入判断的指标阈值，才会计为样本通过。')"
                    :value="(summary.pass_rate * 100).toFixed(1)"
                    suffix="%"
                    :value-style="{ color: passRateColor(summary.pass_rate) }"
                  />
                </Card>
              </Col>
              <Col :span="6">
                <Card><Statistic title="评测样本数" :value="summary.total_count" /></Card>
              </Col>
              <Col :span="6">
                <Card><Statistic title="样本通过" :value="summary.pass_count" :value-style="{ color: '#52c41a' }" /></Card>
              </Col>
              <Col :span="6">
                <Card><Statistic title="样本不通过" :value="summary.fail_count" :value-style="{ color: '#ff4d4f' }" /></Card>
              </Col>
            </Row>

            <Row v-if="summary.manual_review_summary" :gutter="16" style="margin-bottom: 24px">
              <Col :span="6">
                <Card>
                  <Statistic
                    :title="HelpTitle('已人工复核', '人工已给出复核结论的样本数，不参与自动样本通过率计算。')"
                    :value="summary.manual_review_summary.reviewed_count || 0"
                  />
                </Card>
              </Col>
              <Col :span="6">
                <Card><Statistic title="人工判定通过" :value="summary.manual_review_summary.manual_pass_count || 0" :value-style="{ color: '#52c41a' }" /></Card>
              </Col>
              <Col :span="6">
                <Card><Statistic title="人工判定驳回" :value="summary.manual_review_summary.manual_fail_count || 0" :value-style="{ color: '#ff4d4f' }" /></Card>
              </Col>
              <Col :span="6">
                <Card>
                  <Statistic
                    :title="HelpTitle('待修复/待复核', '人工标记为需要修复或仍需继续复核的样本数，用于后续坏例沉淀和跟进。')"
                    :value="(summary.manual_review_summary.manual_needs_fix_count || 0) + (summary.manual_review_summary.manual_needs_review_count || 0)"
                    :value-style="{ color: '#faad14' }"
                  />
                </Card>
              </Col>
            </Row>

            <Card title="各指标得分概览" style="margin-bottom: 24px">
              <template #extra>
                <Text type="secondary">指标维度统计，分数范围 0~1；通过率按单个指标阈值单独计算</Text>
              </template>
              <Space direction="vertical" style="width: 100%" :size="16">
                <template v-for="group in overviewState?.metricGroups" :key="group.key">
                  <Card size="small">
                    <template #title>
                      <Space :size="6" wrap>
                        <Tag :color="group.color">{{ group.name }}</Tag>
                        <Text type="secondary" style="font-size: 12px">（{{ group.description }}）</Text>
                      </Space>
                    </template>
                    <Table
                      row-key="metric"
                      :data-source="group.metrics.map((name) => ({ key: name, metric: name, ...overviewState?.metricSummary[name] }))"
                      :pagination="false"
                      size="small"
                      :columns="overviewMetricColumns(group)"
                    />
                  </Card>
                </template>
              </Space>
            </Card>

            <Card title="基本信息">
              <Alert
                v-if="datasetChangedAfterRun"
                type="warning"
                show-icon
                style="margin-bottom: 16px"
                message="当前数据集行数与本次评测行数不一致"
                :description="`这份报告是历史执行结果：本次评测实际执行 ${evaluatedRows} 条；当前数据集已有 ${currentDatasetRows} 条。新增或删除的数据不会自动进入旧报告，请在评测执行页克隆该任务并重新执行。`"
              />
              <Descriptions :column="2" size="small">
                <Descriptions.Item label="评测名称">{{ evalTask?.name || '-' }}</Descriptions.Item>
                <Descriptions.Item label="数据集">
                  <Button
                    v-if="datasetUrl"
                    type="link"
                    size="small"
                    style="padding: 0; height: auto"
                    @click="openDatasetPreview()"
                  >
                    <template #icon><DatabaseOutlined /></template>
                    {{ evalTask?.dataset?.name || `数据集 #${evalTask?.dataset_id}` }}
                  </Button>
                  <template v-else>{{ evalTask?.dataset?.name || '-' }}</template>
                </Descriptions.Item>
                <Descriptions.Item label="本次评测行数">{{ evaluatedRows ?? '-' }}</Descriptions.Item>
                <Descriptions.Item label="当前数据集行数">{{ currentDatasetRows ?? '-' }}</Descriptions.Item>
                <Descriptions.Item label="场景">{{ evalTask?.scenario_snapshot?.name || evalTask?.scenario?.name || '-' }}</Descriptions.Item>
                <Descriptions.Item label="评测 LLM">{{ evalTask?.llm_config?.name || '-' }}</Descriptions.Item>
                <Descriptions.Item label="执行时间">{{ evalTask?.started_at ? new Date(evalTask.started_at).toLocaleString('zh-CN') : '-' }}</Descriptions.Item>
                <Descriptions.Item label="耗时">{{ durationText !== null ? `${durationText} 秒` : '-' }}</Descriptions.Item>
              </Descriptions>
            </Card>
          </template>
        </TabPane>

        <TabPane key="detail" tab="逐条明细">
          <div>
            <Space style="margin-bottom: 16px">
              <Text>状态筛选:</Text>
              <Select
                style="width: 140px"
                allow-clear
                placeholder="全部"
                :value="statusFilter"
                :options="[{ label: '通过', value: 'pass' }, { label: '不通过', value: 'fail' }, { label: '错误', value: 'error' }]"
                @change="(v: any) => { statusFilter = v; page = 1; }"
              />
            </Space>
            <Table
              row-key="id"
              :loading="rowsLoading"
              :columns="detailColumns"
              :data-source="rows"
              :scroll="{ x: 'max-content' }"
              :pagination="{
                current: page,
                pageSize,
                total: rowsTotal,
                showSizeChanger: true,
                showTotal: (count: number) => `共 ${count} 条`,
                onChange: (nextPage: number, nextPageSize: number) => { page = nextPage; pageSize = nextPageSize; },
              }"
            />
            <Drawer
              :title="`第 ${selectedRow?.row_index ?? '-'} 条评测详情`"
              :open="drawerOpen"
              :width="680"
              @close="() => { drawerOpen = false; selectedRow = null; }"
            >
              <Spin :spinning="detailLoading">
                <template v-if="selectedRow">
                  <div style="margin-bottom: 16px">
                    <Tag v-if="selectedRow.is_pass === true" color="success" style="font-size: 14px; padding: 4px 12px">✓ 该条数据通过评测</Tag>
                    <Tag v-else-if="selectedRow.is_pass === false" color="error" style="font-size: 14px; padding: 4px 12px">✗ 该条数据未通过评测</Tag>
                    <Tag v-if="selectedRow.error" color="warning" style="font-size: 14px; padding: 4px 12px">⚠ 评测异常</Tag>
                  </div>

                  <Card size="small" title="🧑 人工复核" style="margin-bottom: 16px">
                    <Space direction="vertical" style="width: 100%" :size="12">
                      <div>
                        <Text strong style="display: block; margin-bottom: 6px">人工结论</Text>
                        <Select
                          style="width: 220px"
                          allow-clear
                          placeholder="请选择人工结论"
                          :value="manualReview.manual_status"
                          :options="[
                            { label: '人工通过', value: 'pass' },
                            { label: '人工驳回', value: 'fail' },
                            { label: '需要修复', value: 'needs_fix' },
                            { label: '待复核', value: 'needs_review' },
                          ]"
                          @change="(v: any) => (manualReview.manual_status = v)"
                        />
                      </div>
                      <div>
                        <Text strong style="display: block; margin-bottom: 6px">人工分数（可选）</Text>
                        <Input
                          style="width: 220px"
                          placeholder="0 ~ 1，例如 0.8"
                          :value="manualReview.manual_score"
                          @change="(e: any) => (manualReview.manual_score = e.target.value === '' ? undefined : Number(e.target.value))"
                        />
                      </div>
                      <div>
                        <Text strong style="display: block; margin-bottom: 6px">问题标签</Text>
                        <Input
                          placeholder="用逗号分隔，例如：检索漏召回, 回答不完整"
                          :value="manualReview.manual_tags"
                          @change="(e: any) => (manualReview.manual_tags = e.target.value)"
                        />
                      </div>
                      <div>
                        <Text strong style="display: block; margin-bottom: 6px">复核备注</Text>
                        <Textarea
                          :auto-size="{ minRows: 3, maxRows: 6 }"
                          placeholder="写下为什么自动结论不可信，或这条样本后续要怎么处理"
                          :value="manualReview.manual_note"
                          @change="(e: any) => (manualReview.manual_note = e.target.value)"
                        />
                      </div>
                      <Space align="center">
                        <Button type="primary" :loading="reviewSaving" @click="saveManualReview">保存人工复核</Button>
                        <Text v-if="selectedRow.reviewed_at" type="secondary">上次保存：{{ new Date(selectedRow.reviewed_at).toLocaleString('zh-CN') }}</Text>
                      </Space>
                    </Space>
                  </Card>

                  <Title :level="5">📊 指标评分详情</Title>
                  <Alert message="LLM 类指标由平台原生 Judge 调用当前配置的评测模型打分并返回理由；确定性指标由后端代码直接计算。" type="info" show-icon style="margin-bottom: 12px" />

                  <Space direction="vertical" style="width: 100%" :size="12">
                    <template v-for="group in scoreGroups" :key="group.key">
                      <Card size="small">
                        <template #title>
                          <Space :size="6" wrap>
                            <Tag :color="group.color">{{ group.name }}</Tag>
                            <Text type="secondary" style="font-size: 12px">（{{ group.description }}）</Text>
                          </Space>
                        </template>
                        <Table
                          row-key="metric"
                          :data-source="scoreGroupRows(group)"
                          :pagination="false"
                          size="small"
                          bordered
                          :columns="scoreGroupColumns(group)"
                        />
                      </Card>
                    </template>
                  </Space>

                  <Divider />

                  <Space align="center" style="width: 100%; justify-content: space-between; margin-bottom: 8px">
                    <Title :level="5" style="margin: 0">📄 原始数据</Title>
                    <Button v-if="getDatasetRowUrl(selectedRow)" size="small" @click="openDatasetPreview(selectedRow)">
                      <template #icon><DatabaseOutlined /></template>
                      在数据集中定位
                    </Button>
                  </Space>
                  <DataFieldsView v-if="selectedRow.dataset_row?.data" :data="selectedRow.dataset_row.data" />
                  <Text v-else type="secondary">无原始数据</Text>

                  <template v-if="selectedRow.endpoint_trace">
                    <Divider />
                    <Title :level="5">接口调用追踪</Title>
                    <Space direction="vertical" style="width: 100%" :size="12">
                      <Space wrap>
                        <Tag :color="selectedRow.endpoint_trace.status === 'success' ? 'green' : 'red'">
                          {{ selectedRow.endpoint_trace.status === 'success' ? '调用成功' : '调用失败' }}
                        </Tag>
                        <Text v-if="selectedRow.endpoint_trace.status_code" type="secondary">HTTP {{ selectedRow.endpoint_trace.status_code }}</Text>
                        <Text v-if="selectedRow.endpoint_trace.latency_ms" type="secondary">{{ selectedRow.endpoint_trace.latency_ms }}ms</Text>
                      </Space>
                      <Card v-if="selectedRow.endpoint_trace.extracted_fields" size="small" title="解析后的评测字段">
                        <DataFieldsView :data="selectedRow.endpoint_trace.extracted_fields" />
                      </Card>
                      <Alert
                        v-if="selectedRow.endpoint_trace.mapping_errors && Object.keys(selectedRow.endpoint_trace.mapping_errors).length > 0"
                        type="warning"
                        show-icon
                        message="字段映射提示"
                        :description="JSON.stringify(selectedRow.endpoint_trace.mapping_errors)"
                      />
                      <Card v-if="selectedRow.endpoint_trace.request_body" size="small" title="请求体">
                        <pre style="margin: 0; white-space: pre-wrap; max-height: 220px; overflow: auto">{{ JSON.stringify(selectedRow.endpoint_trace.request_body, null, 2) }}</pre>
                      </Card>
                      <Card v-if="selectedRow.endpoint_trace.raw_response" size="small" title="原始响应">
                        <pre style="margin: 0; white-space: pre-wrap; max-height: 260px; overflow: auto">{{ selectedRow.endpoint_trace.raw_response }}</pre>
                      </Card>
                    </Space>
                  </template>

                  <template v-if="selectedRow.error">
                    <Divider />
                    <Title :level="5" style="color: #ff4d4f">⚠ 错误信息</Title>
                    <Paragraph type="danger" style="white-space: pre-wrap">{{ selectedRow.error }}</Paragraph>
                  </template>

                  <div style="margin-top: 16px">
                    <Text type="secondary">执行耗时: {{ selectedRow.execution_time_ms ?? '-' }}ms</Text>
                  </div>
                </template>
              </Spin>
            </Drawer>
          </div>
        </TabPane>

        <TabPane key="compare" tab="基线对比">
          <div>
            <Card style="margin-bottom: 16px">
              <Space direction="vertical" style="width: 100%" :size="12">
                <Space wrap>
                  <Text strong>选择基线任务</Text>
                  <Select
                    style="width: 360px"
                    placeholder="选择同数据集、同场景的历史评测任务"
                    :value="baselineEvalId"
                    :loading="compareLoading"
                    :options="compareTasks.map((task) => ({
                      label: `${task.name} · ${new Date(task.created_at).toLocaleString('zh-CN')}`,
                      value: task.id,
                    }))"
                    @change="(v: any) => loadCompare(v)"
                  />
                </Space>
                <Text type="secondary">
                  本期基线对比仅支持同一数据集、同一场景、同一指标集，样本按数据行 ID 精确匹配。
                </Text>
                <Alert v-if="compareTasks.length === 0" type="info" show-icon message="暂无可对比的历史评测任务" />
              </Space>
            </Card>

            <Spin :spinning="compareLoading">
              <template v-if="compareData">
                <Row :gutter="16" style="margin-bottom: 16px">
                  <Col :span="6">
                    <Card>
                      <Statistic
                        :title="HelpTitle('样本通过率变化', '对比两次评测的整体样本通过率，按样本通过/不通过结果计算。')"
                        :value="formatDelta(compareData.summary_delta.pass_rate_delta)"
                        :value-style="{ color: deltaColor(compareData.summary_delta.pass_rate_delta) }"
                      />
                      <Text type="secondary">
                        基线样本 {{ formatPercent(compareData.summary_delta.baseline_pass_rate) }} / 当前样本 {{ formatPercent(compareData.summary_delta.current_pass_rate) }}
                      </Text>
                    </Card>
                  </Col>
                  <Col :span="6">
                    <Card><Statistic title="新增失败" :value="compareData.row_changes.new_failures?.length || 0" :value-style="{ color: '#ff4d4f' }" /></Card>
                  </Col>
                  <Col :span="6">
                    <Card><Statistic title="已修复" :value="compareData.row_changes.fixed?.length || 0" :value-style="{ color: '#52c41a' }" /></Card>
                  </Col>
                  <Col :span="6">
                    <Card><Statistic title="持续失败" :value="compareData.row_changes.still_failing?.length || 0" :value-style="{ color: '#faad14' }" /></Card>
                  </Col>
                </Row>

                <Card title="指标变化" style="margin-bottom: 16px">
                  <Table
                    row-key="metric"
                    size="small"
                    :data-source="compareData.metric_deltas"
                    :pagination="false"
                    :columns="compareMetricColumns"
                  />
                </Card>

                <template v-for="(title, key) in compareRowGroups" :key="key">
                  <Card
                    v-if="compareData.row_changes[key]?.length"
                    size="small"
                    style="margin-bottom: 16px"
                  >
                    <template #title>
                      <Space>
                        <Tag :color="compareRowColors[key]">{{ title }}</Tag>
                        <Text type="secondary">{{ compareData.row_changes[key].length }} 条</Text>
                      </Space>
                    </template>
                    <Table
                      :row-key="(record: ReportCompareRowItem) => `${key}-${record.dataset_row_id}`"
                      size="small"
                      :data-source="compareData.row_changes[key]"
                      :pagination="{ pageSize: 8 }"
                      :columns="compareRowsColumns(key)"
                    />
                  </Card>
                </template>
              </template>
            </Spin>
          </div>
        </TabPane>
      </Tabs>

      <Modal
        :title="previewRow ? `原始数据行 #${previewRow.row_index}` : '数据集预览'"
        :open="datasetModalOpen"
        :width="'88vw'"
        :style="{ top: '32px' }"
        @cancel="() => { datasetModalOpen = false; previewRow = null; }"
      >
        <template #title>
          <Space>
            <DatabaseOutlined />
            <span>{{ previewRow ? `原始数据行 #${previewRow.row_index}` : '数据集预览' }}</span>
          </Space>
        </template>
        <Spin :spinning="datasetPreviewLoading">
          <Descriptions v-if="datasetPreview" size="small" :column="3" style="margin-bottom: 16px">
            <Descriptions.Item label="数据集">{{ datasetPreview.name }}</Descriptions.Item>
            <Descriptions.Item label="样本类型">{{ datasetPreview.sample_type }}</Descriptions.Item>
            <Descriptions.Item label="数据行数">{{ datasetPreview.row_count }}</Descriptions.Item>
          </Descriptions>
          <Card v-if="previewRow?.data" size="small" title="当前原始行内容" style="margin-bottom: 16px">
            <DataFieldsView :data="previewRow.data" />
          </Card>
          <Table
            row-key="id"
            size="small"
            :columns="datasetPreviewColumns"
            :data-source="datasetRows"
            :scroll="{ x: 'max-content', y: 360 }"
            :row-class-name="(record: DatasetRow) => (previewRow?.id === record.id ? 'dataset-row-highlight' : '')"
            @row-click="(record: DatasetRow) => (previewRow = record)"
            :pagination="{
              current: datasetPage,
              pageSize: datasetPageSize,
              total: datasetRowsTotal,
              showSizeChanger: true,
              showTotal: (count: number) => `共 ${count} 条`,
              onChange: (nextPage: number, nextPageSize: number) => {
                datasetPage = nextPage;
                datasetPageSize = nextPageSize;
                if (evalTask?.dataset_id) loadDatasetPreview(evalTask.dataset_id, nextPage, nextPageSize);
              },
            }"
          />
        </Spin>
        <template #footer>
          <Space>
            <Button v-if="datasetUrl" @click="router.push(previewRow ? getDatasetRowUrl({ dataset_row: previewRow }) || datasetUrl : datasetUrl)">
              打开数据集页面
            </Button>
            <Button type="primary" @click="datasetModalOpen = false">关闭</Button>
          </Space>
        </template>
      </Modal>
    </Spin>

    <MetricHelpDrawer :open="!!helpMetric" :metric-name="helpMetric" @close="helpMetric = null" />
  </div>
</template>

<style>
.dataset-row-highlight > td {
  background: #fff7e6 !important;
  box-shadow: inset 3px 0 0 #faad14;
}
</style>
