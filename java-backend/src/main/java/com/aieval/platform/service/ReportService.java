package com.aieval.platform.service;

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

import com.aieval.platform.common.ApiException;
import com.aieval.platform.persistence.DatabaseService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Reporting queries and response shaping.
 *
 * <p>Port of {@code app.api.report}. Every response map is an insertion-ordered
 * {@link LinkedHashMap} matching the field order of the Python Pydantic models.</p>
 */
@Service
public class ReportService {

    private static final BigDecimal DEFAULT_SUMMARY_PASS_THRESHOLD = new BigDecimal("0.7");
    private static final int SCALE = 4;
    private static final RoundingMode ROUNDING = RoundingMode.HALF_EVEN;

    private static final String TASK_NOT_FOUND = "Evaluation task not found";
    private static final String ROW_NOT_FOUND = "Row result not found";
    private static final String SAME_DATASET = "只能对比同一数据集下的评测任务";
    private static final String SAME_SCENARIO = "只能对比同一评测场景下的任务";
    private static final String SAME_METRICS = "只能对比指标集一致的评测任务";

    private static final Set<String> SENSITIVE_FIELD_NAMES = Set.of(
            "authorization", "api_key", "apikey", "api-key", "access_token",
            "refresh_token", "secret", "password");

    private static final String KEY_ID = "id";
    private static final String KEY_NAME = "name";
    private static final String KEY_STATUS = "status";
    private static final String KEY_SCORE = "score";
    private static final String KEY_PASS_RATE = "pass_rate";
    private static final String KEY_PASS_THRESHOLD = "pass_threshold";
    private static final String KEY_EFFECTIVE_THRESHOLD = "effective_pass_threshold";
    private static final String KEY_ERROR = "error";
    private static final String KEY_TASK_ERROR = "error_message";
    private static final String KEY_IS_PASS = "is_pass";
    private static final String KEY_DATASET_ROW_ID = "dataset_row_id";
    private static final String KEY_ROW_INDEX = "row_index";
    private static final String KEY_METRIC_SCORES = "metric_scores";
    private static final String KEY_MEAN = "mean";
    private static final String KEY_ERROR_COUNT = "error_count";

    private static final List<String> ROW_CHANGE_KEYS = Arrays.asList(
            "new_failures", "fixed", "still_failing", "still_passing",
            "new_errors", "missing_in_current", "missing_in_baseline");

    private static final List<String> REVIEW_FIELDS = Arrays.asList(
            "manual_status", "manual_score", "manual_tags", "manual_note");

    private final DatabaseService db;

    public ReportService(DatabaseService db) {
        this.db = db;
    }

