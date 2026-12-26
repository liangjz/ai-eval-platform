package com.aieval.platform.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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

import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.integration.EndpointInvoker;
import com.aieval.platform.integration.LlmJudgeClient;
import com.aieval.platform.persistence.DatabaseService;
import com.aieval.platform.prompt.PromptManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * Full port of the Python {@code run_evaluation} pipeline.
 *
 * <p>The engine owns metric execution, endpoint invocation, per-row persistence,
 * cancellation checks and summary aggregation. It deliberately uses only the
 * shared {@link DatabaseService} and {@link JsonSupport} infrastructure.</p>
 */
@Service
public class EvaluationEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(EvaluationEngine.class);

    private static final BigDecimal DEFAULT_SUMMARY_PASS_THRESHOLD = new BigDecimal("0.7");
    private static final int SUMMARY_SCALE = 4;
    private static final RoundingMode SUMMARY_ROUNDING = RoundingMode.HALF_EVEN;
    private static final int REASON_LIMIT = 800;
    private static final int ERROR_MESSAGE_LIMIT = 2000;
    private static final int LOG_PREVIEW_LIMIT = 200;
    private static final int USER_INPUT_PREVIEW_LIMIT = 60;
    private static final int SAMPLE_TEXT_LIMIT = 2400;
    private static final int SAMPLE_MIN_ITEM_LIMIT = 300;
    private static final int SAMPLE_MAX_ITEMS = 12;
    private static final int SAMPLE_MAX_KEYS = 20;
    private static final int SAMPLE_MAX_FIELDS = 16;
    private static final int SAMPLE_NESTED_TEXT_LIMIT = 700;
    private static final String TRUNCATION_SUFFIX = "...[truncated]";
    private static final Pattern NUMBER_RE = Pattern.compile("-?\\d+(?:\\.\\d+)?");
    private static final DateTimeFormatter LOG_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final String STATUS_PENDING = "pending";
    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_COMPLETED = "completed";
    private static final String STATUS_CANCELLED = "cancelled";
    private static final String STATUS_FAILED = "failed";
    private static final String MODE_OFFLINE = "offline";
    private static final String MODE_ENDPOINT = "endpoint";
    private static final String SAVE_MODE_WRITE_BACK = "write_back";

    private static final String KEY_ID = "id";
    private static final String KEY_NAME = "name";
    private static final String KEY_DISPLAY_NAME = "display_name";
    private static final String KEY_METRIC_TYPE = "metric_type";
    private static final String KEY_CONFIG = "config";
    private static final String KEY_SCORE = "score";
    private static final String KEY_REASON = "reason";
    private static final String KEY_LOGS = "logs";
    private static final String KEY_STATUS = "status";
    private static final String KEY_DATA = "data";
    private static final String KEY_FIELD_SCHEMA = "field_schema";
    private static final String KEY_USER_INPUT = "user_input";
    private static final String KEY_RETRIEVED_CONTEXT_IDS = "retrieved_context_ids";
    private static final String KEY_REFERENCE_CONTEXT_IDS = "reference_context_ids";
    private static final String KEY_REFERENCE_TOOL_CALLS = "reference_tool_calls";
    private static final String KEY_ENDPOINT_TRACE = "_endpoint_trace";
    private static final String KEY_DATASET_DATA = "_dataset_data";

    private static final List<String> IMPORTANT_SAMPLE_FIELDS = Arrays.asList(
            "user_input", "response", "reference", "retrieved_contexts", "reference_contexts",
            KEY_RETRIEVED_CONTEXT_IDS, KEY_REFERENCE_CONTEXT_IDS, KEY_REFERENCE_TOOL_CALLS,
            "reference_topics", "reference_role", "rubrics");

    private final DatabaseService db;
    private final PromptManager promptManager = new PromptManager();
    private final EndpointInvoker endpointInvoker = new EndpointInvoker();

    public EvaluationEngine(DatabaseService db) {
        this.db = db;
    }

    /** Execute one evaluation run; launched asynchronously so progress APIs stay responsive. */
    @Async("taskExecutor")
    public void runEvaluation(long taskId) {
        Map<String, Object> task = db.queryOne("SELECT * FROM eval_tasks WHERE id = ?", taskId);
        if (task == null) {
            LOGGER.error("EvalTask {} not found -- aborting", taskId);
            return;
        }
        StringBuilder logs = new StringBuilder(str(task.get(KEY_LOGS)));
        try {
            Map<String, Object> dataset = db.queryOne("SELECT * FROM datasets WHERE id = ?", task.get("dataset_id"));
            Map<String, Object> scenario = db.queryOne("SELECT * FROM eval_scenarios WHERE id = ?", task.get("scenario_id"));
            Map<String, Object> snapshot = asMap(task.get("scenario_snapshot"));
            Map<String, Object> llmConfig = db.queryOne("SELECT * FROM llm_configs WHERE id = ?", task.get("llm_config_id"));
            String evaluationMode = str(task.get("evaluation_mode"));
            if (evaluationMode.isEmpty()) {
                evaluationMode = MODE_OFFLINE;
            }

            List<Map<String, Object>> scenarioMetrics = ScenarioSnapshot.restore(snapshot);
            if (scenarioMetrics.isEmpty()) {
                scenarioMetrics = loadScenarioMetrics(task.get("scenario_id"));
            }

            List<Map<String, Object>> datasetRows = db.query(
                    "SELECT * FROM dataset_rows WHERE dataset_id = ? ORDER BY row_index", task.get("dataset_id"));
            int totalRows = datasetRows.size();
            if (totalRows == 0) {
                Map<String, Object> values = values(KEY_STATUS, STATUS_FAILED, "total_rows", 0,
                        "completed_rows", 0, "progress", 0D, "started_at", utcNow());
                db.update("eval_tasks", values, "id = ?", taskId);
                appendLog(logs, "✗ 数据集没有数据行");
                commitLogs(taskId, logs);
                throw new IllegalStateException("Dataset " + task.get("dataset_id") + " has no rows");
            }

            Map<String, Object> startValues = values(KEY_STATUS, STATUS_RUNNING, "total_rows", totalRows,
                    "completed_rows", 0, "progress", 0D, "started_at", utcNow());
            db.update("eval_tasks", startValues, "id = ?", taskId);
            appendLog(logs, "========== 评测任务启动 ==========");
            appendLog(logs, "任务: " + str(task.get(KEY_NAME)) + " (ID=" + taskId + ")");
            appendLog(logs, "数据集: " + str(dataset == null ? "" : dataset.get(KEY_NAME)) + " (" + totalRows + " 条)");
            appendLog(logs, "场景: " + firstTruthy(snapshot.get(KEY_NAME), scenario == null ? null : scenario.get(KEY_NAME)));
            appendLog(logs, "评测模式: " + (MODE_ENDPOINT.equals(evaluationMode) ? "接口实时评测" : "已有结果评测"));
            appendLog(logs, "评判 LLM: " + str(llmConfig == null ? "" : llmConfig.get("model_name"))
                    + " @ " + str(llmConfig == null ? "" : llmConfig.get("api_base_url")));
            appendLog(logs, "指标数: " + scenarioMetrics.size() + " 个");
            appendLog(logs, "进度: 0/" + totalRows + " (0%)");
            commitLogs(taskId, logs);

            appendLog(logs, "正在构建原生评判 LLM 客户端...");
            commitLogs(taskId, logs);
            LlmJudgeClient judge = new LlmJudgeClient(llmConfig);
            appendLog(logs, "✓ 评判 LLM 客户端构建成功");
            commitLogs(taskId, logs);

            List<MetricBinding> metrics = new ArrayList<>();
            for (Map<String, Object> scenarioMetric : scenarioMetrics) {
                try {
                    MetricExecutor executor = buildMetric(scenarioMetric);
                    metrics.add(new MetricBinding(str(scenarioMetric.get(KEY_NAME)), executor, scenarioMetric));
                    appendLog(logs, "✓ 指标 [" + str(scenarioMetric.get(KEY_DISPLAY_NAME)) + "] 构建成功");
                } catch (Exception exception) {
                    appendLog(logs, "✗ 指标 [" + str(scenarioMetric.get(KEY_DISPLAY_NAME)) + "] 构建失败: "
                            + exception.getMessage());
                }
            }
            if (metrics.isEmpty()) {
                appendLog(logs, "✗ 错误: 没有任何指标构建成功，无法执行评测");
                commitLogs(taskId, logs);
                throw new IllegalStateException("No metrics could be built for this scenario");
            }

            appendLog(logs, "========== 开始逐行评测 (" + totalRows + " 条) ==========");
            commitLogs(taskId, logs);

            List<Map<String, Map<String, Object>>> allRowScores = new ArrayList<>();
            for (int index = 0; index < datasetRows.size(); index++) {
                if (isCancelled(taskId)) {
                    appendLog(logs, "⚠ 用户取消评测，已完成 " + index + "/" + totalRows + " 行");
                    commitLogs(taskId, logs);
                    break;
                }
                long rowStart = System.currentTimeMillis();
                Map<String, Object> datasetRow = datasetRows.get(index);
                Map<String, Object> baseRowData = asMap(datasetRow.get(KEY_DATA));
                Map<String, Object> rowData = new LinkedHashMap<>(baseRowData);
                rowData.put(KEY_DATASET_DATA, baseRowData);
                Map<String, Object> endpointTrace = null;
                Map<String, Map<String, Object>> metricScores = new LinkedHashMap<>();
                String rowError = null;

                String preview = str(rowData.get(KEY_USER_INPUT));
                appendLog(logs, "── 行 #" + (index + 1) + "/" + totalRows + ": "
                        + limit(preview, USER_INPUT_PREVIEW_LIMIT) + "...");
                commitLogs(taskId, logs);

                if (MODE_ENDPOINT.equals(evaluationMode)) {
                    try {
                        appendLog(logs, "  ▸ 调用被测业务接口...");
                        commitLogs(taskId, logs);
                        Map<String, Object> responsePayload = endpointInvoker.invoke(baseRowData,
                                asMap(task.get("target_config")));
                        Map<String, Object> extractedResult = endpointInvoker.extractEvalFields(responsePayload,
                                asMap(task.get("response_mapping")));
                        Map<String, Object> extractedFields = asMap(extractedResult.get("fields"));
                        Map<String, String> mappingErrors = stringMap(extractedResult.get("errors"));
                        endpointTrace = new LinkedHashMap<>();
                        endpointTrace.put(KEY_STATUS, "success");
                        endpointTrace.put("status_code", responsePayload.get("status_code"));
                        endpointTrace.put("latency_ms", responsePayload.get("latency_ms"));
                        endpointTrace.put("request_body", responsePayload.get("request_body"));
                        endpointTrace.put("raw_response", responsePayload.get("raw_response"));
                        endpointTrace.put("extracted_fields", extractedFields);
                        endpointTrace.put("mapping_errors", mappingErrors);
                        rowData = new LinkedHashMap<>(baseRowData);
                        rowData.putAll(extractedFields);
                        rowData.put(KEY_DATASET_DATA, baseRowData);
                        rowData.put(KEY_ENDPOINT_TRACE, endpointTrace);
                        if (SAVE_MODE_WRITE_BACK.equals(str(task.get("result_save_mode")))
                                && !extractedFields.isEmpty()) {
                            Map<String, Object> merged = new LinkedHashMap<>(asMap(datasetRow.get(KEY_DATA)));
                            merged.putAll(extractedFields);
                            db.update("dataset_rows", values(KEY_DATA, merged), "id = ?", datasetRow.get(KEY_ID));
                            ensureDatasetSchemaFields(dataset, extractedFields);
                        }
                        List<String> missingFields = missingFieldsForMetrics(rowData, metrics);
                        if (!missingFields.isEmpty()) {
                            rowError = "字段缺失导致无法完整评分: " + String.join(", ", missingFields);
                        }
                        appendLog(logs, "  ✓ 接口调用成功，提取字段: "
                                + (extractedFields.isEmpty() ? "无" : String.join(", ", extractedFields.keySet())));
                        if (!mappingErrors.isEmpty()) {
                            appendLog(logs, "  ⚠ 字段映射提示: " + mappingErrors);
                        }
                        commitLogs(taskId, logs);
                    } catch (Exception exception) {
                        rowError = "接口调用失败: " + limit(messageOf(exception), REASON_LIMIT);
                        endpointTrace = new LinkedHashMap<>();
                        endpointTrace.put(KEY_STATUS, "error");
                        endpointTrace.put("error", rowError);
                        for (MetricBinding binding : metrics) {
                            metricScores.put(binding.name, scoreValue(null, rowError));
                        }
                        appendLog(logs, "  ✗ " + limit(rowError, LOG_PREVIEW_LIMIT));
                        commitLogs(taskId, logs);
                    }
                }

                boolean cancelledInRow = false;
                for (MetricBinding binding : metrics) {
                    if (rowError != null && metricScores.get(binding.name) != null) {
                        continue;
                    }
                    if (isCancelled(taskId)) {
                        appendLog(logs, "⚠ 用户取消评测，当前行停止在指标 [" + binding.name + "]");
                        commitLogs(taskId, logs);
                        cancelledInRow = true;
                        break;
                    }
                    appendLog(logs, "  ▸ 评测指标 [" + binding.name + "]...");
                    commitLogs(taskId, logs);
                    try {
                        MetricResult result = binding.executor.score(rowData, judge);
                        Object value = result.value;
                        if (value instanceof Number number) {
                            value = round4(number.doubleValue());
                        }
                        String reason = limit(result.reason == null ? "" : result.reason, REASON_LIMIT);
                        metricScores.put(binding.name, scoreValue(value, reason));
                        if (value == null) {
                            appendLog(logs, "  ✗ [" + binding.name + "] 无法评分: "
                                    + limit(reason, LOG_PREVIEW_LIMIT));
                        } else {
                            appendLog(logs, "  ✓ [" + binding.name + "] = " + value);
                        }
                    } catch (Exception exception) {
                        metricScores.put(binding.name, scoreValue(null,
                                limit(messageOf(exception), REASON_LIMIT)));
                        appendLog(logs, "  ✗ [" + binding.name + "] 失败: "
                                + limit(messageOf(exception), LOG_PREVIEW_LIMIT));
                    }
                    commitLogs(taskId, logs);
                }

                if (cancelledInRow || isCancelled(taskId)) {
                    appendLog(logs, "⚠ 用户取消评测，已完成 " + index + "/" + totalRows + " 行");
                    commitLogs(taskId, logs);
                    break;
                }

                boolean isPass = determinePass(metricScores, metrics);
                int executionTimeMs = (int) (System.currentTimeMillis() - rowStart);
                Map<String, Object> rowResult = new LinkedHashMap<>();
                rowResult.put("eval_task_id", taskId);
                rowResult.put("dataset_row_id", datasetRow.get(KEY_ID));
                rowResult.put("row_index", datasetRow.get("row_index"));
                rowResult.put("metric_scores", metricScores);
                rowResult.put("endpoint_trace", endpointTrace);
                rowResult.put("is_pass", isPass ? 1 : 0);
                rowResult.put("execution_time_ms", executionTimeMs);
                rowResult.put("error", rowError);
                db.insert("eval_row_results", rowResult);

                db.update("eval_tasks", values("completed_rows", index + 1,
                        "progress", round4((index + 1) / (double) totalRows)), "id = ?", taskId);
                appendLog(logs, "  → 结果: " + (isPass ? "✓ 通过" : "✗ 不通过")
                        + " (" + executionTimeMs + "ms)");
                appendLog(logs, "  → 进度: " + (index + 1) + "/" + totalRows + " ("
                        + round1((index + 1) / (double) totalRows * 100) + "%)");
                commitLogs(taskId, logs);
                allRowScores.add(metricScores);
            }

            if (isCancelled(taskId)) {
                appendLog(logs, "========== 评测已取消 ==========");
                db.update("eval_tasks", values("finished_at", utcNow()), "id = ?", taskId);
                commitLogs(taskId, logs);
            } else {
                appendLog(logs, "========== 计算汇总统计 ==========");
                commitLogs(taskId, logs);
                Map<String, Object> summaryScores = computeSummaryScores(allRowScores, metrics);
                db.update("eval_tasks", values(KEY_STATUS, STATUS_COMPLETED, "finished_at", utcNow(),
                        "summary_scores", summaryScores, "progress", 1D), "id = ?", taskId);
                int passCount = 0;
                for (Map<String, Map<String, Object>> rowScores : allRowScores) {
                    if (determinePass(rowScores, metrics)) {
                        passCount++;
                    }
                }
                appendLog(logs, "通过: " + passCount + "/" + totalRows + " ("
                        + round1(passCount / (double) totalRows * 100) + "%)");
                for (Map.Entry<String, Object> entry : summaryScores.entrySet()) {
                    Map<String, Object> info = asMap(entry.getValue());
                    appendLog(logs, "  " + entry.getKey() + ": 均值=" + info.get("mean")
                            + ", 通过率=" + info.get("pass_rate"));
                }
                appendLog(logs, "========== 评测完成 ==========");
                commitLogs(taskId, logs);
            }
        } catch (Exception exception) {
            LOGGER.error("Evaluation failed for task {}", taskId, exception);
            try {
                db.update("eval_tasks", values(KEY_STATUS, STATUS_FAILED,
                        "error_message", limit(messageOf(exception), ERROR_MESSAGE_LIMIT),
                        "finished_at", utcNow()), "id = ?", taskId);
                appendLog(logs, "✗✗✗ 评测失败: " + limit(messageOf(exception), LOG_PREVIEW_LIMIT));
                appendLog(logs, "========== 评测异常终止 ==========");
                commitLogs(taskId, logs);
            } catch (Exception persistException) {
                LOGGER.error("Failed to persist error status for task {}", taskId, persistException);
            }
        } finally {
            LOGGER.info("Evaluation task {} finished", taskId);
        }
    }

    private MetricExecutor buildMetric(Map<String, Object> scenarioMetric) {
        String name = str(scenarioMetric.get(KEY_NAME));
        String metricType = str(scenarioMetric.get(KEY_METRIC_TYPE));
        Map<String, Object> config = asMap(scenarioMetric.get(KEY_CONFIG));
        String promptOverride = str(scenarioMetric.get("prompt_override"));
        Map<String, Object> spec = PromptManager.NAMED_LLM_METRIC_SPECS.get(name);
        if (spec == null) {
            spec = PromptManager.BUILTIN_LLM_METRIC_SPECS.get(metricType);
        }
        if (spec != null) {
            return new BuiltinLlmMetric(scenarioMetric, spec, promptOverride);
        }
        return switch (metricType) {
            case PromptManager.METRIC_TYPE_CODE_RETRIEVAL_HIT_RATE -> new HitRateMetric(toInt(config.get("k"), 5));
            case PromptManager.METRIC_TYPE_CODE_RETRIEVAL_MRR -> new MrrMetric();
            case PromptManager.METRIC_TYPE_TOOL_CALL_ACCURACY -> new ToolCallAccuracyMetric();
            case PromptManager.METRIC_TYPE_ARGUMENT_CORRECTNESS -> new ArgumentCorrectnessMetric();
            case PromptManager.METRIC_TYPE_STEP_EFFICIENCY -> new StepEfficiencyMetric();
            case PromptManager.METRIC_TYPE_NUMERIC, PromptManager.METRIC_TYPE_DISCRETE,
                    PromptManager.METRIC_TYPE_ASPECT_CRITIC -> new PromptMetric(scenarioMetric, metricType, promptOverride);
            default -> throw new IllegalArgumentException("Unknown metric_type: '" + metricType + "'");
        };
    }

    private List<Map<String, Object>> loadScenarioMetrics(Object scenarioId) {
        String sql = "SELECT sm.id, sm.scenario_id, sm.metric_definition_id, sm.weight, sm.pass_threshold, "
                + "sm.prompt_override, md.name, md.display_name, md.metric_type, md.config, md.category, "
                + "md.is_builtin FROM scenario_metrics sm LEFT JOIN metric_definitions md "
                + "ON md.id = sm.metric_definition_id WHERE sm.scenario_id = ? ORDER BY sm.id";
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : db.query(sql, scenarioId)) {
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_ID, row.get(KEY_ID));
            metric.put("scenario_id", row.get("scenario_id"));
            metric.put("metric_definition_id", row.get("metric_definition_id"));
            metric.put("weight", row.get("weight"));
            metric.put("pass_threshold", row.get("pass_threshold"));
            metric.put("prompt_override", row.get("prompt_override"));
            metric.put(KEY_NAME, row.get(KEY_NAME));
            metric.put(KEY_DISPLAY_NAME, row.get(KEY_DISPLAY_NAME));
            metric.put(KEY_METRIC_TYPE, row.get(KEY_METRIC_TYPE));
            metric.put(KEY_CONFIG, asMap(row.get(KEY_CONFIG)));
            metric.put("category", row.get("category"));
            metric.put("is_builtin", row.get("is_builtin"));
            result.add(metric);
        }
        return result;
    }

    private void ensureDatasetSchemaFields(Map<String, Object> dataset, Map<String, Object> extractedFields) {
        if (dataset == null) {
            return;
        }
        List<Object> schema = new ArrayList<>(asList(dataset.get(KEY_FIELD_SCHEMA)));
        Set<String> existingNames = new LinkedHashSet<>();
        for (Object rawField : schema) {
            if (rawField instanceof Map<?, ?> field && field.get(KEY_NAME) != null) {
                existingNames.add(String.valueOf(field.get(KEY_NAME)));
            }
        }
        for (Map.Entry<String, Object> entry : extractedFields.entrySet()) {
            if (existingNames.contains(entry.getKey())) {
                continue;
            }
            Map<String, Object> field = new LinkedHashMap<>();
            field.put(KEY_NAME, entry.getKey());
            field.put("type", inferSchemaType(entry.getValue()));
            field.put("required", false);
            field.put("description", "接口实时评测回写字段");
            schema.add(field);
        }
        db.update("datasets", values(KEY_FIELD_SCHEMA, schema), "id = ?", dataset.get(KEY_ID));
    }

    private static String inferSchemaType(Object value) {
        if (value instanceof List<?>) {
            return "array";
        }
        if (value instanceof Map<?, ?>) {
            return "json";
        }
        if (value instanceof Number) {
            return "number";
        }
        return "text";
    }

    private List<String> missingFieldsForMetrics(Map<String, Object> rowData, List<MetricBinding> metrics) {
        Set<String> requiredFields = new TreeSet<>();
        for (MetricBinding binding : metrics) {
            requiredFields.addAll(binding.executor.requiredFields());
        }
        return missingRequiredFields(rowData, new ArrayList<>(requiredFields));
    }

    private static boolean determinePass(Map<String, Map<String, Object>> metricScores,
                                          List<MetricBinding> metrics) {
        for (MetricBinding binding : metrics) {
            Double threshold = thresholdOf(binding.scenarioMetric.get("pass_threshold"));
            if (threshold == null) {
                continue;
            }
            Map<String, Object> raw = metricScores.get(binding.name);
            if (raw == null) {
                return false;
            }
            Object score = raw.get(KEY_SCORE);
            if (score == null) {
                return false;
            }
            if (numericScore(score) < threshold) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> computeSummaryScores(
            List<Map<String, Map<String, Object>>> allRowScores, List<MetricBinding> metrics) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (MetricBinding binding : metrics) {
            List<Double> numericValues = new ArrayList<>();
            int errorCount = 0;
            for (Map<String, Map<String, Object>> rowScores : allRowScores) {
                Map<String, Object> raw = rowScores.get(binding.name);
                if (raw == null) {
                    errorCount++;
                    continue;
                }
                Object score = raw.get(KEY_SCORE);
                if (score == null) {
                    errorCount++;
                    continue;
                }
                numericValues.add(numericScore(score));
            }
            Double threshold = thresholdOf(binding.scenarioMetric.get("pass_threshold"));
            double effectiveThreshold = threshold == null
                    ? DEFAULT_SUMMARY_PASS_THRESHOLD.doubleValue() : threshold;
            Map<String, Object> info = new LinkedHashMap<>();
            if (!numericValues.isEmpty()) {
                double sum = 0D;
                double min = Double.POSITIVE_INFINITY;
                double max = Double.NEGATIVE_INFINITY;
                int passCount = 0;
                for (double value : numericValues) {
                    sum += value;
                    min = Math.min(min, value);
                    max = Math.max(max, value);
                    if (value >= effectiveThreshold) {
                        passCount++;
                    }
                }
                info.put("mean", round4(sum / numericValues.size()));
                info.put("min", round4(min));
                info.put("max", round4(max));
                info.put("pass_rate", round4(passCount / (double) numericValues.size()));
            } else {
                info.put("mean", null);
                info.put("min", null);
                info.put("max", null);
                info.put("pass_rate", null);
            }
            info.put("pass_threshold", threshold);
            info.put("effective_pass_threshold", effectiveThreshold);
            info.put("count", numericValues.size());
            info.put("error_count", errorCount);
            summary.put(binding.name, info);
        }
        return summary;
    }

    private Map<String, Object> buildTemplateContext(Map<String, Object> rowData, Object rawEndpointTrace,
                                                     Map<String, Object> metricDef,
                                                     Map<String, Object> scenarioMetric) {
        Object datasetData = rowData.get(KEY_DATASET_DATA);
        Map<String, Object> dataset = publicRowData(datasetData instanceof Map<?, ?> map
                ? stringKeyed(map) : rowData);
        Map<String, Object> endpointTrace = asMap(rawEndpointTrace);
        Map<String, Object> extractedFields = asMap(endpointTrace.get("extracted_fields"));
        Map<String, Object> endpoint = new LinkedHashMap<>(extractedFields);
        for (String key : Arrays.asList("raw_response", "status_code", "latency_ms", "request_body", "mapping_errors")) {
            if (endpointTrace.containsKey(key)) {
                endpoint.put(key, endpointTrace.get(key));
            }
        }
        Map<String, Object> config = asMap(metricDef.get(KEY_CONFIG));
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put(KEY_ID, metricDef.get(KEY_ID));
        metric.put(KEY_NAME, metricDef.get(KEY_NAME));
        metric.put(KEY_DISPLAY_NAME, metricDef.get(KEY_DISPLAY_NAME));
        metric.put(KEY_METRIC_TYPE, metricDef.get(KEY_METRIC_TYPE));
        metric.put("description", config.get("description"));
        metric.put("score_range", metricScoreRange(metricDef));
        metric.put("pass_threshold", scenarioMetric == null ? null : scenarioMetric.get("pass_threshold"));
        metric.put("weight", scenarioMetric == null ? null : scenarioMetric.get("weight"));
        metric.put("required_fields", firstTruthy(metricDef.get("required_fields"), config.get("required_fields")));

        Map<String, Object> flat = publicRowData(rowData);
        flat.putAll(endpoint);
        Map<String, Object> context = new LinkedHashMap<>(flat);
        context.put("dataset", dataset);
        context.put("endpoint", endpoint);
        context.put("metric", metric);
        return context;
    }

    private static String metricScoreRange(Map<String, Object> metricDef) {
        Map<String, Object> config = asMap(metricDef.get(KEY_CONFIG));
        String metricType = str(metricDef.get(KEY_METRIC_TYPE));
        if (PromptManager.METRIC_TYPE_NUMERIC.equals(metricType)) {
            Object allowed = firstTruthy(config.get("allowed_values"), Arrays.asList(0, 1));
            if (allowed instanceof List<?> list && list.size() >= 2) {
                return list.get(0) + " 到 " + list.get(1);
            }
        }
        if (PromptManager.METRIC_TYPE_DISCRETE.equals(metricType)) {
            Object allowed = firstTruthy(config.get("allowed_values"), Arrays.asList("pass", "fail"));
            if (allowed instanceof List<?> list) {
                List<String> parts = new ArrayList<>();
                for (Object item : list) {
                    parts.add(str(item));
                }
                return String.join(" / ", parts);
            }
        }
        if (PromptManager.METRIC_TYPE_ASPECT_CRITIC.equals(metricType)) {
            return "0 或 1";
        }
        return "0 到 1";
    }

    private RenderedPrompt renderCustomPromptAndSample(String promptTemplate, Map<String, Object> rowData,
                                                       Map<String, Object> metricDef,
                                                       Map<String, Object> scenarioMetric) {
        Set<String> referencedFields = promptManager.extractPromptVariables(promptTemplate);
        Map<String, Object> context = buildTemplateContext(rowData, rowData.get(KEY_ENDPOINT_TRACE),
                metricDef, scenarioMetric);
        String prompt = promptManager.render(promptTemplate, context);
        return new RenderedPrompt(prompt, samplePayload(rowData, excludedSampleFields(referencedFields)));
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
        Map<String, Object> payload = new LinkedHashMap<>();
        for (String key : IMPORTANT_SAMPLE_FIELDS) {
            if (rowData.containsKey(key) && !excluded.contains(key) && rowData.get(key) != null) {
                payload.put(key, jsonSafe(rowData.get(key), SAMPLE_TEXT_LIMIT));
            }
        }
        for (Map.Entry<String, Object> entry : rowData.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("_") || excluded.contains(key) || payload.containsKey(key)
                    || payload.size() >= SAMPLE_MAX_FIELDS) {
                continue;
            }
            payload.put(key, jsonSafe(entry.getValue(), SAMPLE_TEXT_LIMIT));
        }
        return payload;
    }

    private static Object jsonSafe(Object value, int limit) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof String text) {
            return limitText(text, limit);
        }
        if (value instanceof List<?> list) {
            int perItemLimit = Math.max(SAMPLE_MIN_ITEM_LIMIT, limit / Math.max(list.size(), 1));
            List<Object> result = new ArrayList<>();
            for (Object item : list.subList(0, Math.min(list.size(), SAMPLE_MAX_ITEMS))) {
                result.add(jsonSafe(item, perItemLimit));
            }
            return result;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= SAMPLE_MAX_KEYS) {
                    break;
                }
                result.put(String.valueOf(entry.getKey()), jsonSafe(entry.getValue(), SAMPLE_NESTED_TEXT_LIMIT));
            }
            return result;
        }
        return limitText(str(value), limit);
    }

    private static String limitText(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit) + TRUNCATION_SUFFIX;
    }

    private static List<String> missingRequiredFields(Map<String, Object> rowData, List<String> requiredFields) {
        List<String> missing = new ArrayList<>();
        for (String field : requiredFields) {
            Object value = rowData.get(field);
            if (isEmptyValue(value)) {
                missing.add(field);
            }
        }
        return missing;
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

    private static Double coerceFloat(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? 1D : 0D;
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

    private static double clamp(double value, double lower, double upper) {
        return Math.max(lower, Math.min(upper, value));
    }

    private static String cleanReason(Object value) {
        if (value == null) {
            return "";
        }
        return limit(String.valueOf(value).strip(), REASON_LIMIT);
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

    private static List<Map<String, Object>> extractActualToolCalls(Object rawUserInput) {
        List<Map<String, Object>> calls = new ArrayList<>();
        if (!(rawUserInput instanceof List<?> userInput)) {
            return calls;
        }
        for (Object rawMessage : userInput) {
            if (!(rawMessage instanceof Map<?, ?> message)) {
                continue;
            }
            Object rawToolCalls = message.get("tool_calls");
            if (!(rawToolCalls instanceof List<?> toolCalls)) {
                continue;
            }
            for (Object rawToolCall : toolCalls) {
                if (rawToolCall instanceof Map<?, ?> toolCall) {
                    Map<String, Object> call = new LinkedHashMap<>();
                    call.put(KEY_NAME, toolCall.get(KEY_NAME));
                    call.put("args", firstTruthy(toolCall.get("args"), new LinkedHashMap<>()));
                    calls.add(call);
                }
            }
        }
        return calls;
    }

    private static Integer findToolCallMatch(Map<String, Object> expectedCall, List<Map<String, Object>> actualCalls) {
        Object expectedName = expectedCall.get(KEY_NAME);
        Object expectedArgs = firstTruthy(expectedCall.get("args"), new LinkedHashMap<>());
        for (int index = 0; index < actualCalls.size(); index++) {
            Map<String, Object> actualCall = actualCalls.get(index);
            if (!Objects.equals(actualCall.get(KEY_NAME), expectedName)) {
                continue;
            }
            if (Objects.equals(firstTruthy(actualCall.get("args"), new LinkedHashMap<>()), expectedArgs)) {
                return index;
            }
        }
        return null;
    }

    private static ToolNameMatch findBestToolNameMatch(Map<String, Object> expectedCall,
                                                       List<Map<String, Object>> actualCalls) {
        Object expectedName = expectedCall.get(KEY_NAME);
        Integer bestIndex = null;
        double bestScore = 0D;
        Map<String, Object> expectedArgs = asMap(firstTruthy(expectedCall.get("args"), new LinkedHashMap<>()));
        for (int index = 0; index < actualCalls.size(); index++) {
            Map<String, Object> actualCall = actualCalls.get(index);
            if (!Objects.equals(actualCall.get(KEY_NAME), expectedName)) {
                continue;
            }
            double score = argumentMatchScore(expectedArgs,
                    asMap(firstTruthy(actualCall.get("args"), new LinkedHashMap<>())));
            if (bestIndex == null || score > bestScore) {
                bestIndex = index;
                bestScore = score;
            }
        }
        return new ToolNameMatch(bestIndex, bestScore);
    }

    private static double argumentMatchScore(Map<String, Object> expectedArgs, Map<String, Object> actualArgs) {
        if (expectedArgs.isEmpty()) {
            return actualArgs.isEmpty() ? 1D : 0.8D;
        }
        int matched = 0;
        for (Map.Entry<String, Object> entry : expectedArgs.entrySet()) {
            if (actualArgs.containsKey(entry.getKey()) && Objects.equals(actualArgs.get(entry.getKey()), entry.getValue())) {
                matched++;
            }
        }
        return matched / (double) expectedArgs.size();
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

    private static double numericScore(Object score) {
        if (score instanceof String text) {
            return Arrays.asList("pass", "yes", "true", "1").contains(text.toLowerCase(Locale.ROOT)) ? 1D : 0D;
        }
        if (score instanceof Boolean bool) {
            return bool ? 1D : 0D;
        }
        if (score instanceof Number number) {
            return number.doubleValue();
        }
        throw new IllegalArgumentException("Unsupported score value: " + score);
    }

    private static Double thresholdOf(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(String.valueOf(value));
    }

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(SUMMARY_SCALE, SUMMARY_ROUNDING).doubleValue();
    }

    private static double round1(double value) {
        return BigDecimal.valueOf(value).setScale(1, SUMMARY_ROUNDING).doubleValue();
    }

    private boolean isCancelled(long taskId) {
        Map<String, Object> task = db.queryOne("SELECT status FROM eval_tasks WHERE id = ?", taskId);
        return task != null && STATUS_CANCELLED.equals(str(task.get(KEY_STATUS)));
    }

    private void commitLogs(long taskId, StringBuilder logs) {
        db.update("eval_tasks", values(KEY_LOGS, logs.toString()), "id = ?", taskId);
    }

    private static void appendLog(StringBuilder logs, String message) {
        String timestamp = LocalDateTime.now().format(LOG_TIME_FORMATTER);
        logs.append('[').append(timestamp).append("] ").append(message).append('\n');
        LOGGER.info("{}", message);
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static Map<String, Object> scoreValue(Object score, String reason) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put(KEY_SCORE, score);
        value.put(KEY_REASON, reason);
        return value;
    }

    private static Map<String, Object> values(Object... keyValues) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int index = 0; index < keyValues.length; index += 2) {
            values.put(String.valueOf(keyValues[index]), keyValues[index + 1]);
        }
        return values;
    }

    private static Map<String, Object> publicRowData(Map<String, Object> rowData) {
        Map<String, Object> result = new LinkedHashMap<>();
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

    private static int toInt(Object value, int defaultValue) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }

    private static String messageOf(Exception exception) {
        String message = exception.getMessage();
        return message == null ? exception.toString() : message;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String limit(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static Object firstTruthy(Object first, Object second) {
        if (!(first == null || (first instanceof String text && text.isEmpty()))) {
            return first;
        }
        return second;
    }

    private static List<Object> asList(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return new LinkedHashMap<>();
    }

    private static Map<String, Object> stringKeyed(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Object value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return result;
    }

    private interface MetricExecutor {
        MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) throws Exception;

        default List<String> requiredFields() {
            return Collections.emptyList();
        }
    }

    private static final class MetricResult {
        private final Object value;
        private final String reason;

        private MetricResult(Object value, String reason) {
            this.value = value;
            this.reason = reason;
        }
    }

    private static final class MetricBinding {
        private final String name;
        private final MetricExecutor executor;
        private final Map<String, Object> scenarioMetric;

        private MetricBinding(String name, MetricExecutor executor, Map<String, Object> scenarioMetric) {
            this.name = name;
            this.executor = executor;
            this.scenarioMetric = scenarioMetric;
        }
    }

    private static final class RenderedPrompt {
        private final String prompt;
        private final Map<String, Object> sample;

        private RenderedPrompt(String prompt, Map<String, Object> sample) {
            this.prompt = prompt;
            this.sample = sample;
        }
    }

    private static final class ToolNameMatch {
        private final Integer index;
        private final double score;

        private ToolNameMatch(Integer index, double score) {
            this.index = index;
            this.score = score;
        }
    }

    private final class BuiltinLlmMetric implements MetricExecutor {
        private final Map<String, Object> metricDef;
        private final Map<String, Object> scenarioMetric;
        private final List<String> requiredFields;
        private final String criteria;
        private final Object description;

        private BuiltinLlmMetric(Map<String, Object> metricDef, Map<String, Object> spec, String promptOverride) {
            this.metricDef = metricDef;
            this.scenarioMetric = metricDef;
            Map<String, Object> config = asMap(metricDef.get(KEY_CONFIG));
            Object configuredFields = firstTruthy(config.get("required_fields"), spec.get("required_fields"));
            this.requiredFields = stringList(configuredFields);
            String stripped = promptOverride == null ? "" : promptOverride.strip();
            this.criteria = stripped.isEmpty() ? str(spec.get("criteria")) : stripped;
            this.description = config.get("description");
        }

        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            List<String> missing = missingRequiredFields(rowData, requiredFields);
            if (!missing.isEmpty()) {
                return new MetricResult(null, "缺少必需字段: " + String.join(", ", missing) + "。");
            }
            Map<String, Object> context = buildTemplateContext(rowData, rowData.get(KEY_ENDPOINT_TRACE),
                    metricDef, scenarioMetric);
            String renderedCriteria = promptManager.render(criteria, context);
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_NAME, metricDef.get(KEY_NAME));
            metric.put(KEY_DISPLAY_NAME, metricDef.get(KEY_DISPLAY_NAME));
            metric.put("score_range", "0 到 1，1 表示完全满足指标，0 表示完全不满足");
            metric.put("criteria", renderedCriteria);
            metric.put("description", description);
            metric.put("required_fields", requiredFields);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("metric", metric);
            payload.put("sample", samplePayload(rowData, Collections.emptySet()));
            payload.put("instruction", PromptManager.BUILTIN_LLM_SCORE_INSTRUCTION);
            Map<String, Object> result = judge.judgeJson(payload);
            Double score = coerceFloat(result.get(KEY_SCORE));
            String reason = cleanReason(result.get(KEY_REASON));
            if (score == null) {
                throw new IllegalStateException("Judge did not return a numeric score for "
                        + metricDef.get(KEY_NAME));
            }
            if (reason.isEmpty()) {
                throw new IllegalStateException("Judge did not return a reason for " + metricDef.get(KEY_NAME));
            }
            return new MetricResult(round4(clamp(score, 0D, 1D)), reason);
        }

        @Override
        public List<String> requiredFields() {
            return requiredFields;
        }
    }

    private final class PromptMetric implements MetricExecutor {
        private final Map<String, Object> metricDef;
        private final String mode;
        private final String promptOverride;

        private PromptMetric(Map<String, Object> metricDef, String mode, String promptOverride) {
            this.metricDef = metricDef;
            this.mode = mode;
            this.promptOverride = promptOverride == null || promptOverride.strip().isEmpty()
                    ? null : promptOverride.strip();
        }

        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            return switch (mode) {
                case PromptManager.METRIC_TYPE_NUMERIC -> scoreNumeric(rowData, judge);
                case PromptManager.METRIC_TYPE_DISCRETE -> scoreDiscrete(rowData, judge);
                case PromptManager.METRIC_TYPE_ASPECT_CRITIC -> scoreAspect(rowData, judge);
                default -> throw new IllegalStateException("Unsupported prompt metric mode: " + mode);
            };
        }

        private MetricResult scoreNumeric(Map<String, Object> rowData, LlmJudgeClient judge) {
            Map<String, Object> config = asMap(metricDef.get(KEY_CONFIG));
            List<Object> rawRange = asList(firstTruthy(config.get("allowed_values"), Arrays.asList(0D, 1D)));
            double lower = rawRange.size() >= 2 ? toDouble(rawRange.get(0)) : 0D;
            double upper = rawRange.size() >= 2 ? toDouble(rawRange.get(1)) : 1D;
            String template = promptOverride != null ? promptOverride : str(config.get("prompt"));
            RenderedPrompt rendered = renderCustomPromptAndSample(template, rowData, metricDef, metricDef);
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_NAME, metricDef.get(KEY_NAME));
            metric.put(KEY_DISPLAY_NAME, metricDef.get(KEY_DISPLAY_NAME));
            metric.put("score_range", lower + " 到 " + upper);
            metric.put("criteria", firstTruthy(config.get("description"), rendered.prompt));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("metric", metric);
            payload.put("prompt", rendered.prompt);
            payload.put("sample", rendered.sample);
            payload.put("instruction", PromptManager.NUMERIC_SCORE_INSTRUCTION);
            Map<String, Object> result = judge.judgeJson(payload);
            Double score = coerceFloat(result.get(KEY_SCORE));
            String reason = cleanReason(result.get(KEY_REASON));
            if (score == null) {
                throw new IllegalStateException("Judge did not return a numeric score for " + metricDef.get(KEY_NAME));
            }
            if (reason.isEmpty()) {
                throw new IllegalStateException("Judge did not return a reason for " + metricDef.get(KEY_NAME));
            }
            return new MetricResult(round4(clamp(score, lower, upper)), reason);
        }

        private MetricResult scoreDiscrete(Map<String, Object> rowData, LlmJudgeClient judge) {
            Map<String, Object> config = asMap(metricDef.get(KEY_CONFIG));
            List<String> allowedValues = stringList(firstTruthy(config.get("allowed_values"),
                    Arrays.asList("pass", "fail")));
            String template = promptOverride != null ? promptOverride : str(config.get("prompt"));
            RenderedPrompt rendered = renderCustomPromptAndSample(template, rowData, metricDef, metricDef);
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_NAME, metricDef.get(KEY_NAME));
            metric.put(KEY_DISPLAY_NAME, metricDef.get(KEY_DISPLAY_NAME));
            metric.put("allowed_values", allowedValues);
            metric.put("criteria", firstTruthy(config.get("description"), rendered.prompt));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("metric", metric);
            payload.put("prompt", rendered.prompt);
            payload.put("sample", rendered.sample);
            payload.put("instruction", PromptManager.DISCRETE_SCORE_INSTRUCTION);
            Map<String, Object> result = judge.judgeJson(payload);
            Object rawScore = result.get(KEY_SCORE);
            String score = (rawScore == null ? "None" : str(rawScore)).strip();
            if (!allowedValues.contains(score)) {
                score = matchAllowedValue(score, allowedValues);
            }
            String reason = cleanReason(result.get(KEY_REASON));
            if (score.isEmpty()) {
                throw new IllegalStateException("Judge did not return an allowed value for " + metricDef.get(KEY_NAME));
            }
            if (reason.isEmpty()) {
                throw new IllegalStateException("Judge did not return a reason for " + metricDef.get(KEY_NAME));
            }
            return new MetricResult(score, reason);
        }

        private MetricResult scoreAspect(Map<String, Object> rowData, LlmJudgeClient judge) {
            Map<String, Object> config = asMap(metricDef.get(KEY_CONFIG));
            Object definitionTemplate = promptOverride != null ? promptOverride
                    : firstTruthy(config.get("definition"), firstTruthy(config.get("description"),
                            metricDef.get(KEY_DISPLAY_NAME)));
            RenderedPrompt rendered = renderCustomPromptAndSample(str(definitionTemplate), rowData,
                    metricDef, metricDef);
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_NAME, metricDef.get(KEY_NAME));
            metric.put(KEY_DISPLAY_NAME, metricDef.get(KEY_DISPLAY_NAME));
            metric.put("score_range", "0 或 1，1 表示样本满足 definition，0 表示不满足");
            metric.put("definition", rendered.prompt);
            metric.put("description", config.get("description"));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("metric", metric);
            payload.put("sample", rendered.sample);
            payload.put("instruction", PromptManager.ASPECT_CRITIC_INSTRUCTION);
            Map<String, Object> result = judge.judgeJson(payload);
            Double score = coerceFloat(result.get(KEY_SCORE));
            String reason = cleanReason(result.get(KEY_REASON));
            if (score == null) {
                throw new IllegalStateException("Judge did not return a numeric score for " + metricDef.get(KEY_NAME));
            }
            if (reason.isEmpty()) {
                throw new IllegalStateException("Judge did not return a reason for " + metricDef.get(KEY_NAME));
            }
            return new MetricResult(score >= 0.5D ? 1D : 0D, reason);
        }
    }

    private static final class HitRateMetric implements MetricExecutor {
        private final int k;

        private HitRateMetric(int k) {
            this.k = k;
        }

        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            List<Object> retrieved = new ArrayList<>(asList(rowData.get(KEY_RETRIEVED_CONTEXT_IDS)));
            if (retrieved.size() > k) {
                retrieved = new ArrayList<>(retrieved.subList(0, k));
            }
            Set<Object> expected = new LinkedHashSet<>(asList(rowData.get(KEY_REFERENCE_CONTEXT_IDS)));
            if (expected.isEmpty()) {
                return new MetricResult(null, "缺少 reference_context_ids，无法计算 HitRate@K。");
            }
            boolean hit = retrieved.stream().anyMatch(expected::contains);
            return new MetricResult(hit ? 1D : 0D, "HitRate@" + k + ": top-" + k + " 检索 ID 为 "
                    + pythonRepr(retrieved) + "，标准 ID 为 " + pythonRepr(new TreeSet<>(stringSet(expected))) + "。");
        }
    }

    private static final class MrrMetric implements MetricExecutor {
        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            List<Object> retrieved = asList(rowData.get(KEY_RETRIEVED_CONTEXT_IDS));
            Set<Object> expected = new LinkedHashSet<>(asList(rowData.get(KEY_REFERENCE_CONTEXT_IDS)));
            if (expected.isEmpty()) {
                return new MetricResult(null, "缺少 reference_context_ids，无法计算 MRR。");
            }
            for (int index = 0; index < retrieved.size(); index++) {
                Object docId = retrieved.get(index);
                if (expected.contains(docId)) {
                    return new MetricResult(round4(1D / (index + 1)), "第一个命中的标准文档 ID 为 "
                            + pythonRepr(docId) + "，位于第 " + (index + 1) + " 位。");
                }
            }
            return new MetricResult(0D, "retrieved_context_ids 中没有命中任何标准文档 ID。");
        }
    }

    private static final class ToolCallAccuracyMetric implements MetricExecutor {
        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            List<Map<String, Object>> expected = asMapList(rowData.get(KEY_REFERENCE_TOOL_CALLS));
            List<Map<String, Object>> actual = extractActualToolCalls(rowData.get(KEY_USER_INPUT));
            if (expected.isEmpty()) {
                return new MetricResult(null, "缺少 reference_tool_calls，无法计算工具调用准确度。");
            }
            List<Map<String, Object>> unmatched = new ArrayList<>(actual);
            int matched = 0;
            for (Map<String, Object> expectedCall : expected) {
                Integer matchIndex = findToolCallMatch(expectedCall, unmatched);
                if (matchIndex != null) {
                    matched++;
                    unmatched.remove(matchIndex.intValue());
                }
            }
            return new MetricResult(round4(matched / (double) expected.size()),
                    "期望工具调用 " + expected.size() + " 个，实际调用 " + actual.size()
                            + " 个，完全匹配 " + matched + " 个。");
        }
    }

    private static final class ArgumentCorrectnessMetric implements MetricExecutor {
        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            List<Map<String, Object>> expected = asMapList(rowData.get(KEY_REFERENCE_TOOL_CALLS));
            List<Map<String, Object>> actual = extractActualToolCalls(rowData.get(KEY_USER_INPUT));
            if (expected.isEmpty()) {
                return new MetricResult(null, "缺少 reference_tool_calls，无法计算参数正确性。");
            }
            List<Map<String, Object>> unmatched = new ArrayList<>(actual);
            List<Double> perCallScores = new ArrayList<>();
            int matchedNames = 0;
            for (Map<String, Object> expectedCall : expected) {
                ToolNameMatch match = findBestToolNameMatch(expectedCall, unmatched);
                if (match.index != null) {
                    matchedNames++;
                    perCallScores.add(match.score);
                    unmatched.remove(match.index.intValue());
                } else {
                    perCallScores.add(0D);
                }
            }
            double total = 0D;
            for (double value : perCallScores) {
                total += value;
            }
            double score = round4(total / expected.size());
            return new MetricResult(score, "期望工具调用 " + expected.size() + " 个，找到同名实际调用 "
                    + matchedNames + " 个，参数平均匹配度 " + score + "。");
        }
    }

    private static final class StepEfficiencyMetric implements MetricExecutor {
        @Override
        public MetricResult score(Map<String, Object> rowData, LlmJudgeClient judge) {
            List<Map<String, Object>> expected = asMapList(rowData.get(KEY_REFERENCE_TOOL_CALLS));
            List<Map<String, Object>> actual = extractActualToolCalls(rowData.get(KEY_USER_INPUT));
            if (expected.isEmpty()) {
                return new MetricResult(null, "缺少 reference_tool_calls，无法计算步骤效率。");
            }
            int expectedCount = expected.size();
            int actualCount = actual.size();
            if (actualCount == 0) {
                return new MetricResult(0D, "期望 " + expectedCount + " 个工具步骤，但实际没有调用工具。");
            }
            double score;
            if (actualCount == expectedCount) {
                score = 1D;
            } else if (actualCount > expectedCount) {
                score = expectedCount / (double) actualCount;
            } else {
                score = actualCount / (double) expectedCount;
            }
            return new MetricResult(round4(score), "期望工具步骤 " + expectedCount + " 个，实际工具步骤 "
                    + actualCount + " 个；步骤数量越接近期望越高分。");
        }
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

    private static Set<String> stringSet(Collection<?> collection) {
        Set<String> result = new TreeSet<>();
        for (Object item : collection) {
            result.add(str(item));
        }
        return result;
    }

    private static double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(str(value));
    }

    private static List<Map<String, Object>> asMapList(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    result.add(stringKeyed(map));
                }
            }
        }
        return result;
    }
}
