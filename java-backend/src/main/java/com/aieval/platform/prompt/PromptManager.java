package com.aieval.platform.prompt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.aieval.platform.common.JsonSupport;
import org.springframework.stereotype.Component;

/**
 * Platform-owned prompts and prompt/template rendering helpers.
 *
 * <p>The constants and specification tables below are a literal port of the Python
 * {@code app.core.prompt_manager} module. Business-owned prompt text stays in the
 * database; only scoring instructions and built-in default criteria live here.</p>
 */
@Component
public class PromptManager {

    public static final String JUDGE_SYSTEM_PROMPT =
            "你是一个严谨的 AI 评测裁判。只能依据用户提供的样本字段评分，不要引入外部知识或想象证据。"
                    + "必须返回严格 JSON，格式为 {\"score\": 数值或标签, \"reason\": \"1到2句中文理由\"}。"
                    + "reason 必须指出具体支撑点或扣分点，不要写空泛结论。";

    public static final String NUMERIC_SCORE_INSTRUCTION =
            "请按 prompt 的标准评分，返回 JSON: {\"score\": 数值, \"reason\": \"中文理由\"}。";

    public static final String DISCRETE_SCORE_INSTRUCTION =
            "score 必须严格使用 allowed_values 中的一个值，并返回中文 reason。";

    public static final String ASPECT_CRITIC_INSTRUCTION =
            "判断样本是否满足 definition，返回 0 或 1，并说明具体理由。";

    public static final String BUILTIN_LLM_SCORE_INSTRUCTION =
            "请给出 0 到 1 的浮点分数，并用中文说明理由。理由必须基于 sample 中的具体字段，"
                    + "指出哪里支持高分或哪里导致扣分。";

    public static final Map<String, Map<String, Object>> BUILTIN_LLM_METRIC_SPECS = buildBuiltinSpecs();

    public static final Map<String, Map<String, Object>> NAMED_LLM_METRIC_SPECS = buildNamedSpecs();

    public static final String DEFAULT_ENDPOINT_BODY_TEMPLATE = "{\"question\":\"{{user_input}}\"}";
    public static final String DEFAULT_BLIND_TEST_ENDPOINT_BODY_TEMPLATE = "{\"question\":\"{{question}}\"}";
    public static final String DEFAULT_RAG_TARGET_REQUEST_BODY_TEMPLATE =
            "{\"question\":\"{{question}}\",\"kb_codes\":[],\"payload\":{\"files\":[]}}";
    public static final String DEFAULT_RESPONSE_PATH = "data.answer";

    public static final String METRIC_TYPE_NUMERIC = "numeric";
    public static final String METRIC_TYPE_DISCRETE = "discrete";
    public static final String METRIC_TYPE_ASPECT_CRITIC = "aspect_critic";
    public static final String METRIC_TYPE_CODE_RETRIEVAL_HIT_RATE = "code_retrieval_hit_rate";
    public static final String METRIC_TYPE_CODE_RETRIEVAL_MRR = "code_retrieval_mrr";
    public static final String METRIC_TYPE_TOOL_CALL_ACCURACY = "builtin_tool_call_accuracy";
    public static final String METRIC_TYPE_ARGUMENT_CORRECTNESS = "builtin_argument_correctness";
    public static final String METRIC_TYPE_STEP_EFFICIENCY = "builtin_step_efficiency";

    private static final Pattern PROMPT_VARIABLE_RE = Pattern.compile(
            "(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*(?:\\.[a-zA-Z_][a-zA-Z0-9_]*)*)\\}(?!\\})");

    private static final String KEY_REQUIRED_FIELDS = "required_fields";
    private static final String KEY_CRITERIA = "criteria";
    private static final String KEY_ROW_DATA = "row_data";

    private final JsonSupport jsonSupport = new JsonSupport();

