package com.aieval.platform.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.engine.EvaluationEngine;
import com.aieval.platform.engine.ScenarioSnapshot;
import com.aieval.platform.integration.EndpointInvoker;
import com.aieval.platform.integration.LlmJudgeClient;
import com.aieval.platform.persistence.DatabaseService;
import com.aieval.platform.prompt.PromptManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Evaluation task and synchronous diagnostic endpoints, ported from
 * {@code backend/app/api/evaluation.py}.
 */
@RestController
@RequestMapping("/api/evaluations")
public class EvaluationController {

    private static final Logger LOGGER = LoggerFactory.getLogger(EvaluationController.class);

    private static final String TASK_TABLE = "eval_tasks";
    private static final String DATASET_TABLE = "datasets";
    private static final String ROW_TABLE = "dataset_rows";
    private static final String SCENARIO_TABLE = "eval_scenarios";
    private static final String LLM_TABLE = "llm_configs";
    private static final String TARGET_TABLE = "endpoint_targets";

    private static final String TASK_NOT_FOUND = "Evaluation task not found";
    private static final String DATASET_NOT_FOUND = "Dataset not found";
    private static final String ROW_NOT_FOUND = "Dataset row not found";
    private static final String SCENARIO_NOT_FOUND = "Scenario not found";
    private static final String LLM_NOT_FOUND = "LLM config not found";
    private static final String TARGET_NOT_FOUND = "Endpoint target not found";

    private static final String MODE_OFFLINE = "offline";
    private static final String MODE_ENDPOINT = "endpoint";
    private static final String SAVE_TASK_ONLY = "task_only";
    private static final String SAVE_WRITE_BACK = "write_back";
    private static final String STATUS_PENDING = "pending";
    private static final String STATUS_CANCELLED = "cancelled";
    private static final String DEFAULT_TRANSPORT_MODE = "json";
    private static final String DEFAULT_EXTRA_HEADERS = "{}";

    private static final int REASON_LIMIT = 800;
    private static final int ERROR_LIMIT = 300;
    private static final int SAMPLE_TEXT_LIMIT = 2400;
    private static final int MAX_SAMPLE_FIELDS = 16;
    private static final int SCALE = 4;
    private static final RoundingMode ROUNDING = RoundingMode.HALF_EVEN;
    private static final double DEFAULT_SUMMARY_PASS_THRESHOLD = 0.7D;

    private static final List<String> IMPORTANT_SAMPLE_FIELDS = Arrays.asList(
            "user_input", "response", "reference", "retrieved_contexts", "reference_contexts",
            "retrieved_context_ids", "reference_context_ids", "reference_tool_calls",
            "reference_topics", "reference_role", "rubrics");

    private static final Set<String> SENSITIVE_FIELD_NAMES = Set.of(
            "authorization", "api_key", "apikey", "api-key", "access_token",
            "refresh_token", "secret", "password");

    private static final Pattern DECIMAL_SCORE_RANGE_RE = Pattern.compile(
            "(?:0\\.\\d+\\s*(?:到|至|~|-)\\s*(?:0\\.\\d+|1(?:\\.0)?))|(?:0\\s*(?:到|至|~|-)\\s*1(?:\\.0)?)");
    private static final Pattern BINARY_SCORE_RE = Pattern.compile(
            "(?:返回|给|打|只能|必须)?\\s*0\\s*(?:或|/|和|、)\\s*1");
    private static final Pattern NUMBER_RE = Pattern.compile("-?\\d+(?:\\.\\d+)?");
    private static final String TRUNCATION_SUFFIX = "...[truncated]";

    private final DatabaseService db;
    private final EvaluationEngine evaluationEngine;
    private final PromptManager promptManager = new PromptManager();
    private final EndpointInvoker endpointInvoker = new EndpointInvoker();
    private final boolean runEvalOnCreate;

