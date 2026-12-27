<script setup lang="ts">
import { h, reactive, ref, watch } from 'vue';
import { Button, Form, Input, InputNumber, Modal, Switch, message } from 'ant-design-vue';
import { ExperimentOutlined } from '@ant-design/icons-vue';
import type { FormInstance } from 'ant-design-vue';
import type { LLMConfig, LLMConfigCreate } from '../../types';
import * as api from '../../services/api';

const props = defineProps<{
  open: boolean;
  config?: LLMConfig | null;
}>();

const emit = defineEmits<{
  (e: 'cancel'): void;
  (e: 'saved', config: LLMConfig): void;
}>();

const form = reactive<Partial<LLMConfigCreate>>({
  name: '',
  provider: '',
  api_base_url: '',
  api_key: '',
  model_name: '',
  temperature: 0.7,
  max_tokens: 4096,
  is_default: false,
});

const formRef = ref<FormInstance | null>(null);
const submitting = ref(false);
const testingDraft = ref(false);

watch(
  () => props.open,
  (open) => {
    if (!open) return;
    if (props.config) {
      Object.assign(form, {
        name: props.config.name,
        provider: props.config.provider,
        api_base_url: props.config.api_base_url,
        api_key: '',
        model_name: props.config.model_name,
        temperature: props.config.temperature,
        max_tokens: props.config.max_tokens,
        is_default: props.config.is_default,
      });
    } else {
      Object.assign(form, {
        name: '',
        provider: '',
        api_base_url: '',
        api_key: '',
        model_name: '',
        temperature: 0.7,
        max_tokens: 4096,
        is_default: false,
      });
    }
  }
);

const submit = async () => {
  try {
    await formRef.value?.validate();
    submitting.value = true;
    const saved = props.config
      ? await api.updateLLMConfig(
          props.config.id,
          form.api_key
            ? (form as unknown as LLMConfigCreate)
            : Object.fromEntries(Object.entries(form).filter(([k]) => k !== 'api_key'))
        )
      : await api.createLLMConfig(form as unknown as LLMConfigCreate);
    message.success(props.config ? '更新成功' : '创建成功');
    emit('saved', saved);
    emit('cancel');
  } catch {
    message.error(props.config ? '更新失败' : '创建失败');
  } finally {
    submitting.value = false;
  }
};

const testDraft = async () => {
  try {
    await formRef.value?.validate(['name', 'api_base_url', 'api_key', 'model_name']);
    testingDraft.value = true;
    const payload = {
      provider: form.provider || 'openai',
      temperature: form.temperature ?? 0.01,
      max_tokens: form.max_tokens ?? 1024,
      is_default: form.is_default ?? false,
      name: form.name,
      api_base_url: form.api_base_url,
      api_key: form.api_key,
      model_name: form.model_name,
    };
    const result = await api.testLLMConfigDraft(payload);
    if (result.success) {
      Modal.success({
        title: '测试成功',
        content: () =>
          h('div', null, [
            h('div', null, `延迟：${result.latency_ms ? `${result.latency_ms}ms` : '-'}`),
            result.sample_output
              ? h(
                  'pre',
                  { style: { marginTop: 12, maxHeight: 220, overflow: 'auto', whiteSpace: 'pre-wrap' } },
                  result.sample_output
                )
              : null,
          ]),
      });
    } else {
      message.error(`连接测试失败: ${result.message}`);
    }
  } catch {
    message.error('请先补全必填配置后再测试');
  } finally {
    testingDraft.value = false;
  }
};
</script>

<template>
  <Modal
    :title="props.config ? '编辑 LLM 配置' : '新增 LLM 配置'"
    :open="props.open"
    :width="560"
    :destroy-on-close="true"
    @cancel="emit('cancel')"
  >
    <template #footer>
      <Button :loading="testingDraft" @click="testDraft">
        <template #icon><ExperimentOutlined /></template>
        测试当前配置
      </Button>
      <Button @click="emit('cancel')">取消</Button>
      <Button type="primary" :loading="submitting" @click="submit">
        {{ props.config ? '保存' : '创建' }}
      </Button>
    </template>
    <Form ref="formRef" :model="form" layout="vertical" style="margin-top: 16px">
      <Form.Item name="name" label="配置名称" :rules="[{ required: true, message: '请输入名称' }]">
        <Input v-model:value="form.name" placeholder="例如: GPT-4o 生产环境" />
      </Form.Item>
      <Form.Item name="provider" label="提供商">
        <Input v-model:value="form.provider" placeholder="例如: openai, anthropic, minimax" />
      </Form.Item>
      <Form.Item name="api_base_url" label="API 地址" :rules="[{ required: true, message: '请输入 API 地址' }]">
        <Input v-model:value="form.api_base_url" placeholder="https://api.openai.com/v1" />
      </Form.Item>
      <Form.Item
        name="api_key"
        :label="props.config ? 'API Key（留空则不修改）' : 'API Key'"
        :rules="props.config ? [] : [{ required: true, message: '请输入 API Key' }]"
      >
        <Input.Password
          v-model:value="form.api_key"
          :placeholder="props.config ? '留空保持不变' : 'sk-...'"
        />
      </Form.Item>
      <Form.Item name="model_name" label="模型名称" :rules="[{ required: true, message: '请输入模型名称' }]">
        <Input v-model:value="form.model_name" placeholder="例如: gpt-4o" />
      </Form.Item>
      <Form.Item label="温度 (Temperature)">
        <InputNumber v-model:value="form.temperature" :min="0" :max="2" :step="0.1" style="width: 100%" />
      </Form.Item>
      <Form.Item label="最大 Token 数">
        <InputNumber v-model:value="form.max_tokens" :min="1" :max="128000" :step="256" style="width: 100%" />
      </Form.Item>
      <Form.Item label="设为默认">
        <Switch v-model:checked="form.is_default" />
      </Form.Item>
    </Form>
  </Modal>
</template>