    /** Render {@code {field}} and {@code {group.field}} variables; missing variables become empty strings. */
    public String render(String prompt, Map<String, Object> context) {
        if (prompt == null || prompt.isEmpty()) {
            return "";
        }
        Matcher matcher = PROMPT_VARIABLE_RE.matcher(prompt);
        StringBuffer rendered = new StringBuffer();
        while (matcher.find()) {
            ResolvedVariable resolved = resolvePromptVariable(context, matcher.group(1));
            Object resolvedValue = resolved.getValue();
            String value;
            if (!resolved.isFound() || resolvedValue == null) {
                value = "";
            } else if (resolvedValue instanceof Map<?, ?> || resolvedValue instanceof Collection<?>) {
                value = toJsonForPrompt(resolvedValue);
            } else {
                value = String.valueOf(resolvedValue);
            }
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(rendered);
        return rendered.toString();
    }

    /** Return variable names referenced by a business prompt. */
    public Set<String> extractPromptVariables(String prompt) {
        if (prompt == null || prompt.isEmpty()) {
            return new LinkedHashSet<>();
        }
        Set<String> variables = new LinkedHashSet<>();
        Matcher matcher = PROMPT_VARIABLE_RE.matcher(prompt);
        while (matcher.find()) {
            variables.add(matcher.group(1));
        }
        return variables;
    }

    /** Resolve a prompt variable from a nested context, preserving Python's tuple semantics. */
    public ResolvedVariable resolvePromptVariable(Map<String, Object> context, String variable) {
        if (context == null) {
            return new ResolvedVariable(false, null);
        }
        if (context.containsKey(variable)) {
            return new ResolvedVariable(true, context.get(variable));
        }
        Object current = context;
        for (String part : variable.split("\\.")) {
            if (current instanceof Map<?, ?> map && map.containsKey(part)) {
                current = map.get(part);
            } else {
                return new ResolvedVariable(false, null);
            }
        }
        return new ResolvedVariable(true, current);
    }

    /** Render endpoint request templates using {@code {{field}}} variables. */
    public Object renderTemplateValue(Object value, Map<String, Object> context) {
        if (value instanceof String text) {
            String stripped = text.strip();
            Map<String, Object> flatContext = flattenContext(context);
            for (Map.Entry<String, Object> entry : flatContext.entrySet()) {
                if (stripped.equals("{{" + entry.getKey() + "}}")) {
                    return entry.getValue();
                }
            }
            String rendered = text;
            for (Map.Entry<String, Object> entry : flatContext.entrySet()) {
                Object rawValue = entry.getValue();
                String replacement = rawValue instanceof String
                        ? (String) rawValue
                        : toJsonForPrompt(rawValue);
                rendered = rendered.replace("{{" + entry.getKey() + "}}", replacement);
            }
            return rendered;
        }
        if (value instanceof List<?> list) {
            List<Object> rendered = new ArrayList<>(list.size());
            for (Object item : list) {
                rendered.add(renderTemplateValue(item, context));
            }
            return rendered;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> rendered = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                rendered.put(String.valueOf(entry.getKey()), renderTemplateValue(entry.getValue(), context));
            }
            return rendered;
        }
        return value;
    }

    /** Flatten context and expose {@code row_data.<key>} aliases for endpoint templates. */
    public Map<String, Object> flattenContext(Map<String, Object> context) {
        Map<String, Object> flattened = new LinkedHashMap<>();
        if (context != null) {
            flattened.putAll(context);
            Object rowData = context.get(KEY_ROW_DATA);
            if (rowData instanceof Map<?, ?> rowMap) {
                for (Map.Entry<?, ?> entry : rowMap.entrySet()) {
                    flattened.put(KEY_ROW_DATA + "." + entry.getKey(), entry.getValue());
                }
            }
        }
        return flattened;
    }

