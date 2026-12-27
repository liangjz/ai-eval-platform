<script setup lang="ts">
import { Tag, Typography } from 'ant-design-vue';

const props = defineProps<{
  messages: Array<{
    type: string;
    content: string;
    tool_calls?: Array<{ name: string; arguments: any }>;
  }>;
}>();

const { Text } = Typography;

const classify = (type: string) => {
  const isHuman = type === 'human' || type === 'user' || type === 'HumanMessage';
  const isAI = type === 'ai' || type === 'assistant' || type === 'AIMessage';
  const isTool = type === 'tool' || type === 'ToolMessage';
  let bgColor = '#f5f5f5';
  let label = type;
  let tagColor = 'default';
  if (isHuman) {
    bgColor = '#e6f4ff';
    label = '用户';
    tagColor = 'blue';
  } else if (isAI) {
    bgColor = '#f5f5f5';
    label = 'AI';
    tagColor = 'default';
  } else if (isTool) {
    bgColor = '#f6ffed';
    label = '工具';
    tagColor = 'green';
  }
  return { isTool, bgColor, label, tagColor };
};
</script>

<template>
  <Text v-if="!props.messages || props.messages.length === 0" type="secondary">无对话数据</Text>
  <div v-else style="display: flex; flex-direction: column; gap: 8px">
    <div v-for="(msg, idx) in props.messages" :key="idx">
      <div
        :style="{
          padding: '8px 12px',
          borderRadius: '8px',
          backgroundColor: classify(msg.type).bgColor,
          border: classify(msg.type).isTool ? '1px solid #b7eb8f' : '1px solid #f0f0f0',
        }"
      >
        <div style="margin-bottom: 4px">
          <Tag :color="classify(msg.type).tagColor" style="margin-right: 4px">{{ classify(msg.type).label }}</Tag>
        </div>
        <Text style="white-space: pre-wrap; word-break: break-all; font-size: 13px">
          {{ msg.content }}
        </Text>
        <div v-if="msg.tool_calls && msg.tool_calls.length > 0" style="margin-top: 8px">
          <div v-for="(tc, tcIdx) in msg.tool_calls" :key="tcIdx" style="margin-bottom: 4px">
            <Tag color="purple">{{ tc.name }}</Tag>
            <pre
              style="
                background: #fafafa;
                padding: 8px;
                border-radius: 4px;
                font-size: 12px;
                margin: 4px 0 0 0;
                max-height: 120px;
                overflow: auto;
              "
            >{{ typeof tc.arguments === 'string' ? tc.arguments : JSON.stringify(tc.arguments, null, 2) }}</pre>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