    /** List evaluation reports with row statistics. */
    public LinkedHashMap<String, Object> listReports(int page, int pageSize, String status,
                                                     String evaluationMode, String keyword) {
        StringBuilder filters = new StringBuilder();
        List<Object> filterArgs = new ArrayList<>();
        if (hasText(status)) {
            filters.append(" AND status = ?");
            filterArgs.add(status);
        }
        if (hasText(evaluationMode)) {
            filters.append(" AND evaluation_mode = ?");
            filterArgs.add(evaluationMode);
        }
        if (hasText(keyword)) {
            filters.append(" AND lower(name) LIKE lower(?)");
            filterArgs.add("%" + keyword.strip() + "%");
        }
        long total = db.count("SELECT COUNT(*) FROM eval_tasks WHERE 1=1" + filters, filterArgs.toArray());
        List<Object> queryArgs = new ArrayList<>(filterArgs);
        queryArgs.add(pageSize);
        queryArgs.add((long) (page - 1) * pageSize);
        List<Map<String, Object>> tasks = db.query(
                "SELECT * FROM eval_tasks WHERE 1=1" + filters + " ORDER BY created_at DESC LIMIT ? OFFSET ?",
                queryArgs.toArray());

        List<Object> taskIds = new ArrayList<>();
        for (Map<String, Object> task : tasks) {
            taskIds.add(task.get(KEY_ID));
        }
        Map<Object, Map<String, Object>> rowStats = loadReportRowStats(taskIds);
        Map<Object, String> datasetNames = loadNameMap("datasets");
        Map<Object, String> scenarioNames = loadNameMap("eval_scenarios");
        Map<Object, String> endpointNames = loadNameMap("endpoint_targets");

        List<Object> items = new ArrayList<>();
        for (Map<String, Object> task : tasks) {
            Map<String, Object> stats = rowStats.getOrDefault(task.get(KEY_ID), new LinkedHashMap<>());
            int totalCount = toInt(stats.get("total_count"));
            int passCount = toInt(stats.get("pass_count"));
            int failCount = toInt(stats.get("fail_count"));
            int errorCount = toInt(stats.get("error_count"));
            double passRate = totalCount == 0 ? 0D : passCount / (double) totalCount;
            Map<String, Object> snapshot = asMap(task.get("scenario_snapshot"));
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("eval_id", task.get(KEY_ID));
            item.put("task_name", task.get(KEY_NAME));
            item.put("dataset_id", task.get("dataset_id"));
            item.put("dataset_name", datasetNames.get(task.get("dataset_id")));
            item.put("scenario_id", task.get("scenario_id"));
            item.put("scenario_name", firstTruthy(snapshot.get(KEY_NAME), scenarioNames.get(task.get("scenario_id"))));
            String evaluationModeValue = str(task.get("evaluation_mode"));
            item.put("evaluation_mode", evaluationModeValue.isEmpty() ? "offline" : evaluationModeValue);
            item.put("endpoint_target_id", task.get("endpoint_target_id"));
            item.put("endpoint_name", endpointNames.get(task.get("endpoint_target_id")));
            item.put(KEY_STATUS, task.get(KEY_STATUS));
            item.put("total_count", totalCount);
            item.put("pass_count", passCount);
            item.put("fail_count", failCount);
            item.put("error_count", errorCount);
            item.put(KEY_PASS_RATE, round4(passRate));
            item.put("progress", nullToZero(task.get("progress")));
            item.put("completed_rows", nullToZero(task.get("completed_rows")));
            item.put("total_rows", task.get("total_rows"));
            item.put(KEY_TASK_ERROR, task.get(KEY_TASK_ERROR));
            item.put("created_at", task.get("created_at"));
            item.put("started_at", task.get("started_at"));
            item.put("finished_at", task.get("finished_at"));
            items.add(item);
        }
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        result.put("items", items);
        return result;
    }

    /** Aggregated report summary for one evaluation task. */
    public LinkedHashMap<String, Object> getSummary(long evalId) {
        Map<String, Object> task = requireTask(evalId);
        List<Map<String, Object>> rowResults = db.query(
                "SELECT * FROM eval_row_results WHERE eval_task_id = ?", evalId);
        int totalCount = rowResults.size();
        int passCount = 0;
        int failCount = 0;
        int errorCount = 0;
        int reviewedCount = 0;
        int manualPassCount = 0;
        int manualFailCount = 0;
        int manualNeedsFixCount = 0;
        int manualNeedsReviewCount = 0;
        for (Map<String, Object> row : rowResults) {
            if (isPassTrue(row.get(KEY_IS_PASS))) {
                passCount++;
            }
            if (isPassFalse(row.get(KEY_IS_PASS))) {
                failCount++;
            }
            if (row.get(KEY_ERROR) != null) {
                errorCount++;
            }
            Object manualStatus = row.get("manual_status");
            if (manualStatus != null) {
                reviewedCount++;
                String status = str(manualStatus);
                if ("pass".equals(status)) {
                    manualPassCount++;
                } else if ("fail".equals(status)) {
                    manualFailCount++;
                } else if ("needs_fix".equals(status)) {
                    manualNeedsFixCount++;
                } else if ("needs_review".equals(status)) {
                    manualNeedsReviewCount++;
                }
            }
        }
        LinkedHashMap<String, Object> manualReviewSummary = new LinkedHashMap<>();
        manualReviewSummary.put("reviewed_count", reviewedCount);
        manualReviewSummary.put("manual_pass_count", manualPassCount);
        manualReviewSummary.put("manual_fail_count", manualFailCount);
        manualReviewSummary.put("manual_needs_fix_count", manualNeedsFixCount);
        manualReviewSummary.put("manual_needs_review_count", manualNeedsReviewCount);

        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("eval_task", buildEvalTaskResponse(task));
        result.put("total_count", totalCount);
        result.put("pass_count", passCount);
        result.put("fail_count", failCount);
        result.put("error_count", errorCount);
        result.put(KEY_PASS_RATE, round4(totalCount == 0 ? 0D : passCount / (double) totalCount));
        result.put("metric_summary", normalizeMetricSummary(task.get("summary_scores"), rowResults));
        result.put("manual_review_summary", manualReviewSummary);
        return result;
    }

