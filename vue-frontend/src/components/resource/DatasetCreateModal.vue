<script setup lang="ts">
import { ref, watch } from 'vue';
import { Button, Checkbox, Form, Input, Modal, Radio, Select, Space, message } from 'ant-design-vue';
import type { FormInstance } from 'ant-design-vue';
import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons-vue';
import type { Dataset, FieldDefinition } from '../../types';
import * as api from '../../services/api';

const fieldTypeOptions = [
  { label: 'text', value: 'text' },
  { label: 'number', value: 'number' },
  { label: 'text_list', value: 'text_list' },
  { label: 'conversation', value: 'conversation' },
  { label: 'tool_call_list', value: 'tool_call_list' },
];

const singleTurnDefaults: FieldDefinition[] = [
  { name: 'user_input', type: 'text', required: true, description: '用户输入' },
  { name: 'response', type: 'text', required: true, description: 'LLM 回复' },
  { name: 'reference', type: 'text', required: false, description: '参考答案' },
  { name: 'retrieved_contexts', type: 'text_list', required: false, description: '检索上下文列表' },
];

const multiTurnDefaults: FieldDefinition[] = [
  { name: 'user_input', type: 'conversation', required: true, description: '多轮对话输入' },
  { name: 'reference', type: 'text', required: false, description: '参考答案' },
  { name: 'reference_tool_calls', type: 'tool_call_list', required: false, description: '参考工具调用' },
];

const props = defineProps<{
  open: boolean;
  initialSampleType?: string;
}>();

const emit = defineEmits<{
  (e: 'cancel'): void;
  (e: 'created', dataset: Dataset): void;
}>();

const formRef = ref<FormInstance | null>(null);
const fieldSchema = ref<FieldDefinition[]>([...singleTurnDefaults]);
const submitting = ref(false);
const sampleType = ref(props.initialSampleType || 'single_turn');

watch(
  () => props.open,
  (open) => {
    if (!open) return;
    sampleType.value = props.initialSampleType || 'single_turn';
    fieldSchema.value =
      sampleType.value === 'multi_turn' ? [...multiTurnDefaults] : [...singleTurnDefaults];
    formRef.value?.resetFields();
  }
);

const handleSampleTypeChange = (value: string) => {
  fieldSchema.value =
    value === 'multi_turn' ? [...multiTurnDefaults] : [...singleTurnDefaults];
};

const updateField = (index: number, key: keyof FieldDefinition, value: unknown) => {
  const next = [...fieldSchema.value];
  (next[index] as Record<string, unknown>)[key] = value;
  fieldSchema.value = next;
};

const addField = () => {
  fieldSchema.value = [
    ...fieldSchema.value,
    { name: '', type: 'text', required: false, description: '' },
  ];
};

const removeField = (index: number) => {
  fieldSchema.value = fieldSchema.value.filter((_, i) => i !== index);
};

const submit = async () => {
  try {
    const values = (await formRef.value?.validateFields()) || {};
    const validFields = fieldSchema.value.filter((field) => field.name.trim() !== '');
    if (validFields.length === 0) {
      message.error('请至少定义一个字段');
      return;
    }
    submitting.value = true;
    const created = await api.createDataset({
      name: values.name,
      description: values.description || '',
      sample_type: values.sample_type,
      field_schema: validFields,
    });
    message.success('数据集创建成功');
    emit('created', created);
    emit('cancel');
  } catch (error: any) {
    if (!error?.errorFields) message.error('创建数据集失败');
  } finally {
    submitting.value = false;
  }
};
</script>

<template>
  <Modal
    title="新建数据集"
    :open="props.open"
    :confirm-loading="submitting"
    :width="720"
    :destroy-on-close="true"
    ok-text="创建"
    cancel-text="取消"
    @cancel="emit('cancel')"
    @ok="submit"
  >
    <Form ref="formRef" layout="vertical" :initial-values="{ sample_type: sampleType }">
      <Form.Item name="name" label="数据集名称" :rules="[{ required: true, message: '请输入名称' }]">
        <Input placeholder="例如: RAG 测试数据集" />
      </Form.Item>
      <Form.Item name="description" label="描述">
        <Input.TextArea placeholder="可选描述信息" :rows="2" />
      </Form.Item>
      <Form.Item name="sample_type" label="样本类型" :rules="[{ required: true }]">
        <Radio.Group :value="sampleType" @change="(e: any) => handleSampleTypeChange(e.target.value)">
          <Radio.Button value="single_turn">单轮对话</Radio.Button>
          <Radio.Button value="multi_turn">多轮对话</Radio.Button>
        </Radio.Group>
      </Form.Item>
    </Form>

    <div style="margin-bottom: 8px">字段定义</div>
    <div style="max-height: 300px; overflow-y: auto">
      <Space
        v-for="(field, index) in fieldSchema"
        :key="index"
        style="display: flex; margin-bottom: 8px"
        align="start"
      >
        <Input
          :value="field.name"
          placeholder="字段名"
          style="width: 140px"
          @change="(e: any) => updateField(index, 'name', e.target.value)"
        />
        <Select
          :value="field.type"
          :options="fieldTypeOptions"
          style="width: 140px"
          @change="(value: any) => updateField(index, 'type', value)"
        />
        <Checkbox
          :checked="field.required"
          @change="(e: any) => updateField(index, 'required', e.target.checked)"
        >
          必填
        </Checkbox>
        <Input
          :value="field.description"
          placeholder="描述"
          style="width: 160px"
          @change="(e: any) => updateField(index, 'description', e.target.value)"
        />
        <Button type="text" danger @click="removeField(index)">
          <template #icon><MinusCircleOutlined /></template>
        </Button>
      </Space>
    </div>
    <Button type="dashed" block style="margin-top: 8px" @click="addField">
      <template #icon><PlusOutlined /></template>
      添加字段
    </Button>
  </Modal>
</template>
