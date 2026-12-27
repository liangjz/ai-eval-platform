<script setup lang="ts">
import { h, reactive, ref, watch } from 'vue';
import {
  Alert, Button, Col, Descriptions, Divider, Form, Input, Modal, Row, Select, Space, Typography, message,
} from 'ant-design-vue';
import { ExperimentOutlined } from '@ant-design/icons-vue';
import type { EndpointTarget } from '../../types';
import type { FormInstance } from 'ant-design-vue';
import * as api from '../../services/api';

const DEFAULT_TEST_INPUT = '请用三句话介绍一下 DeepSeek，并说明它适合做哪些 AI 应用测试。';
const DEFAULT_BODY = JSON.stringify(
  {
    model: 'deepseek-chat',
    messages: [{ role: 'user', content: '{{user_input}}' }],
    temperature: 0.2,
    stream: false,
  },
  null,
  2,
);

const defaultMapping = {
  response_path: 'choices.0.message.content',
  retrieved_contexts_path: '',
  retrieved_context_ids_path: '',
  tool_calls_path: '',
};

const props = defineProps<{
  open: boolean;
  target?: EndpointTarget | null;
}>();

const emit = defineEmits<{
  (e: 'cancel'): void;
  (e: 'saved', target: EndpointTarget): void;
}>();

const form = reactive<Record<string, any>>({});
const formRef = ref<FormInstance | null>(null);
const submitting = ref(false);
const testing = ref(false);

watch(
  () => props.open,
  (open) => {
    if (!open) return;
    if (props.target) {
      Object.assign(form, {
        ...props.target,
        authorization: '',
        response_mapping: { ...defaultMapping, ...(props.target.response_mapping || {}) },
      });
    } else {
      Object.keys(form).forEach((k) => delete form[k]);
      Object.assign(form, {
        name: 'DeepSeek Chat',
        endpoint_url: 'https://api.deepseek.com/v1/chat/completions',
        transport_mode: 'json',
        authorization: 'Bearer xxx',
        extra_headers: '{}',
        request_body_template: DEFAULT_BODY,
        response_mapping: { ...defaultMapping },
        default_test_input: DEFAULT_TEST_INPUT,
      });
    }
  }
);

const BRACE_USER_INPUT = '{{user_input}}';
const BRACE_ROW_DATA = '{{row_data.xxx}}';

const validateJsonText = (_: unknown, value?: string) => {
  if (!value?.trim()) return Promise.resolve();
  try {
    JSON.parse(value);
    return Promise.resolve();
  } catch {
    return Promise.reject(new Error('请输入合法 JSON 对象'));
  }
};

const renderJsonText = (value: string) =>
  h('pre', { class: 'result-json-block' }, typeof value === 'string' ? value : JSON.stringify(value ?? {}, null, 2));

const submit = async () => {
  try {
    await formRef.value?.validate();
    submitting.value = true;
    const payload: Record<string, any> = { ...form, response_mapping: form.response_mapping || {} };
    if (props.target && !String(payload.authorization || '').trim()) {
      delete payload.authorization;
    }
    const saved = props.target
      ? await api.updateEndpointTarget(props.target.id, payload)
      : await api.createEndpointTarget(payload);
    message.success(props.target ? '被测接口已更新' : '被测接口已创建');
    emit('saved', saved);
    emit('cancel');
  } catch (error: any) {
    if (!error?.errorFields) {
      message.error(props.target ? '更新被测接口失败' : '创建被测接口失败');
    }
  } finally {
    submitting.value = false;
  }
};

const testDraft = async () => {
  try {
    testing.value = true;
    const result = await api.testEvaluationEndpoint({
      endpoint_target_id: props.target?.id,
      target_config: {
        endpoint_url: form.endpoint_url,
        transport_mode: form.transport_mode || 'json',
        authorization: form.authorization || '',
        extra_headers: form.extra_headers || '{}',
        request_body_template: form.request_body_template,
      },
      response_mapping: form.response_mapping || {},
      row_data: {
        user_input: form.default_test_input || DEFAULT_TEST_INPUT,
      },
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
            renderJsonText(result.request_body),
            h(Typography.Text, { strong: true }, { default: () => '解析字段' }),
            renderJsonText(result.extracted_fields || {}),
            result.mapping_errors && Object.keys(result.mapping_errors).length > 0
              ? h(Alert, {
                  type: 'warning',
                  showIcon: true,
                  message: '字段映射提示',
                  description: JSON.stringify(result.mapping_errors),
                })
              : null,
          ]),
      });
    } else {
      message.error(`接口试跑失败: ${result.message}`);
    }
  } catch {
    message.error('接口试跑请求失败');
  } finally {
    testing.value = false;
  }
};
</script>