    /** Paginated row results for one evaluation task. */
    public LinkedHashMap<String, Object> getRows(long evalId, int page, int pageSize, String status) {
        requireTask(evalId);
        StringBuilder filters = new StringBuilder("eval_task_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(evalId);
        if ("pass".equals(status)) {
            filters.append(" AND is_pass = 1");
        } else if ("fail".equals(status)) {
            filters.append(" AND is_pass = 0");
        } else if ("error".equals(status)) {
            filters.append(" AND error IS NOT NULL");
        }
        long total = db.count("SELECT COUNT(*) FROM eval_row_results WHERE " + filters, args.toArray());
        List<Object> queryArgs = new ArrayList<>(args);
        queryArgs.add(pageSize);
        queryArgs.add((long) (page - 1) * pageSize);
        List<Map<String, Object>> rows = db.query(
                "SELECT * FROM eval_row_results WHERE " + filters + " ORDER BY row_index LIMIT ? OFFSET ?",
                queryArgs.toArray());
        List<Object> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(buildRowResultResponse(row));
        }
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        result.put("items", items);
        return result;
    }

    /** Detail of one row result. */
    public LinkedHashMap<String, Object> getRowDetail(long evalId, long rowId) {
        return buildRowResultResponse(requireRow(evalId, rowId));
    }

    /** Apply a manual review to one row result. */
    public LinkedHashMap<String, Object> reviewRow(long evalId, long rowId, Map<String, Object> payload) {
        requireRow(evalId, rowId);
        Map<String, Object> data = new LinkedHashMap<>();
        if (payload != null) {
            for (String field : REVIEW_FIELDS) {
                if (payload.containsKey(field)) {
                    data.put(field, payload.get(field));
                }
            }
        }
        data.put("reviewed_at", data.isEmpty() ? null : LocalDateTime.now(ZoneOffset.UTC));
        db.update("eval_row_results", data, "eval_task_id = ? AND id = ?", evalId, rowId);
        return buildRowResultResponse(requireRow(evalId, rowId));
    }