    public EvaluationController(DatabaseService db,
                                EvaluationEngine evaluationEngine,
                                @Value("${RUN_EVAL_ON_CREATE:true}") boolean runEvalOnCreate) {
        this.db = db;
        this.evaluationEngine = evaluationEngine;
        this.runEvalOnCreate = runEvalOnCreate;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> task : db.query(
                "SELECT * FROM " + TASK_TABLE + " ORDER BY created_at DESC")) {
            response.add(toEvalTaskResponse(task));
        }
        return response;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.integer("dataset_id");
            check.integer("scenario_id");
            check.integer("llm_config_id");
            check.optionalLiteral("evaluation_mode", "'offline' or 'endpoint'", "offline", "endpoint");
            check.optionalInteger("endpoint_target_id");
            check.optionalDict("target_config");
            check.optionalDict("response_mapping");
            check.optionalLiteral("result_save_mode", "'task_only' or 'write_back'", "task_only", "write_back");
            check.optionalList("metric_overrides");
        });
        String mode = defaultString(payload.get("evaluation_mode"), MODE_OFFLINE);
        EndpointConfig config = snapshotEndpointConfig(payload, mode);
        validateEndpointPayload(mode, config.targetConfig(), defaultString(
                payload.get("result_save_mode"), SAVE_TASK_ONLY));

        long datasetId = ApiSupport.longValue(payload.get("dataset_id"), 0L);
        if (findDataset(datasetId) == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, DATASET_NOT_FOUND);
        }
        Map<String, Object> scenario = db.queryOne(
                "SELECT * FROM " + SCENARIO_TABLE + " WHERE id = ?", payload.get("scenario_id"));
        if (scenario == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, SCENARIO_NOT_FOUND);
        }
        if (db.queryOne("SELECT id FROM " + LLM_TABLE + " WHERE id = ?", payload.get("llm_config_id")) == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, LLM_NOT_FOUND);
        }

        long actualRowCount = db.count(
                "SELECT COUNT(*) FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        Map<String, Object> datasetUpdate = ApiSupport.linkedMap();
        datasetUpdate.put("row_count", actualRowCount);
        db.update(DATASET_TABLE, datasetUpdate, "id = ?", datasetId);

        List<Map<String, Object>> metricOverrides = asMapList(payload.get("metric_overrides"));
        Map<String, Object> snapshot = ScenarioSnapshot.build(scenario, metricOverrides, db);
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("dataset_id", datasetId);
        values.put("scenario_id", payload.get("scenario_id"));
        values.put("llm_config_id", payload.get("llm_config_id"));
        values.put("status", STATUS_PENDING);
        values.put("progress", 0D);
        values.put("total_rows", actualRowCount);
        values.put("completed_rows", 0);
        values.put("error_message", null);
        values.put("started_at", null);
        values.put("finished_at", null);
        values.put("created_at", LocalDateTime.now(ZoneOffset.UTC));
        values.put("summary_scores", null);
        values.put("scenario_snapshot", snapshot);
        values.put("evaluation_mode", mode);
        values.put("endpoint_target_id", payload.get("endpoint_target_id"));
        values.put("target_config", config.targetConfig());
        values.put("response_mapping", config.responseMapping());
        values.put("result_save_mode", defaultString(payload.get("result_save_mode"), SAVE_TASK_ONLY));
        values.put("logs", "");
        long taskId = db.insert(TASK_TABLE, values);

        if (runEvalOnCreate) {
            evaluationEngine.runEvaluation(taskId);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(toEvalTaskResponse(findTask(taskId)));
    }

    @PostMapping("/test-endpoint")
    public Map<String, Object> testEndpoint(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.optionalInteger("endpoint_target_id");
            check.dict("target_config");
            check.optionalDict("response_mapping");
            check.dict("row_data");
        });
        try {
            EndpointConfig config = resolveEndpointTestConfig(payload);
            Map<String, Object> rowData = asMap(payload.get("row_data"));
            Map<String, Object> responsePayload = endpointInvoker.invoke(rowData, config.targetConfig());
            Map<String, Object> extractedResult = endpointInvoker.extractEvalFields(
                    responsePayload, config.responseMapping());
            Map<String, Object> fields = renameAnswerField(extractedResult.get("fields"));
            Map<String, Object> errors = renameAnswerField(extractedResult.get("errors"));
            return endpointTestResponse(true, "接口调用成功", responsePayload, fields, errors);
        } catch (Exception exception) {
            LOGGER.warn("Endpoint evaluation target test failed", exception);
            String message = exception.getMessage() == null ? exception.toString() : exception.getMessage();
            return endpointTestResponse(false, message, null, null, null);
        }
    }

    @PostMapping("/debug")
    public Map<String, Object> debug(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.integer("dataset_id");
            check.integer("scenario_id");
            check.integer("llm_config_id");
            check.optionalLiteral("evaluation_mode", "'offline' or 'endpoint'", "offline", "endpoint");
            check.optionalInteger("endpoint_target_id");
            check.optionalDict("target_config");
            check.optionalDict("response_mapping");
            check.optionalLiteral("result_save_mode", "'task_only' or 'write_back'", "task_only", "write_back");
            check.optionalList("metric_overrides");
            check.optionalInteger("row_id");
        });
        long started = System.currentTimeMillis();
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Object> metricScores = ApiSupport.linkedMap();
        List<Object> judgeTraces = new ArrayList<>();
        Map<String, Object> endpointTrace = null;

        String mode = defaultString(payload.get("evaluation_mode"), MODE_OFFLINE);
        EndpointConfig config = snapshotEndpointConfig(payload, mode);
        validateEndpointPayload(mode, config.targetConfig(), defaultString(
                payload.get("result_save_mode"), SAVE_TASK_ONLY));

        Map<String, Object> dataset = findDataset(ApiSupport.longValue(payload.get("dataset_id"), 0L));
        if (dataset == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, DATASET_NOT_FOUND);
        }
        StringBuilder rowSql = new StringBuilder("SELECT * FROM " + ROW_TABLE + " WHERE dataset_id = ?");
        List<Object> rowArgs = new ArrayList<>();
        rowArgs.add(payload.get("dataset_id"));
        if (payload.get("row_id") != null) {
            rowSql.append(" AND id = ?");
            rowArgs.add(payload.get("row_id"));
        }
        rowSql.append(" ORDER BY row_index ASC LIMIT 1");
        Map<String, Object> datasetRow = db.queryOne(rowSql.toString(), rowArgs.toArray());
        if (datasetRow == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, ROW_NOT_FOUND);
        }
        Map<String, Object> scenario = db.queryOne(
                "SELECT * FROM " + SCENARIO_TABLE + " WHERE id = ?", payload.get("scenario_id"));
        if (scenario == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, SCENARIO_NOT_FOUND);
        }
        Map<String, Object> llmConfig = db.queryOne(
                "SELECT * FROM " + LLM_TABLE + " WHERE id = ?", payload.get("llm_config_id"));
        if (llmConfig == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, LLM_NOT_FOUND);
        }

        Map<String, Object> baseRowData = asMap(datasetRow.get("data"));
        Map<String, Object> rowData = new LinkedHashMap<>(baseRowData);
        rowData.put("_dataset_data", baseRowData);
        if (MODE_ENDPOINT.equals(mode)) {
            try {
                Map<String, Object> responsePayload = endpointInvoker.invoke(
                        baseRowData, config.targetConfig() == null
                                ? ApiSupport.linkedMap() : config.targetConfig());
                Map<String, Object> extractedResult = endpointInvoker.extractEvalFields(
                        responsePayload, config.responseMapping() == null
                                ? ApiSupport.linkedMap() : config.responseMapping());
                Map<String, Object> fields = renameAnswerField(extractedResult.get("fields"));
                Map<String, Object> mappingErrors = renameAnswerField(extractedResult.get("errors"));
                endpointTrace = ApiSupport.linkedMap();
                endpointTrace.put("status", "success");
                endpointTrace.put("status_code", responsePayload.get("status_code"));
                endpointTrace.put("latency_ms", responsePayload.get("latency_ms"));
                endpointTrace.put("request_body", responsePayload.get("request_body"));
                endpointTrace.put("raw_response", responsePayload.get("raw_response"));
                endpointTrace.put("extracted_fields", fields);
                endpointTrace.put("mapping_errors", mappingErrors);
                rowData = new LinkedHashMap<>(baseRowData);
                rowData.putAll(fields);
                rowData.put("_dataset_data", baseRowData);
                rowData.put("_endpoint_trace", endpointTrace);
            } catch (Exception exception) {
                String error = "接口调用失败: " + limit(messageOf(exception), REASON_LIMIT);
                errors.add(error);
                endpointTrace = ApiSupport.linkedMap();
                endpointTrace.put("status", "error");
                endpointTrace.put("error", error);
            }
        }

        Map<String, Object> snapshot = ScenarioSnapshot.build(
                scenario, asMapList(payload.get("metric_overrides")), db);
        if (snapshot.get("metrics") == null || asList(snapshot.get("metrics")).isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Scenario has no metrics");
        }
        List<Map<String, Object>> scenarioMetrics = ScenarioSnapshot.restore(snapshot);
        List<DebugMetric> metrics = new ArrayList<>();
        for (Map<String, Object> hydrated : scenarioMetrics) {
            try {
                metrics.add(buildDebugMetric(hydrated));
            } catch (Exception exception) {
                errors.add("指标 [" + str(hydrated.get("display_name")) + "] 构建失败: "
                        + limit(messageOf(exception), ERROR_LIMIT));
            }
        }
        if (metrics.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "No metrics could be built");
        }

        Set<String> requiredFields = new TreeSet<>();
        for (DebugMetric metric : metrics) {
            requiredFields.addAll(metric.requiredFields());
        }
        List<String> missingFields = missingRequiredFields(rowData, new ArrayList<>(requiredFields));
        if (!missingFields.isEmpty()) {
            warnings.add("字段缺失可能导致无法完整评分: " + String.join(", ", missingFields));
        }

        LlmJudgeClient judge = new LlmJudgeClient(llmConfig);
        for (DebugMetric metric : metrics) {
            List<String> metricWarnings = diagnoseMetricPrompt(metric, rowData, mode);
            warnings.addAll(metricWarnings);
            Map<String, Object> trace = ApiSupport.linkedMap();
            trace.put("metric_name", metric.name());
            trace.put("metric_display_name", metric.displayName());
            trace.put("metric_type", metric.metricType());
            trace.put("prompt_messages", null);
            trace.put("judge_raw_response", null);
            trace.put("warnings", metricWarnings);
            trace.put("error", null);
            try {
                ScoreResult score = scoreMetric(metric, rowData, judge);
                Object value = score.value();
                if (value instanceof Number number) {
                    value = round4(number.doubleValue());
                }
                Map<String, Object> parsed = ApiSupport.linkedMap();
                parsed.put("score", value);
                parsed.put("reason", limit(score.reason() == null ? "" : score.reason(), REASON_LIMIT));
                metricScores.put(metric.name(), parsed);
            } catch (Exception exception) {
                String error = limit(messageOf(exception), REASON_LIMIT);
                Map<String, Object> parsed = ApiSupport.linkedMap();
                parsed.put("score", null);
                parsed.put("reason", error);
                metricScores.put(metric.name(), parsed);
                trace.put("error", error);
                errors.add("指标 [" + metric.name() + "] 评分失败: " + error);
            } finally {
                trace.put("prompt_messages", judge.getLastMessages());
                trace.put("judge_raw_response", judge.getLastRawResponse());
                trace.put("parsed_result", metricScores.get(metric.name()));
                judgeTraces.add(trace);
            }
        }

        boolean isPass = determinePass(metricScores, metrics);
        int executionTimeMs = (int) (System.currentTimeMillis() - started);
        boolean allScored = metricScores.values().stream()
                .allMatch(item -> asMap(item).get("score") != null);
        boolean success = allScored && errors.isEmpty() && warnings.isEmpty();

        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("success", success);
        response.put("message", errors.isEmpty() && warnings.isEmpty()
                ? "调试完成" : "调试完成，但存在错误或风险");
        response.put("dataset_row", toDatasetRowResponse(datasetRow));
        response.put("row_data", publicRowData(rowData));
        response.put("endpoint_trace", endpointTrace);
        response.put("metric_scores", metricScores);
        response.put("judge_traces", judgeTraces);
        response.put("is_pass", isPass);
        response.put("execution_time_ms", executionTimeMs);
        response.put("warnings", warnings);
        response.put("errors", errors);
        return response;
    }

    @GetMapping("/{taskId}")
    public Map<String, Object> get(@PathVariable("taskId") long taskId) {
        return toEvalTaskResponse(findTask(taskId));
    }

    @GetMapping("/{taskId}/logs")
    public Map<String, Object> logs(@PathVariable("taskId") long taskId) {
        Map<String, Object> task = findTask(taskId);
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("task_id", taskId);
        response.put("status", task.get("status"));
        response.put("progress", nullToZero(task.get("progress")));
        response.put("total_rows", nullToZero(task.get("total_rows")));
        response.put("completed_rows", nullToZero(task.get("completed_rows")));
        response.put("logs", task.get("logs") == null ? "" : task.get("logs"));
        return response;
    }

    @PostMapping("/{taskId}/cancel")
    public Map<String, Object> cancel(@PathVariable("taskId") long taskId) {
        findTask(taskId);
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("status", STATUS_CANCELLED);
        db.update(TASK_TABLE, values, "id = ?", taskId);
        return toEvalTaskResponse(findTask(taskId));
    }

    private Map<String, Object> findTask(long taskId) {
        Map<String, Object> task = db.queryOne("SELECT * FROM " + TASK_TABLE + " WHERE id = ?", taskId);
        if (task == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, TASK_NOT_FOUND);
        }
        return task;
    }

    private Map<String, Object> findDataset(long datasetId) {
        return db.queryOne("SELECT * FROM " + DATASET_TABLE + " WHERE id = ?", datasetId);
    }

    private EndpointConfig snapshotEndpointConfig(Map<String, Object> payload, String mode) {
        Map<String, Object> targetConfig = payload.get("target_config") instanceof Map<?, ?>
                ? asMap(payload.get("target_config")) : null;
        Map<String, Object> responseMapping = payload.get("response_mapping") instanceof Map<?, ?>
                ? asMap(payload.get("response_mapping")) : null;
        if (!MODE_ENDPOINT.equals(mode) || payload.get("endpoint_target_id") == null) {
            return new EndpointConfig(targetConfig, responseMapping);
        }
        Map<String, Object> target = db.queryOne(
                "SELECT * FROM " + TARGET_TABLE + " WHERE id = ?", payload.get("endpoint_target_id"));
        if (target == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, TARGET_NOT_FOUND);
        }
        Map<String, Object> frozen = ApiSupport.linkedMap();
        frozen.put("endpoint_url", target.get("endpoint_url"));
        frozen.put("transport_mode", defaultString(target.get("transport_mode"), DEFAULT_TRANSPORT_MODE));
        frozen.put("authorization", target.get("authorization") == null ? "" : target.get("authorization"));
        frozen.put("extra_headers", defaultString(target.get("extra_headers"), DEFAULT_EXTRA_HEADERS));
        frozen.put("request_body_template", target.get("request_body_template") == null
                ? "" : target.get("request_body_template"));
        return new EndpointConfig(frozen, asMap(target.get("response_mapping")));
    }

    private EndpointConfig resolveEndpointTestConfig(Map<String, Object> payload) {
        Map<String, Object> targetConfig = new LinkedHashMap<>(asMap(payload.get("target_config")));
        Map<String, Object> responseMapping = asMap(payload.get("response_mapping"));
        if (payload.get("endpoint_target_id") == null) {
            return new EndpointConfig(targetConfig, responseMapping);
        }
        Map<String, Object> target = db.queryOne(
                "SELECT * FROM " + TARGET_TABLE + " WHERE id = ?", payload.get("endpoint_target_id"));
        if (target == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, TARGET_NOT_FOUND);
        }
        Map<String, Object> stored = ApiSupport.linkedMap();
        stored.put("endpoint_url", target.get("endpoint_url"));
        stored.put("transport_mode", defaultString(target.get("transport_mode"), DEFAULT_TRANSPORT_MODE));
        stored.put("authorization", target.get("authorization") == null ? "" : target.get("authorization"));
        stored.put("extra_headers", defaultString(target.get("extra_headers"), DEFAULT_EXTRA_HEADERS));
        stored.put("request_body_template", target.get("request_body_template") == null
                ? "" : target.get("request_body_template"));
        for (Map.Entry<String, Object> entry : targetConfig.entrySet()) {
            if (entry.getValue() != null) {
                stored.put(entry.getKey(), entry.getValue());
            }
        }
        if (str(targetConfig.get("authorization")).strip().isEmpty()) {
            stored.put("authorization", target.get("authorization") == null ? "" : target.get("authorization"));
        }
        return new EndpointConfig(stored,
                responseMapping.isEmpty() ? asMap(target.get("response_mapping")) : responseMapping);
    }

    private void validateEndpointPayload(String mode, Map<String, Object> targetConfig, String saveMode) {
        if (!MODE_ENDPOINT.equals(mode)) {
            return;
        }
        Map<String, Object> config = targetConfig == null ? ApiSupport.linkedMap() : targetConfig;
        if (str(config.get("endpoint_url")).strip().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "接口实时评测必须配置 endpoint_url");
        }
        String transportMode = defaultString(config.get("transport_mode"), DEFAULT_TRANSPORT_MODE);
        if (!"json".equals(transportMode) && !"sse".equals(transportMode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "transport_mode 仅支持 json 或 sse");
        }
        if (!SAVE_TASK_ONLY.equals(saveMode) && !SAVE_WRITE_BACK.equals(saveMode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "result_save_mode 不合法");
        }
    }

    private Map<String, Object> endpointTestResponse(boolean success, String message,
                                                     Map<String, Object> responsePayload,
                                                     Map<String, Object> fields,
                                                     Map<String, Object> mappingErrors) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("success", success);
        response.put("message", message);
        response.put("request_body", responsePayload == null ? null : responsePayload.get("request_body"));
        response.put("status_code", responsePayload == null ? null : responsePayload.get("status_code"));
        response.put("latency_ms", responsePayload == null ? null : responsePayload.get("latency_ms"));
        response.put("raw_response", responsePayload == null ? null : responsePayload.get("raw_response"));
        response.put("extracted_fields", fields);
        response.put("mapping_errors", mappingErrors);
        return response;
    }

    private Map<String, Object> renameAnswerField(Object raw) {
        Map<String, Object> source = asMap(raw);
        Map<String, Object> renamed = ApiSupport.linkedMap();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            String key = "answer".equals(entry.getKey()) ? "response" : entry.getKey();
            renamed.put(key, entry.getValue());
        }
        return renamed;
    }

    private Map<String, Object> toEvalTaskResponse(Map<String, Object> task) {
        Map<String, Object> item = ApiSupport.linkedMap();
        item.put("id", task.get("id"));
        item.put("name", task.get("name"));
        item.put("dataset_id", task.get("dataset_id"));
        item.put("scenario_id", task.get("scenario_id"));
        item.put("llm_config_id", task.get("llm_config_id"));
        item.put("status", task.get("status"));
        item.put("progress", nullToZero(task.get("progress")));
        item.put("total_rows", task.get("total_rows"));
        item.put("completed_rows", nullToZero(task.get("completed_rows")));
        item.put("summary_scores", task.get("summary_scores"));
        item.put("error_message", task.get("error_message"));
        item.put("started_at", task.get("started_at"));
        item.put("finished_at", task.get("finished_at"));
        item.put("created_at", task.get("created_at"));
        item.put("scenario_snapshot", task.get("scenario_snapshot"));
        item.put("evaluation_mode", task.get("evaluation_mode") == null
                ? MODE_OFFLINE : task.get("evaluation_mode"));
        item.put("endpoint_target_id", task.get("endpoint_target_id"));
        item.put("target_config", redactSensitiveMapping(task.get("target_config")));
        item.put("response_mapping", task.get("response_mapping"));
        item.put("result_save_mode", task.get("result_save_mode") == null
                ? SAVE_TASK_ONLY : task.get("result_save_mode"));

        Map<String, Object> dataset = db.queryOne(
                "SELECT id, name, sample_type, row_count FROM " + DATASET_TABLE + " WHERE id = ?",
                task.get("dataset_id"));
        Map<String, Object> datasetBrief = null;
        if (dataset != null) {
            datasetBrief = ApiSupport.linkedMap();
            datasetBrief.put("id", dataset.get("id"));
            datasetBrief.put("name", dataset.get("name"));
            datasetBrief.put("sample_type", dataset.get("sample_type"));
            datasetBrief.put("row_count", dataset.get("row_count"));
        }
        Map<String, Object> scenario = db.queryOne(
                "SELECT id, name, scene_type FROM " + SCENARIO_TABLE + " WHERE id = ?", task.get("scenario_id"));
        Map<String, Object> scenarioBrief = null;
        if (scenario != null) {
            scenarioBrief = ApiSupport.linkedMap();
            scenarioBrief.put("id", scenario.get("id"));
            scenarioBrief.put("name", scenario.get("name"));
            scenarioBrief.put("scene_type", scenario.get("scene_type"));
        }
        Map<String, Object> llmConfig = db.queryOne(
                "SELECT id, name, model_name FROM " + LLM_TABLE + " WHERE id = ?", task.get("llm_config_id"));
        Map<String, Object> llmBrief = null;
        if (llmConfig != null) {
            llmBrief = ApiSupport.linkedMap();
            llmBrief.put("id", llmConfig.get("id"));
            llmBrief.put("name", llmConfig.get("name"));
            llmBrief.put("model_name", llmConfig.get("model_name"));
        }
        item.put("dataset", datasetBrief);
        item.put("scenario", scenarioBrief);
        item.put("llm_config", llmBrief);
        return item;
    }

    private Map<String, Object> toDatasetRowResponse(Map<String, Object> row) {
        Map<String, Object> item = ApiSupport.linkedMap();
        item.put("id", row.get("id"));
        item.put("dataset_id", row.get("dataset_id"));
        item.put("row_index", row.get("row_index"));
        item.put("data", row.get("data"));
        item.put("created_at", row.get("created_at"));
        return item;
    }

    private static Object redactSensitiveMapping(Object value) {
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            for (Object item : list) {
                result.add(redactSensitiveMapping(item));
            }
            return result;
        }
        if (!(value instanceof Map<?, ?> map)) {
            return value;
        }
        Map<String, Object> result = ApiSupport.linkedMap();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String normalized = key.toLowerCase(Locale.ROOT).replace("-", "_");
            if (SENSITIVE_FIELD_NAMES.contains(normalized)) {
                result.put(key, null);
                String masked = ApiSupport.maskSecret(entry.getValue());
                if (!masked.isEmpty()) {
                    result.put(key + "_masked", masked);
                }
                continue;
            }
            result.put(key, redactSensitiveMapping(entry.getValue()));
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Debug metric construction and scoring
    // ------------------------------------------------------------------

    private DebugMetric buildDebugMetric(Map<String, Object> hydrated) {
        String name = str(hydrated.get("name"));
        String displayName = str(firstTruthy(hydrated.get("display_name"), name, "Unknown Metric"));
        String metricType = str(hydrated.get("metric_type"));
        Map<String, Object> config = asMap(hydrated.get("config"));
        Map<String, Object> spec = PromptManager.NAMED_LLM_METRIC_SPECS.get(name);
        if (spec == null) {
            spec = PromptManager.BUILTIN_LLM_METRIC_SPECS.get(metricType);
        }
        String promptOverride = str(hydrated.get("prompt_override")).strip();
        if (spec != null) {
            List<String> required = stringList(firstTruthy(config.get("required_fields"),
                    spec.get("required_fields")));
            String criteria = promptOverride.isEmpty() ? str(spec.get("criteria")) : promptOverride;
            return new DebugMetric(name, displayName, metricType, config, hydrated,
                    "builtin", required, criteria);
        }
        if (PromptManager.METRIC_TYPE_CODE_RETRIEVAL_HIT_RATE.equals(metricType)
                || PromptManager.METRIC_TYPE_CODE_RETRIEVAL_MRR.equals(metricType)
                || PromptManager.METRIC_TYPE_TOOL_CALL_ACCURACY.equals(metricType)
                || PromptManager.METRIC_TYPE_ARGUMENT_CORRECTNESS.equals(metricType)
                || PromptManager.METRIC_TYPE_STEP_EFFICIENCY.equals(metricType)) {
            return new DebugMetric(name, displayName, metricType, config, hydrated,
                    "simple", Collections.emptyList(), "");
        }
        if (PromptManager.METRIC_TYPE_NUMERIC.equals(metricType)
                || PromptManager.METRIC_TYPE_DISCRETE.equals(metricType)
                || PromptManager.METRIC_TYPE_ASPECT_CRITIC.equals(metricType)) {
            String template = promptOverride.isEmpty()
                    ? str(firstTruthy(config.get("prompt"), config.get("definition"),
                            config.get("description"))) : promptOverride;
            return new DebugMetric(name, displayName, metricType, config, hydrated,
                    "prompt", Collections.emptyList(), template);
        }
        throw new IllegalArgumentException("Unknown metric_type: '" + metricType + "'");
    }

    private ScoreResult scoreMetric(DebugMetric metric, Map<String, Object> rowData, LlmJudgeClient judge) {
        return switch (metric.kind()) {
            case "builtin" -> scoreBuiltinMetric(metric, rowData, judge);
            case "prompt" -> scorePromptMetric(metric, rowData, judge);
            case "simple" -> scoreSimpleMetric(metric, rowData);
            default -> throw new IllegalStateException("Unsupported debug metric kind: " + metric.kind());
        };
    }

    private ScoreResult scoreBuiltinMetric(DebugMetric metric, Map<String, Object> rowData,
                                           LlmJudgeClient judge) {
        List<String> missing = missingRequiredFields(rowData, metric.requiredFields());
        if (!missing.isEmpty()) {
            return new ScoreResult(null, "缺少必需字段: " + String.join(", ", missing) + "。");
        }
        Map<String, Object> context = buildTemplateContext(rowData, metric);
        String criteria = promptManager.render(metric.template(), context);
        Map<String, Object> metricPayload = ApiSupport.linkedMap();
        metricPayload.put("name", metric.name());
        metricPayload.put("display_name", metric.displayName());
        metricPayload.put("score_range", "0 到 1，1 表示完全满足指标，0 表示完全不满足");
        metricPayload.put("criteria", criteria);
        metricPayload.put("description", metric.config().get("description"));
        metricPayload.put("required_fields", metric.requiredFields());
        Map<String, Object> payload = ApiSupport.linkedMap();
        payload.put("metric", metricPayload);
        payload.put("sample", samplePayload(rowData, Collections.emptySet()));
        payload.put("instruction", PromptManager.BUILTIN_LLM_SCORE_INSTRUCTION);
        Map<String, Object> result = judge.judgeJson(payload);
        Double score = coerceFloat(result.get("score"));
        String reason = cleanReason(result.get("reason"));
        if (score == null) {
            throw new IllegalStateException("Judge did not return a numeric score for " + metric.name());
        }
        if (reason.isEmpty()) {
            throw new IllegalStateException("Judge did not return a reason for " + metric.name());
        }
        return new ScoreResult(round4(clamp(score, 0D, 1D)), reason);
    }

    private ScoreResult scorePromptMetric(DebugMetric metric, Map<String, Object> rowData,
                                          LlmJudgeClient judge) {
        String type = metric.metricType();
        Map<String, Object> config = metric.config();
        Set<String> referenced = promptManager.extractPromptVariables(metric.template());
        Map<String, Object> context = buildTemplateContext(rowData, metric);
        String prompt = promptManager.render(metric.template(), context);
        Set<String> excluded = excludedSampleFields(referenced);
        Map<String, Object> sample = samplePayload(rowData, excluded);
        Map<String, Object> metricPayload = ApiSupport.linkedMap();
        metricPayload.put("name", metric.name());
        metricPayload.put("display_name", metric.displayName());

        if (PromptManager.METRIC_TYPE_NUMERIC.equals(type)) {
            List<Object> range = asList(firstTruthy(config.get("allowed_values"), Arrays.asList(0D, 1D)));
            double lower = range.size() >= 2 ? toDouble(range.get(0)) : 0D;
            double upper = range.size() >= 2 ? toDouble(range.get(1)) : 1D;
            metricPayload.put("score_range", lower + " 到 " + upper);
            metricPayload.put("criteria", firstTruthy(config.get("description"), prompt));
            Map<String, Object> payload = ApiSupport.linkedMap();
            payload.put("metric", metricPayload);
            payload.put("prompt", prompt);
            payload.put("sample", sample);
            payload.put("instruction", PromptManager.NUMERIC_SCORE_INSTRUCTION);
            Map<String, Object> result = judge.judgeJson(payload);
            Double score = coerceFloat(result.get("score"));
            String reason = cleanReason(result.get("reason"));
            if (score == null) {
                throw new IllegalStateException("Judge did not return a numeric score for " + metric.name());
            }
            if (reason.isEmpty()) {
                throw new IllegalStateException("Judge did not return a reason for " + metric.name());
            }
            return new ScoreResult(round4(clamp(score, lower, upper)), reason);
        }
        if (PromptManager.METRIC_TYPE_DISCRETE.equals(type)) {
            List<String> allowed = stringList(firstTruthy(config.get("allowed_values"),
                    Arrays.asList("pass", "fail")));
            metricPayload.put("allowed_values", allowed);
            metricPayload.put("criteria", firstTruthy(config.get("description"), prompt));
            Map<String, Object> payload = ApiSupport.linkedMap();
            payload.put("metric", metricPayload);
            payload.put("prompt", prompt);
            payload.put("sample", sample);
            payload.put("instruction", PromptManager.DISCRETE_SCORE_INSTRUCTION);
            Map<String, Object> result = judge.judgeJson(payload);
            String score = result.get("score") == null ? "" : str(result.get("score")).strip();
            if (!allowed.contains(score)) {
                score = matchAllowedValue(score, allowed);
            }
            String reason = cleanReason(result.get("reason"));
            if (score.isEmpty()) {
                throw new IllegalStateException("Judge did not return an allowed value for " + metric.name());
            }
            if (reason.isEmpty()) {
                throw new IllegalStateException("Judge did not return a reason for " + metric.name());
            }
            return new ScoreResult(score, reason);
        }
        metricPayload.put("score_range", "0 或 1，1 表示样本满足 definition，0 表示不满足");
        metricPayload.put("definition", prompt);
        metricPayload.put("description", config.get("description"));
        Map<String, Object> payload = ApiSupport.linkedMap();
        payload.put("metric", metricPayload);
        payload.put("sample", sample);
        payload.put("instruction", PromptManager.ASPECT_CRITIC_INSTRUCTION);
        Map<String, Object> result = judge.judgeJson(payload);
        Double score = coerceFloat(result.get("score"));
        String reason = cleanReason(result.get("reason"));
        if (score == null) {
            throw new IllegalStateException("Judge did not return a numeric score for " + metric.name());
        }
        if (reason.isEmpty()) {
            throw new IllegalStateException("Judge did not return a reason for " + metric.name());
        }
        return new ScoreResult(score >= 0.5D ? 1D : 0D, reason);
    }

    private ScoreResult scoreSimpleMetric(DebugMetric metric, Map<String, Object> rowData) {
        String type = metric.metricType();
        if (PromptManager.METRIC_TYPE_CODE_RETRIEVAL_HIT_RATE.equals(type)) {
            int k = ApiSupport.intValue(metric.config().get("k"), 5);
            List<Object> retrieved = new ArrayList<>(asList(rowData.get("retrieved_context_ids")));
            if (retrieved.size() > k) {
                retrieved = new ArrayList<>(retrieved.subList(0, k));
            }
            Set<Object> expected = new LinkedHashSet<>(asList(rowData.get("reference_context_ids")));
            if (expected.isEmpty()) {
                return new ScoreResult(null, "缺少 reference_context_ids，无法计算 HitRate@K。");
            }
            boolean hit = retrieved.stream().anyMatch(expected::contains);
            return new ScoreResult(hit ? 1D : 0D, "HitRate@" + k + ": top-" + k + " 检索 ID 为 "
                    + pythonRepr(retrieved) + "，标准 ID 为 " + pythonRepr(new TreeSet<>(stringSet(expected))) + "。");
        }
        if (PromptManager.METRIC_TYPE_CODE_RETRIEVAL_MRR.equals(type)) {
            List<Object> retrieved = asList(rowData.get("retrieved_context_ids"));
            Set<Object> expected = new LinkedHashSet<>(asList(rowData.get("reference_context_ids")));
            if (expected.isEmpty()) {
                return new ScoreResult(null, "缺少 reference_context_ids，无法计算 MRR。");
            }
            for (int index = 0; index < retrieved.size(); index++) {
                if (expected.contains(retrieved.get(index))) {
                    return new ScoreResult(round4(1D / (index + 1)), "第一个命中的标准文档 ID 为 "
                            + pythonRepr(retrieved.get(index)) + "，位于第 " + (index + 1) + " 位。");
                }
            }
            return new ScoreResult(0D, "retrieved_context_ids 中没有命中任何标准文档 ID。");
        }
        List<Map<String, Object>> expected = asMapList(rowData.get("reference_tool_calls"));
        List<Map<String, Object>> actual = extractActualToolCalls(rowData.get("user_input"));
        if (expected.isEmpty()) {
            String label = PromptManager.METRIC_TYPE_TOOL_CALL_ACCURACY.equals(type) ? "工具调用准确度"
                    : PromptManager.METRIC_TYPE_ARGUMENT_CORRECTNESS.equals(type) ? "参数正确性" : "步骤效率";
            return new ScoreResult(null, "缺少 reference_tool_calls，无法计算" + label + "。");
        }
        if (PromptManager.METRIC_TYPE_TOOL_CALL_ACCURACY.equals(type)) {
            List<Map<String, Object>> unmatched = new ArrayList<>(actual);
            int matched = 0;
            for (Map<String, Object> expectedCall : expected) {
                Integer index = findToolCallMatch(expectedCall, unmatched);
                if (index != null) {
                    matched++;
                    unmatched.remove(index.intValue());
                }
            }
            return new ScoreResult(round4(matched / (double) expected.size()),
                    "期望工具调用 " + expected.size() + " 个，实际调用 " + actual.size()
                            + " 个，完全匹配 " + matched + " 个。");
        }
        if (PromptManager.METRIC_TYPE_ARGUMENT_CORRECTNESS.equals(type)) {
            List<Map<String, Object>> unmatched = new ArrayList<>(actual);
            List<Double> perCallScores = new ArrayList<>();
            int matchedNames = 0;
            for (Map<String, Object> expectedCall : expected) {
                ToolNameMatch match = findBestToolNameMatch(expectedCall, unmatched);
                if (match.index() != null) {
                    matchedNames++;
                    perCallScores.add(match.score());
                    unmatched.remove(match.index().intValue());
                } else {
                    perCallScores.add(0D);
                }
            }
            double total = 0D;
            for (double value : perCallScores) {
                total += value;
            }
            double score = round4(total / expected.size());
            return new ScoreResult(score, "期望工具调用 " + expected.size() + " 个，找到同名实际调用 "
                    + matchedNames + " 个，参数平均匹配度 " + score + "。");
        }
        int expectedCount = expected.size();
        int actualCount = actual.size();
        if (actualCount == 0) {
            return new ScoreResult(0D, "期望 " + expectedCount + " 个工具步骤，但实际没有调用工具。");
        }
        double score;
        if (actualCount == expectedCount) {
            score = 1D;
        } else if (actualCount > expectedCount) {
            score = expectedCount / (double) actualCount;
        } else {
            score = actualCount / (double) expectedCount;
        }
        return new ScoreResult(round4(score), "期望工具步骤 " + expectedCount + " 个，实际工具步骤 "
                + actualCount + " 个；步骤数量越接近期望越高分。");
    }

    private List<String> diagnoseMetricPrompt(DebugMetric metric, Map<String, Object> rowData, String mode) {
        List<String> warnings = new ArrayList<>();
        String type = metric.metricType();
        String template = metric.template().replace("～", "~");
        String display = metric.displayName();
        if (PromptManager.METRIC_TYPE_ASPECT_CRITIC.equals(type) && DECIMAL_SCORE_RANGE_RE.matcher(template).find()) {
            warnings.add("指标 [" + display + "] 是 0/1 判断(aspect_critic)，但业务规则中出现连续分或分档区间。"
                    + "建议改为 numeric 指标，或把业务规则改成严格返回 0/1。");
        }
        if (PromptManager.METRIC_TYPE_NUMERIC.equals(type) && BINARY_SCORE_RE.matcher(template).find()
                && !DECIMAL_SCORE_RANGE_RE.matcher(template).find()) {
            warnings.add("指标 [" + display + "] 是数值评分(numeric)，但业务规则看起来要求 0/1。"
                    + "建议改为 aspect_critic，或明确允许 0~1 连续分。");
        }
        if (PromptManager.METRIC_TYPE_DISCRETE.equals(type) && DECIMAL_SCORE_RANGE_RE.matcher(template).find()) {
            warnings.add("指标 [" + display + "] 是标签判断(discrete)，但业务规则中出现数值分档。"
                    + "建议改为 numeric，或把 allowed_values 的每个标签判定条件写清楚。");
        }
        Map<String, Object> context = buildTemplateContext(rowData, metric);
        for (String field : new TreeSet<>(promptManager.extractPromptVariables(template))) {
            if (field.startsWith("endpoint.") && !MODE_ENDPOINT.equals(mode)) {
                warnings.add("指标 [" + display + "] 的业务提示词引用了 {" + field
                        + "}，但当前是已有结果评测模式，接口变量不可用。");
                continue;
            }
            PromptManager.ResolvedVariable resolved = promptManager.resolvePromptVariable(context, field);
            Object value = resolved.isFound() ? resolved.getValue() : null;
            if (isEmptyValue(value)) {
                warnings.add("指标 [" + display + "] 的业务提示词引用了 {" + field
                        + "}，但当前样本没有该字段或字段为空。");
            }
        }
        return warnings;
    }

    private Map<String, Object> buildTemplateContext(Map<String, Object> rowData, DebugMetric metric) {
        Object rawDataset = rowData.get("_dataset_data");
        Map<String, Object> dataset = publicRowData(rawDataset instanceof Map<?, ?> map
                ? asMap(map) : rowData);
        Map<String, Object> endpointTrace = asMap(rowData.get("_endpoint_trace"));
        Map<String, Object> extracted = asMap(endpointTrace.get("extracted_fields"));
        Map<String, Object> endpoint = new LinkedHashMap<>(extracted);
        for (String key : Arrays.asList("raw_response", "status_code", "latency_ms",
                "request_body", "mapping_errors")) {
            if (endpointTrace.containsKey(key)) {
                endpoint.put(key, endpointTrace.get(key));
            }
        }
        Map<String, Object> metricPayload = ApiSupport.linkedMap();
        metricPayload.put("id", metric.scenarioMetric().get("id"));
        metricPayload.put("name", metric.name());
        metricPayload.put("display_name", metric.displayName());
        metricPayload.put("metric_type", metric.metricType());
        metricPayload.put("description", metric.config().get("description"));
        metricPayload.put("score_range", metricScoreRange(metric));
        metricPayload.put("pass_threshold", metric.scenarioMetric().get("pass_threshold"));
        metricPayload.put("weight", metric.scenarioMetric().get("weight"));
        metricPayload.put("required_fields", firstTruthy(metric.scenarioMetric().get("required_fields"),
                metric.config().get("required_fields")));

        Map<String, Object> flat = publicRowData(rowData);
        flat.putAll(endpoint);
        Map<String, Object> context = new LinkedHashMap<>(flat);
        context.put("dataset", dataset);
        context.put("endpoint", endpoint);
        context.put("metric", metricPayload);
        return context;
    }

    private static String metricScoreRange(DebugMetric metric) {
        Map<String, Object> config = metric.config();
        String type = metric.metricType();
        if (PromptManager.METRIC_TYPE_NUMERIC.equals(type)) {
            Object allowed = firstTruthy(config.get("allowed_values"), Arrays.asList(0, 1));
            if (allowed instanceof List<?> list && list.size() >= 2) {
                return list.get(0) + " 到 " + list.get(1);
            }
        }
        if (PromptManager.METRIC_TYPE_DISCRETE.equals(type)) {
            Object allowed = firstTruthy(config.get("allowed_values"), Arrays.asList("pass", "fail"));
            if (allowed instanceof List<?> list) {
                List<String> parts = new ArrayList<>();
                for (Object item : list) {
                    parts.add(str(item));
                }
                return String.join(" / ", parts);
            }
        }
        if (PromptManager.METRIC_TYPE_ASPECT_CRITIC.equals(type)) {
            return "0 或 1";
        }
        return "0 到 1";
    }

    private static Set<String> excludedSampleFields(Set<String> referencedFields) {
        Set<String> excluded = new LinkedHashSet<>();
        for (String field : referencedFields) {
            if (!field.contains(".")) {
                excluded.add(field);
                continue;
            }
            int dot = field.indexOf('.');
            String namespace = field.substring(0, dot);
            String name = field.substring(dot + 1);
            if (("dataset".equals(namespace) || "endpoint".equals(namespace)) && !name.isEmpty()) {
                excluded.add(name);
            }
        }
        return excluded;
    }

    private static Map<String, Object> samplePayload(Map<String, Object> rowData, Set<String> excludeFields) {
        Set<String> excluded = excludeFields == null ? Collections.emptySet() : excludeFields;
        Map<String, Object> payload = ApiSupport.linkedMap();
        for (String key : IMPORTANT_SAMPLE_FIELDS) {
            if (rowData.containsKey(key) && !excluded.contains(key) && rowData.get(key) != null) {
                payload.put(key, jsonSafe(rowData.get(key)));
            }
        }
        for (Map.Entry<String, Object> entry : rowData.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("_") || excluded.contains(key) || payload.containsKey(key)
                    || payload.size() >= MAX_SAMPLE_FIELDS) {
                continue;
            }
            payload.put(key, jsonSafe(entry.getValue()));
        }
        return payload;
    }

    private static Object jsonSafe(Object value) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof String text) {
            return limitText(text, SAMPLE_TEXT_LIMIT);
        }
        if (value instanceof List<?> list) {
            int perItemLimit = Math.max(300, SAMPLE_TEXT_LIMIT / Math.max(list.size(), 1));
            List<Object> result = new ArrayList<>();
            for (Object item : list.subList(0, Math.min(list.size(), 12))) {
                result.add(jsonSafe(item, perItemLimit));
            }
            return result;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = ApiSupport.linkedMap();
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= 20) {
                    break;
                }
                result.put(String.valueOf(entry.getKey()), jsonSafe(entry.getValue(), 700));
            }
            return result;
        }
        return limitText(str(value), SAMPLE_TEXT_LIMIT);
    }

    private static Object jsonSafe(Object value, int limit) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof String text) {
            return limitText(text, limit);
        }
        if (value instanceof List<?> list) {
            int perItemLimit = Math.max(300, limit / Math.max(list.size(), 1));
            List<Object> result = new ArrayList<>();
            for (Object item : list.subList(0, Math.min(list.size(), 12))) {
                result.add(jsonSafe(item, perItemLimit));
            }
            return result;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = ApiSupport.linkedMap();
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= 20) {
                    break;
                }
                result.put(String.valueOf(entry.getKey()), jsonSafe(entry.getValue(), 700));
            }
            return result;
        }
        return limitText(str(value), limit);
    }

    private static String limitText(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength) + TRUNCATION_SUFFIX;
    }

    private static boolean determinePass(Map<String, Object> metricScores, List<DebugMetric> metrics) {
        for (DebugMetric metric : metrics) {
            Object rawThreshold = metric.scenarioMetric().get("pass_threshold");
            if (rawThreshold == null) {
                continue;
            }
            Map<String, Object> raw = asMap(metricScores.get(metric.name()));
            Object score = raw.get("score");
            if (score == null) {
                return false;
            }
            Double numeric = numericScoreOrNull(score);
            if (numeric == null || numeric < toDouble(rawThreshold)) {
                return false;
            }
        }
        return true;
    }

    private static List<Map<String, Object>> extractActualToolCalls(Object rawUserInput) {
        List<Map<String, Object>> calls = new ArrayList<>();
        if (!(rawUserInput instanceof List<?> userInput)) {
            return calls;
        }
        for (Object rawMessage : userInput) {
            if (!(rawMessage instanceof Map<?, ?> message)) {
                continue;
            }
            if (!(message.get("tool_calls") instanceof List<?> toolCalls)) {
                continue;
            }
            for (Object rawToolCall : toolCalls) {
                if (rawToolCall instanceof Map<?, ?> toolCall) {
                    Map<String, Object> call = ApiSupport.linkedMap();
                    call.put("name", toolCall.get("name"));
                    call.put("args", firstTruthy(toolCall.get("args"), ApiSupport.linkedMap()));
                    calls.add(call);
                }
            }
        }
        return calls;
    }

    private static Integer findToolCallMatch(Map<String, Object> expected, List<Map<String, Object>> actual) {
        Object expectedName = expected.get("name");
        Object expectedArgs = firstTruthy(expected.get("args"), ApiSupport.linkedMap());
        for (int index = 0; index < actual.size(); index++) {
            Map<String, Object> candidate = actual.get(index);
            if (Objects.equals(candidate.get("name"), expectedName)
                    && Objects.equals(firstTruthy(candidate.get("args"), ApiSupport.linkedMap()), expectedArgs)) {
                return index;
            }
        }
        return null;
    }

    private static ToolNameMatch findBestToolNameMatch(Map<String, Object> expected,
                                                        List<Map<String, Object>> actual) {
        Object expectedName = expected.get("name");
        Map<String, Object> expectedArgs = asMap(firstTruthy(expected.get("args"), ApiSupport.linkedMap()));
        Integer bestIndex = null;
        double bestScore = 0D;
        for (int index = 0; index < actual.size(); index++) {
            Map<String, Object> candidate = actual.get(index);
            if (!Objects.equals(candidate.get("name"), expectedName)) {
                continue;
            }
            double score = argumentMatchScore(expectedArgs,
                    asMap(firstTruthy(candidate.get("args"), ApiSupport.linkedMap())));
            if (bestIndex == null || score > bestScore) {
                bestIndex = index;
                bestScore = score;
            }
        }
        return new ToolNameMatch(bestIndex, bestScore);
    }

    private static double argumentMatchScore(Map<String, Object> expected, Map<String, Object> actual) {
        if (expected.isEmpty()) {
            return actual.isEmpty() ? 1D : 0.8D;
        }
        int matched = 0;
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            if (actual.containsKey(entry.getKey()) && Objects.equals(actual.get(entry.getKey()), entry.getValue())) {
                matched++;
            }
        }
        return matched / (double) expected.size();
    }

    private static String matchAllowedValue(String value, List<String> allowedValues) {
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        for (String allowed : allowedValues) {
            if (normalized.equals(allowed.toLowerCase(Locale.ROOT))) {
                return allowed;
            }
        }
        for (String allowed : allowedValues) {
            if (normalized.contains(allowed.toLowerCase(Locale.ROOT))) {
                return allowed;
            }
        }
        return "";
    }

    private static Double numericScoreOrNull(Object score) {
        if (score instanceof String text) {
            return Arrays.asList("pass", "yes", "true", "1").contains(text.toLowerCase(Locale.ROOT)) ? 1D : 0D;
        }
        if (score instanceof Boolean flag) {
            return flag ? 1D : 0D;
        }
        if (score instanceof Number number) {
            return number.doubleValue();
        }
        return null;
    }

    private static Double coerceFloat(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? 1D : 0D;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value != null) {
            Matcher matcher = NUMBER_RE.matcher(String.valueOf(value));
            if (matcher.find()) {
                return Double.parseDouble(matcher.group());
            }
        }
        return null;
    }

    private static String cleanReason(Object value) {
        return value == null ? "" : limit(String.valueOf(value).strip(), REASON_LIMIT);
    }

    private static double clamp(double value, double lower, double upper) {
        return Math.max(lower, Math.min(upper, value));
    }

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(SCALE, ROUNDING).doubleValue();
    }

    private static boolean isEmptyValue(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String text) {
            return text.isEmpty();
        }
        if (value instanceof Collection<?> collection) {
            return collection.isEmpty();
        }
        return value instanceof Map<?, ?> map && map.isEmpty();
    }

    private static List<String> missingRequiredFields(Map<String, Object> rowData, List<String> fields) {
        List<String> missing = new ArrayList<>();
        for (String field : fields) {
            if (isEmptyValue(rowData.get(field))) {
                missing.add(field);
            }
        }
        return missing;
    }

    private static Map<String, Object> publicRowData(Map<String, Object> rowData) {
        Map<String, Object> result = ApiSupport.linkedMap();
        if (rowData == null) {
            return result;
        }
        for (Map.Entry<String, Object> entry : rowData.entrySet()) {
            if (!entry.getKey().startsWith("_")) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static String pythonRepr(Object value) {
        if (value instanceof Collection<?> collection) {
            List<String> parts = new ArrayList<>();
            for (Object item : collection) {
                parts.add(pythonRepr(item));
            }
            return "[" + String.join(", ", parts) + "]";
        }
        if (value instanceof String text) {
            return "'" + text + "'";
        }
        return str(value);
    }

    private static Set<String> stringSet(Collection<?> collection) {
        Set<String> result = new TreeSet<>();
        for (Object item : collection) {
            result.add(str(item));
        }
        return result;
    }

    private static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                result.add(str(item));
            }
        }
        return result;
    }

    private static Object nullToZero(Object value) {
        return value == null ? 0 : value;
    }

    private static String defaultString(Object value, String defaultValue) {
        String text = str(value);
        return text.isEmpty() ? defaultValue : text;
    }

    private static double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(str(value));
    }

    private static String messageOf(Exception exception) {
        String message = exception.getMessage();
        return message == null ? exception.toString() : message;
    }

    private static String limit(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return ApiSupport.linkedMap();
    }

    private static List<Object> asList(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return new ArrayList<>();
    }

    private static List<Map<String, Object>> asMapList(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> normalized = ApiSupport.linkedMap();
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        // Mirrors Pydantic model_dump(exclude_unset=True): omitted overrides
                        // must not replace the scenario's persisted values with null.
                        if (entry.getValue() != null) {
                            normalized.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                    result.add(normalized);
                }
            }
        }
        return result;
    }

    private static Object firstTruthy(Object... values) {
        for (Object value : values) {
            if (value != null && !(value instanceof String text && text.isEmpty())) {
                return value;
            }
        }
        return null;
    }

    private record EndpointConfig(Map<String, Object> targetConfig, Map<String, Object> responseMapping) {
    }

    private record ScoreResult(Object value, String reason) {
    }

    private record ToolNameMatch(Integer index, double score) {
    }

    private record DebugMetric(String name, String displayName, String metricType,
                               Map<String, Object> config, Map<String, Object> scenarioMetric,
                               String kind, List<String> requiredFields, String template) {
    }
}