<template>
  <Modal
    :open="props.open"
    :title="props.target ? '编辑被测接口' : '新建被测接口'"
    :width="1120"
    :destroy-on-close="true"
    class="endpoint-target-modal"
    @cancel="emit('cancel')"
  >
    <template #footer>
      <Button :loading="testing" @click="testDraft">
        <template #icon><ExperimentOutlined /></template>
        试跑当前配置
      </Button>
      <Button @click="emit('cancel')">取消</Button>
      <Button type="primary" :loading="submitting" @click="submit">
        {{ props.target ? '保存修改' : '创建接口' }}
      </Button>
    </template>
    <Form ref="formRef" :model="form" layout="vertical" class="endpoint-target-form">
      <div class="eval-form-section-title">
        <Typography.Text strong>接口信息</Typography.Text>
        <Typography.Text type="secondary">用于评测执行页复用，任务创建时会冻结为快照。</Typography.Text>
      </div>
      <Row :gutter="16">
        <Col :span="5">
          <Form.Item
            name="name"
            label="接口名称"
            :rules="[{ required: true, message: '请输入接口名称' }]"
          >
            <Input v-model:value="form.name" placeholder="DeepSeek Chat" />
          </Form.Item>
        </Col>
        <Col :span="11">
          <Form.Item
            name="endpoint_url"
            label="接口地址"
            :rules="[{ required: true, message: '请输入接口地址' }]"
          >
            <Input v-model:value="form.endpoint_url" placeholder="https://api.deepseek.com/v1/chat/completions" />
          </Form.Item>
        </Col>
        <Col :span="3">
          <Form.Item
            name="transport_mode"
            label="返回方式"
            :rules="[{ required: true, message: '请选择返回方式' }]"
          >
            <Select v-model:value="form.transport_mode" :options="[{ label: 'JSON', value: 'json' }, { label: 'SSE 流式', value: 'sse' }]" />
          </Form.Item>
        </Col>
        <Col :span="5">
          <Form.Item :label="props.target ? `Authorization（已保存：${props.target.authorization_masked || '空'}）` : 'Authorization'">
            <Input v-model:value="form.authorization" :placeholder="props.target ? '留空则不修改' : 'Bearer sk-...'" />
          </Form.Item>
        </Col>
        <Col :span="24">
          <Form.Item label="说明">
            <Input v-model:value="form.description" placeholder="例如：DeepSeek OpenAI 兼容 Chat Completions 接口" />
          </Form.Item>
        </Col>
      </Row>

      <div class="eval-form-section-title">
        <Typography.Text strong>请求模板</Typography.Text>
        <Typography.Text type="secondary">请求体和 Headers 必须是单个 JSON 对象，可使用 {{ BRACE_USER_INPUT }} 或 {{ BRACE_ROW_DATA }}。</Typography.Text>
      </div>
      <Row :gutter="16">
        <Col :span="8">
          <Form.Item name="extra_headers" label="附加 Headers(JSON)" :rules="[{ validator: validateJsonText }]">
            <Input.TextArea v-model:value="form.extra_headers" class="json-textarea" :auto-size="{ minRows: 8, maxRows: 14 }" placeholder='{\n  "X-App-Id": "demo"\n}' />
          </Form.Item>
        </Col>
        <Col :span="10">
          <Form.Item
            name="request_body_template"
            label="请求体模板(JSON)"
            :rules="[
              { required: true, message: '请填写请求体模板' },
              { validator: validateJsonText },
            ]"
          >
            <Input.TextArea v-model:value="form.request_body_template" class="json-textarea" :auto-size="{ minRows: 8, maxRows: 14 }" />
          </Form.Item>
        </Col>
        <Col :span="6">
          <Form.Item label="默认试跑输入">
            <Input.TextArea v-model:value="form.default_test_input" :auto-size="{ minRows: 8, maxRows: 14 }" placeholder="输入一条用于连通性测试的问题" />
          </Form.Item>
        </Col>
      </Row>

      <Divider orientation="left" style="margin: 4px 0 16px">响应字段映射</Divider>
      <Row :gutter="16">
        <Col :span="6">
          <Form.Item label="回答字段">
            <Input v-model:value="form.response_mapping.response_path" placeholder="choices.0.message.content" />
          </Form.Item>
        </Col>
        <Col :span="6">
          <Form.Item label="上下文字段">
            <Input v-model:value="form.response_mapping.retrieved_contexts_path" placeholder="data.contexts" />
          </Form.Item>
        </Col>
        <Col :span="6">
          <Form.Item label="检索ID字段">
            <Input v-model:value="form.response_mapping.retrieved_context_ids_path" placeholder="data.context_ids" />
          </Form.Item>
        </Col>
        <Col :span="6">
          <Form.Item label="工具调用字段">
            <Input v-model:value="form.response_mapping.tool_calls_path" placeholder="trace.tool_calls" />
          </Form.Item>
        </Col>
      </Row>
      <Alert
        type="info"
        show-icon
        message="字段映射使用点路径，数组下标用数字"
        description="例如 OpenAI 兼容接口的回答字段是 choices.0.message.content；httpbin 回显请求体时可以填 json.question。"
      />
    </Form>
  </Modal>
</template>