    /** Compare two reports on the same dataset, scenario and metric set. */
    public LinkedHashMap<String, Object> compareReport(long evalId, long baselineEvalId) {
        Map<String, Object> current = requireTask(evalId);
        Map<String, Object> baseline = requireTask(baselineEvalId);
        validateComparable(current, baseline);

        List<Map<String, Object>> currentRows = db.query(
                "SELECT * FROM eval_row_results WHERE eval_task_id = ?", evalId);
        List<Map<String, Object>> baselineRows = db.query(
                "SELECT * FROM eval_row_results WHERE eval_task_id = ?", baselineEvalId);
        Map<Long, Map<String, Object>> currentByRow = indexByDatasetRow(currentRows);
        Map<Long, Map<String, Object>> baselineByRow = indexByDatasetRow(baselineRows);
        Set<Long> allRowIds = new TreeSet<>();
        allRowIds.addAll(currentByRow.keySet());
        allRowIds.addAll(baselineByRow.keySet());

        Map<String, List<Object>> rowChanges = new LinkedHashMap<>();
        for (String key : ROW_CHANGE_KEYS) {
            rowChanges.put(key, new ArrayList<>());
        }
        for (Long datasetRowId : allRowIds) {
            Map<String, Object> currentRow = currentByRow.get(datasetRowId);
            Map<String, Object> baselineRow = baselineByRow.get(datasetRowId);
            LinkedHashMap<String, Object> item = buildRowCompareItem(currentRow, baselineRow);
            if (currentRow == null) {
                rowChanges.get("missing_in_current").add(item);
                continue;
            }
            if (baselineRow == null) {
                rowChanges.get("missing_in_baseline").add(item);
                continue;
            }
            if (currentRow.get(KEY_ERROR) != null && baselineRow.get(KEY_ERROR) == null) {
                rowChanges.get("new_errors").add(item);
            } else if (isPassTrue(baselineRow.get(KEY_IS_PASS)) && isPassFalse(currentRow.get(KEY_IS_PASS))) {
                rowChanges.get("new_failures").add(item);
            } else if (isPassFalse(baselineRow.get(KEY_IS_PASS)) && isPassTrue(currentRow.get(KEY_IS_PASS))) {
                rowChanges.get("fixed").add(item);
            } else if (isPassFalse(baselineRow.get(KEY_IS_PASS)) && isPassFalse(currentRow.get(KEY_IS_PASS))) {
                rowChanges.get("still_failing").add(item);
            } else if (isPassTrue(baselineRow.get(KEY_IS_PASS)) && isPassTrue(currentRow.get(KEY_IS_PASS))) {
                rowChanges.get("still_passing").add(item);
            }
        }

        int currentTotal = currentRows.size();
        int baselineTotal = baselineRows.size();
        int currentPass = countPass(currentRows);
        int baselinePass = countPass(baselineRows);
        int currentFail = countFail(currentRows);
        int baselineFail = countFail(baselineRows);
        int currentErrors = countErrors(currentRows);
        int baselineErrors = countErrors(baselineRows);
        double currentPassRate = currentTotal == 0 ? 0D : currentPass / (double) currentTotal;
        double baselinePassRate = baselineTotal == 0 ? 0D : baselinePass / (double) baselineTotal;

        LinkedHashMap<String, Object> summaryDelta = new LinkedHashMap<>();
        summaryDelta.put("current_pass_rate", round4(currentPassRate));
        summaryDelta.put("baseline_pass_rate", round4(baselinePassRate));
        summaryDelta.put("pass_rate_delta", round4(currentPassRate - baselinePassRate));
        summaryDelta.put("current_fail_count", currentFail);
        summaryDelta.put("baseline_fail_count", baselineFail);
        summaryDelta.put("fail_count_delta", currentFail - baselineFail);
        summaryDelta.put("current_error_count", currentErrors);
        summaryDelta.put("baseline_error_count", baselineErrors);
        summaryDelta.put("error_count_delta", currentErrors - baselineErrors);

        Map<String, Object> currentSummary = normalizeMetricSummary(current.get("summary_scores"), currentRows);
        Map<String, Object> baselineSummary = normalizeMetricSummary(baseline.get("summary_scores"), baselineRows);
        List<String> metricNames = metricNamesFromSnapshot(current.get("scenario_snapshot"));
        List<Object> metricDeltas = new ArrayList<>();
        for (String metricName : metricNames) {
            metricDeltas.add(buildMetricDelta(metricName,
                    asMap(currentSummary.get(metricName)), asMap(baselineSummary.get(metricName))));
        }

        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("current_eval", buildEvalTaskResponse(current));
        result.put("baseline_eval", buildEvalTaskResponse(baseline));
        result.put("summary_delta", summaryDelta);
        result.put("metric_deltas", metricDeltas);
        result.put("row_changes", rowChanges);
        return result;
    }

    private Map<Object, Map<String, Object>> loadReportRowStats(Collection<Object> taskIds) {
        Map<Object, Map<String, Object>> result = new LinkedHashMap<>();
        if (taskIds.isEmpty()) {
            return result;
        }
        String placeholders = String.join(",", Collections.nCopies(taskIds.size(), "?"));
        String sql = "SELECT eval_task_id, COUNT(*) AS total_count, "
                + "SUM(CASE WHEN is_pass = 1 THEN 1 ELSE 0 END) AS pass_count, "
                + "SUM(CASE WHEN is_pass = 0 THEN 1 ELSE 0 END) AS fail_count, "
                + "SUM(CASE WHEN error IS NOT NULL THEN 1 ELSE 0 END) AS error_count "
                + "FROM eval_row_results WHERE eval_task_id IN (" + placeholders + ") GROUP BY eval_task_id";
        for (Map<String, Object> row : db.query(sql, taskIds.toArray())) {
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("total_count", row.get("total_count"));
            stats.put("pass_count", row.get("pass_count"));
            stats.put("fail_count", row.get("fail_count"));
            stats.put("error_count", row.get("error_count"));
            result.put(row.get("eval_task_id"), stats);
        }
        return result;
    }

