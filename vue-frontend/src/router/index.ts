import { createRouter, createWebHistory } from 'vue-router';
import type { RouteRecordRaw } from 'vue-router';
import AppLayout from '../AppLayout.vue';

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    component: AppLayout,
    children: [
      { path: '', redirect: '/workbench' },
      { path: 'workbench', name: 'workbench', component: () => import('../pages/ExperimentWorkbenchPage.vue'), meta: { title: '评测实验工作台' } },
      { path: 'llm-configs', name: 'llm-configs', component: () => import('../pages/LLMConfigPage.vue'), meta: { title: 'LLM配置' } },
      { path: 'datasets', name: 'datasets', component: () => import('../pages/DatasetListPage.vue'), meta: { title: '数据管理' } },
      { path: 'datasets/rag-builder', name: 'rag-builder', component: () => import('../pages/RagDatasetBuilderPage.vue'), meta: { title: 'RAG数据集构建' } },
      { path: 'datasets/:id', name: 'dataset-detail', component: () => import('../pages/DatasetDetailPage.vue'), meta: { title: '数据集详情' } },
      { path: 'metrics', name: 'metrics', component: () => import('../pages/MetricListPage.vue'), meta: { title: '指标管理' } },
      { path: 'endpoint-targets', name: 'endpoint-targets', component: () => import('../pages/EndpointTargetPage.vue'), meta: { title: '被测接口' } },
      { path: 'scenarios', name: 'scenarios', component: () => import('../pages/ScenarioListPage.vue'), meta: { title: '场景管理' } },
      { path: 'evaluations', name: 'evaluations', component: () => import('../pages/EvaluationPage.vue'), meta: { title: '评测执行' } },
      { path: 'blind-tests', name: 'blind-tests', component: () => import('../pages/BlindTestPage.vue'), meta: { title: '人工盲测' } },
      { path: 'reports', name: 'reports', component: () => import('../pages/ReportListPage.vue'), meta: { title: '评测报告' } },
      { path: 'reports/:id', name: 'report-detail', component: () => import('../pages/ReportDetailPage.vue'), meta: { title: '报告详情' } },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/workbench' },
];

const router = createRouter({
  history: createWebHistory(),
  routes,
});

export default router;
