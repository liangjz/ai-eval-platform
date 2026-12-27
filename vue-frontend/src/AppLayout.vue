<script setup lang="ts">
import { computed, h, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { Layout, Menu, Button, Space, Typography } from 'ant-design-vue';
import {
  SettingOutlined,
  DatabaseOutlined,
  AppstoreOutlined,
  PlayCircleOutlined,
  BarChartOutlined,
  SwapOutlined,
  SlidersOutlined,
  ApiOutlined,
  ExperimentOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
} from '@ant-design/icons-vue';

const route = useRoute();
const router = useRouter();

const collapsed = ref(false);

const icon = (component: unknown) => () => h(component as never);

const menuItems = [
  {
    key: 'workflow',
    type: 'group',
    label: '实验流程',
    children: [{ key: '/workbench', icon: icon(ExperimentOutlined), label: '评测实验工作台' }],
  },
  {
    key: 'resources',
    type: 'group',
    label: '资源管理',
    children: [
      { key: '/datasets', icon: icon(DatabaseOutlined), label: '数据管理' },
      { key: '/metrics', icon: icon(SlidersOutlined), label: '指标管理' },
      { key: '/endpoint-targets', icon: icon(ApiOutlined), label: '被测接口' },
      { key: '/scenarios', icon: icon(AppstoreOutlined), label: '场景管理' },
      { key: '/llm-configs', icon: icon(SettingOutlined), label: 'LLM配置' },
    ],
  },
  {
    key: 'results',
    type: 'group',
    label: '结果分析',
    children: [
      { key: '/evaluations', icon: icon(PlayCircleOutlined), label: '评测执行' },
      { key: '/reports', icon: icon(BarChartOutlined), label: '评测报告' },
      { key: '/blind-tests', icon: icon(SwapOutlined), label: '人工盲测' },
    ],
  },
];

const selectedKey = computed(() => '/' + route.path.split('/')[1]);

const handleMenuClick = (item: { key: string | number }) => {
  router.push(String(item.key));
};
</script>

<template>
  <Layout class="app-shell">
    <Layout.Header class="app-header">
      <Space :size="12" align="center">
        <div class="brand-mark">
          <ExperimentOutlined />
        </div>
        <div>
          <Typography.Title :level="4" class="brand-title">AI 评测平台</Typography.Title>
          <div class="brand-subtitle">RAG / Agent / 多轮对话评测中枢</div>
        </div>
      </Space>
    </Layout.Header>
    <Layout class="app-body">
      <Layout.Sider
        collapsible
        :collapsed="collapsed"
        :trigger="null"
        theme="dark"
        :width="232"
        :collapsed-width="80"
        class="app-sider"
      >
        <div class="sider-toolbar">
          <span v-if="!collapsed">导航</span>
          <Button
            type="text"
            size="small"
            class="sider-collapse-button"
            @click="collapsed = !collapsed"
          >
            <MenuUnfoldOutlined v-if="collapsed" />
            <MenuFoldOutlined v-else />
          </Button>
        </div>
        <Menu
          mode="inline"
          theme="dark"
          class="app-menu"
          :selected-keys="[selectedKey]"
          :items="menuItems"
          @click="handleMenuClick"
        />
      </Layout.Sider>
      <Layout class="workspace-layout">
        <Layout.Content class="workspace-content">
          <router-view />
        </Layout.Content>
      </Layout>
    </Layout>
  </Layout>
</template>