    private Map<Object, String> loadNameMap(String table) {
        Map<Object, String> result = new LinkedHashMap<>();
        for (Map<String, Object> row : db.query("SELECT id, name FROM " + table)) {
            result.put(row.get(KEY_ID), row.get(KEY_NAME) == null ? null : str(row.get(KEY_NAME)));
        }
        return result;
    }

    private LinkedHashMap<String, Object> buildEvalTaskResponse(Map<String, Object> task) {
        LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        item.put(KEY_ID, task.get(KEY_ID));
        item.put(KEY_NAME, task.get(KEY_NAME));
        item.put("dataset_id", task.get("dataset_id"));
        item.put("scenario_id", task.get("scenario_id"));
        item.put("llm_config_id", task.get("llm_config_id"));
        item.put(KEY_STATUS, task.get(KEY_STATUS));
        item.put("progress", nullToZero(task.get("progress")));
        item.put("total_rows", task.get("total_rows"));
        item.put("completed_rows", nullToZero(task.get("completed_rows")));
        item.put("summary_scores", task.get("summary_scores"));
        item.put(KEY_TASK_ERROR, task.get(KEY_TASK_ERROR));
        item.put("started_at", task.get("started_at"));
        item.put("finished_at", task.get("finished_at"));
        item.put("created_at", task.get("created_at"));
        item.put("scenario_snapshot", task.get("scenario_snapshot"));
        item.put("evaluation_mode", task.get("evaluation_mode") == null ? "offline" : task.get("evaluation_mode"));
        item.put("endpoint_target_id", task.get("endpoint_target_id"));
        item.put("target_config", redactSensitiveMapping(task.get("target_config")));
        item.put("response_mapping", task.get("response_mapping"));
        item.put("result_save_mode", task.get("result_save_mode"));

        Map<String, Object> dataset = db.queryOne(
                "SELECT id, name, sample_type, row_count FROM datasets WHERE id = ?", task.get("dataset_id"));
        LinkedHashMap<String, Object> datasetBrief = null;
        if (dataset != null) {
            datasetBrief = new LinkedHashMap<>();
            datasetBrief.put(KEY_ID, dataset.get(KEY_ID));
            datasetBrief.put(KEY_NAME, dataset.get(KEY_NAME));
            datasetBrief.put("sample_type", dataset.get("sample_type"));
            datasetBrief.put("row_count", dataset.get("row_count"));
        }
        Map<String, Object> scenario = db.queryOne(
                "SELECT id, name, scene_type FROM eval_scenarios WHERE id = ?", task.get("scenario_id"));
        LinkedHashMap<String, Object> scenarioBrief = null;
        if (scenario != null) {
            scenarioBrief = new LinkedHashMap<>();
            scenarioBrief.put(KEY_ID, scenario.get(KEY_ID));
            scenarioBrief.put(KEY_NAME, scenario.get(KEY_NAME));
            scenarioBrief.put("scene_type", scenario.get("scene_type"));
        }
        Map<String, Object> llmConfig = db.queryOne(
                "SELECT id, name, model_name FROM llm_configs WHERE id = ?", task.get("llm_config_id"));
        LinkedHashMap<String, Object> llmBrief = null;
        if (llmConfig != null) {
            llmBrief = new LinkedHashMap<>();
            llmBrief.put(KEY_ID, llmConfig.get(KEY_ID));
            llmBrief.put(KEY_NAME, llmConfig.get(KEY_NAME));
            llmBrief.put("model_name", llmConfig.get("model_name"));
        }
        item.put("dataset", datasetBrief);
        item.put("scenario", scenarioBrief);
        item.put("llm_config", llmBrief);
        return item;
    }