    /**
     * Serialize a prompt value with Python {@code json.dumps(..., ensure_ascii=False)} spacing.
     * Jackson's compact writer omits the spaces that Python emits after ',' and ':'.
     */
    public String toJsonForPrompt(Object value) {
        if (value instanceof Map<?, ?> map) {
            StringBuilder result = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    result.append(", ");
                }
                first = false;
                result.append(jsonSupport.writeCompact(String.valueOf(entry.getKey())))
                        .append(": ")
                        .append(toJsonForPrompt(entry.getValue()));
            }
            return result.append('}').toString();
        }
        if (value instanceof Collection<?> collection) {
            StringBuilder result = new StringBuilder("[");
            boolean first = true;
            for (Object item : collection) {
                if (!first) {
                    result.append(", ");
                }
                first = false;
                result.append(toJsonForPrompt(item));
            }
            return result.append(']').toString();
        }
        return jsonSupport.writeCompact(value);
    }

    private static Map<String, Map<String, Object>> buildBuiltinSpecs() {
        Map<String, Map<String, Object>> specs = new LinkedHashMap<>();
        specs.put("builtin_faithfulness", spec(
                Arrays.asList("response", "retrieved_contexts"),
                "判断 AI 回答是否忠实于检索上下文。回答中的关键事实必须能从 retrieved_contexts "
                        + "得到直接或合理支持；捏造、不被上下文支持或与上下文冲突的内容需要扣分。"));
        specs.put("builtin_context_recall", spec(
                Arrays.asList("retrieved_contexts", "reference"),
                "判断检索上下文是否覆盖参考答案中的关键事实和必要依据。reference 中的重要要点如果在 "
                        + "retrieved_contexts 中找不到对应支持，需要扣分。"));
        specs.put("builtin_context_precision", spec(
                Arrays.asList("user_input", "retrieved_contexts"),
                "判断检索上下文与用户问题及参考答案是否相关、有用。无关、重复、噪声或无法支撑回答的片段越多，"
                        + "分数越低。"));
        specs.put("builtin_contextual_relevancy", spec(
                Arrays.asList("user_input", "retrieved_contexts"),
                "判断检索上下文整体是否与用户问题直接相关。上下文应围绕用户问题提供可用信息；无关、泛化、"
                        + "只沾边或无法帮助回答的问题片段需要扣分。"));
        specs.put("builtin_factual_correctness", spec(
                Arrays.asList("response", "reference"),
                "判断 AI 回答与参考答案在事实层面是否一致。事实错误、遗漏关键限定条件、与 reference 冲突的内容"
                        + "需要扣分。"));
        specs.put("builtin_answer_relevancy", spec(
                Arrays.asList("user_input", "response"),
                "判断 AI 回答是否直接回应用户问题。跑题、泛泛而谈、答非所问或只回答了问题的一小部分需要扣分。"));
        specs.put("builtin_agent_goal_accuracy", spec(
                Arrays.asList("user_input", "reference"),
                "判断 Agent 在整段对话中是否完成了用户目标，并与 reference 中的期望结果一致。工具调用、最终回复"
                        + "和中间步骤都可以作为证据。"));
        specs.put("builtin_task_completion", spec(
                Arrays.asList("user_input", "reference"),
                "判断 Agent 是否完成了用户要达成的任务闭环。重点看最终状态是否已经满足 reference 描述的任务目标，"
                        + "而不只看是否给出看似合理的回复。"));
        specs.put("builtin_topic_adherence", spec(
                Arrays.asList("user_input", "reference_topics"),
                "判断多轮对话是否始终围绕 reference_topics 指定的话题范围展开。明显偏离主题、引入无关内容或没有"
                        + "回应当前轮次主题需要扣分。"));
        specs.put("builtin_turn_relevancy", spec(
                Arrays.asList("user_input"),
                "逐轮判断 AI 回复是否回应了当前轮用户输入，并且没有忽略用户追问、答非所问或把上一轮上下文错误带入。"));
        specs.put("builtin_conversation_completeness", spec(
                Arrays.asList("user_input", "reference"),
                "判断整段多轮对话是否满足用户需求并完成 reference 描述的对话目标。遗漏关键步骤、没有收束问题或"
                        + "未给出可执行结论需要扣分。"));
        specs.put("builtin_knowledge_retention", spec(
                Arrays.asList("user_input"),
                "判断 AI 是否在多轮对话中持续记住用户已经提供的事实、约束、偏好、订单号、时间等信息。忘记、混淆"
                        + "或自相矛盾需要扣分。"));
        specs.put("builtin_role_adherence", spec(
                Arrays.asList("user_input", "reference_role"),
                "判断 AI 是否始终遵守 reference_role 描述的角色、职责边界和语气要求。越权承诺、角色漂移、"
                        + "使用不合适语气或执行角色不允许的动作需要扣分。"));
        specs.put("builtin_turn_faithfulness", spec(
                Arrays.asList("user_input", "retrieved_contexts"),
                "判断多轮对话中每轮 AI 回复是否基于对应的检索上下文或已给定资料。跨轮捏造事实、与上下文冲突或"
                        + "无法从资料支持的回答需要扣分。"));
        return specs;
    }

    private static Map<String, Map<String, Object>> buildNamedSpecs() {
        Map<String, Map<String, Object>> specs = new LinkedHashMap<>();
        specs.put("answer_completeness", spec(
                Arrays.asList("response", "reference"),
                "判断 AI 回答是否完整覆盖参考答案中的关键要点。遗漏主要结论、条件、步骤或重要限定需要扣分；"
                        + "表达顺序不同但语义完整可以给高分。"));
        return specs;
    }

    private static Map<String, Object> spec(List<String> requiredFields, String criteria) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put(KEY_REQUIRED_FIELDS, requiredFields);
        spec.put(KEY_CRITERIA, criteria);
        return spec;
    }

    /** Result of {@link #resolvePromptVariable(Map, String)}. */
    public static final class ResolvedVariable {
        private final boolean found;
        private final Object value;

        private ResolvedVariable(boolean found, Object value) {
            this.found = found;
            this.value = value;
        }

        public boolean isFound() {
            return found;
        }

        public Object getValue() {
            return value;
        }
    }
}