    private LinkedHashMap<String, Object> buildRowResultResponse(Map<String, Object> row) {
        LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        item.put(KEY_ID, row.get(KEY_ID));
        item.put("eval_task_id", row.get("eval_task_id"));
        item.put(KEY_ROW_INDEX, row.get(KEY_ROW_INDEX));
        item.put(KEY_METRIC_SCORES, row.get(KEY_METRIC_SCORES));
        item.put("endpoint_trace", row.get("endpoint_trace"));
        item.put(KEY_IS_PASS, toBoolean(row.get(KEY_IS_PASS)));
        item.put("execution_time_ms", row.get("execution_time_ms"));
        item.put(KEY_ERROR, row.get(KEY_ERROR));
        item.put("manual_status", row.get("manual_status"));
        item.put("manual_score", row.get("manual_score"));
        item.put("manual_tags", row.get("manual_tags"));
        item.put("manual_note", row.get("manual_note"));
        item.put("reviewed_at", row.get("reviewed_at"));
        item.put("dataset_row", buildDatasetRowResponse(row.get(KEY_DATASET_ROW_ID)));
        item.put("created_at", row.get("created_at"));
        return item;
    }

    private LinkedHashMap<String, Object> buildDatasetRowResponse(Object datasetRowId) {
        Map<String, Object> row = db.queryOne("SELECT * FROM dataset_rows WHERE id = ?", datasetRowId);
        LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        if (row == null) {
            return item;
        }
        item.put(KEY_ID, row.get(KEY_ID));
        item.put("dataset_id", row.get("dataset_id"));
        item.put(KEY_ROW_INDEX, row.get(KEY_ROW_INDEX));
        item.put("data", row.get("data"));
        item.put("created_at", row.get("created_at"));
        return item;
    }

    private Map<String, Object> normalizeMetricSummary(Object rawSummary, List<Map<String, Object>> rowResults) {
        Map<String, Object> source = asMap(rawSummary);
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            normalized.put(entry.getKey(), new LinkedHashMap<>(asMap(entry.getValue())));
        }
        for (Map.Entry<String, Object> entry : normalized.entrySet()) {
            Map<String, Object> info = asMap(entry.getValue());
            if (info.get(KEY_PASS_RATE) != null) {
                continue;
            }
            Object threshold = info.get(KEY_EFFECTIVE_THRESHOLD);
            if (threshold == null) {
                threshold = info.get(KEY_PASS_THRESHOLD);
            }
            if (threshold == null) {
                threshold = DEFAULT_SUMMARY_PASS_THRESHOLD.doubleValue();
            }
            List<Double> values = new ArrayList<>();
            for (Map<String, Object> row : rowResults) {
                Map<String, Object> metricScores = asMap(row.get(KEY_METRIC_SCORES));
                Object raw = metricScores.get(entry.getKey());
                Object score = raw instanceof Map<?, ?> rawMap ? rawMap.get(KEY_SCORE) : raw;
                if (score == null) {
                    continue;
                }
                values.add(numericScore(score));
            }
            if (values.isEmpty()) {
                info.put(KEY_PASS_RATE, null);
                continue;
            }
            int passCount = 0;
            for (double value : values) {
                if (value >= toDouble(threshold)) {
                    passCount++;
                }
            }
            info.put(KEY_PASS_RATE, round4(passCount / (double) values.size()));
            info.put(KEY_EFFECTIVE_THRESHOLD, threshold);
        }
        return normalized;
    }

    private Map<Long, Map<String, Object>> indexByDatasetRow(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            result.put(toLong(row.get(KEY_DATASET_ROW_ID)), row);
        }
        return result;
    }

    private LinkedHashMap<String, Object> buildRowCompareItem(Map<String, Object> currentRow,
                                                              Map<String, Object> baselineRow) {
        Map<String, Object> row = currentRow == null ? baselineRow : currentRow;
        Set<String> metricNames = new TreeSet<>();
        metricNames.addAll(asMap(currentRow == null ? null : currentRow.get(KEY_METRIC_SCORES)).keySet());
        metricNames.addAll(asMap(baselineRow == null ? null : baselineRow.get(KEY_METRIC_SCORES)).keySet());
        Map<String, Object> metricDeltas = new LinkedHashMap<>();
        for (String metric : metricNames) {
            Object currentScore = scoreValue(currentRow, metric);
            Object baselineScore = scoreValue(baselineRow, metric);
            Double currentNumeric = numericScoreOrNull(currentScore);
            Double baselineNumeric = numericScoreOrNull(baselineScore);
            Map<String, Object> delta = new LinkedHashMap<>();
            delta.put("current_score", currentScore);
            delta.put("baseline_score", baselineScore);
            delta.put("delta", currentNumeric == null || baselineNumeric == null
                    ? null : round4(currentNumeric - baselineNumeric));
            metricDeltas.put(metric, delta);
        }
        LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        item.put(KEY_DATASET_ROW_ID, row.get(KEY_DATASET_ROW_ID));
        item.put(KEY_ROW_INDEX, row.get(KEY_ROW_INDEX));
        item.put("current_result_id", currentRow == null ? null : currentRow.get(KEY_ID));
        item.put("baseline_result_id", baselineRow == null ? null : baselineRow.get(KEY_ID));
        item.put("current_status", rowStatus(currentRow));
        item.put("baseline_status", rowStatus(baselineRow));
        item.put("metric_deltas", metricDeltas);
        item.put("dataset_row", buildDatasetRowResponse(row.get(KEY_DATASET_ROW_ID)));
        return item;
    }

    private LinkedHashMap<String, Object> buildMetricDelta(String metric, Map<String, Object> current,
                                                           Map<String, Object> baseline) {
        LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        item.put("metric", metric);
        item.put("current_mean", current.get(KEY_MEAN));
        item.put("baseline_mean", baseline.get(KEY_MEAN));
        item.put("mean_delta", delta(current.get(KEY_MEAN), baseline.get(KEY_MEAN)));
        item.put("current_pass_rate", current.get(KEY_PASS_RATE));
        item.put("baseline_pass_rate", baseline.get(KEY_PASS_RATE));
        item.put("pass_rate_delta", delta(current.get(KEY_PASS_RATE), baseline.get(KEY_PASS_RATE)));
        item.put("current_error_count", toInt(current.get(KEY_ERROR_COUNT)));
        item.put("baseline_error_count", toInt(baseline.get(KEY_ERROR_COUNT)));
        return item;
    }

    private static Object delta(Object current, Object baseline) {
        if (current == null || baseline == null) {
            return null;
        }
        return round4(toDouble(current) - toDouble(baseline));
    }

    private static String rowStatus(Map<String, Object> row) {
        if (row == null) {
            return null;
        }
        if (row.get(KEY_ERROR) != null) {
            return "error";
        }
        if (isPassTrue(row.get(KEY_IS_PASS))) {
            return "pass";
        }
        if (isPassFalse(row.get(KEY_IS_PASS))) {
            return "fail";
        }
        return "unknown";
    }

    private static Object scoreValue(Map<String, Object> row, String metric) {
        if (row == null) {
            return null;
        }
        Map<String, Object> metricScores = asMap(row.get(KEY_METRIC_SCORES));
        Object raw = metricScores.get(metric);
        return raw instanceof Map<?, ?> rawMap ? rawMap.get(KEY_SCORE) : raw;
    }

    private static double numericScore(Object score) {
        Double value = numericScoreOrNull(score);
        if (value == null) {
            throw new IllegalArgumentException("Unsupported score value: " + score);
        }
        return value;
    }

    private static Double numericScoreOrNull(Object score) {
        if (score == null) {
            return null;
        }
        if (score instanceof String text) {
            return Arrays.asList("pass", "yes", "true", "1").contains(text.toLowerCase(Locale.ROOT)) ? 1D : 0D;
        }
        if (score instanceof Number number) {
            return number.doubleValue();
        }
        if (score instanceof Boolean bool) {
            return bool ? 1D : 0D;
        }
        return null;
    }

    private static List<String> metricNamesFromSnapshot(Object rawSnapshot) {
        List<String> names = new ArrayList<>();
        Map<String, Object> snapshot = asMap(rawSnapshot);
        Object rawMetrics = snapshot.get("metrics");
        if (!(rawMetrics instanceof List<?> metrics)) {
            return names;
        }
        for (Object rawMetric : metrics) {
            Map<String, Object> metric = asMap(rawMetric);
            Object name = asMap(metric.get("metric_definition")).get(KEY_NAME);
            if (name != null) {
                names.add(str(name));
            }
        }
        return names;
    }

    private static void validateComparable(Map<String, Object> current, Map<String, Object> baseline) {
        if (!Objects.equals(current.get("dataset_id"), baseline.get("dataset_id"))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, SAME_DATASET);
        }
        if (!Objects.equals(current.get("scenario_id"), baseline.get("scenario_id"))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, SAME_SCENARIO);
        }
        Set<String> currentMetrics = new LinkedHashSet<>(metricNamesFromSnapshot(current.get("scenario_snapshot")));
        Set<String> baselineMetrics = new LinkedHashSet<>(metricNamesFromSnapshot(baseline.get("scenario_snapshot")));
        if (!currentMetrics.equals(baselineMetrics)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, SAME_METRICS);
        }
    }

    private Map<String, Object> requireTask(long evalId) {
        Map<String, Object> task = db.queryOne("SELECT * FROM eval_tasks WHERE id = ?", evalId);
        if (task == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, TASK_NOT_FOUND);
        }
        return task;
    }

    private Map<String, Object> requireRow(long evalId, long rowId) {
        Map<String, Object> row = db.queryOne(
                "SELECT * FROM eval_row_results WHERE eval_task_id = ? AND id = ?", evalId, rowId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, ROW_NOT_FOUND);
        }
        return row;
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
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String normalized = key.toLowerCase(Locale.ROOT).replace("-", "_");
            if (SENSITIVE_FIELD_NAMES.contains(normalized)) {
                result.put(key, null);
                String masked = maskSecret(entry.getValue());
                if (!masked.isEmpty()) {
                    result.put(key + "_masked", masked);
                }
                continue;
            }
            result.put(key, redactSensitiveMapping(entry.getValue()));
        }
        return result;
    }

    private static String maskSecret(Object value) {
        String secret = value == null ? "" : String.valueOf(value);
        if (secret.isEmpty()) {
            return "";
        }
        return secret.length() > 16
                ? secret.substring(0, 8) + "****" + secret.substring(secret.length() - 4)
                : "****";
    }

    private static int countPass(List<Map<String, Object>> rows) {
        int count = 0;
        for (Map<String, Object> row : rows) {
            if (isPassTrue(row.get(KEY_IS_PASS))) {
                count++;
            }
        }
        return count;
    }

    private static int countFail(List<Map<String, Object>> rows) {
        int count = 0;
        for (Map<String, Object> row : rows) {
            if (isPassFalse(row.get(KEY_IS_PASS))) {
                count++;
            }
        }
        return count;
    }

    private static int countErrors(List<Map<String, Object>> rows) {
        int count = 0;
        for (Map<String, Object> row : rows) {
            if (row.get(KEY_ERROR) != null) {
                count++;
            }
        }
        return count;
    }

    private static boolean isPassTrue(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value instanceof Number number && number.intValue() == 1;
    }

    private static boolean isPassFalse(Object value) {
        if (value instanceof Boolean bool) {
            return !bool;
        }
        return value instanceof Number number && number.intValue() == 0;
    }

    private static Boolean toBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(str(value));
    }

    private static Object nullToZero(Object value) {
        return value == null ? 0 : value;
    }

    private static boolean hasText(String value) {
        return value != null && !value.strip().isEmpty();
    }

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(SCALE, ROUNDING).doubleValue();
    }

    private static int toInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private static double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(String.valueOf(value));
    }

    private static Object firstTruthy(Object first, Object second) {
        return first == null || (first instanceof String text && text.isEmpty()) ? second : first;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return new LinkedHashMap<>();
    }
}
