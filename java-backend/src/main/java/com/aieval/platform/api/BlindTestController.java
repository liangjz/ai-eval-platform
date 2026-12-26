package com.aieval.platform.api;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.engine.BlindTestEngine;
import com.aieval.platform.integration.EndpointInvoker;
import com.aieval.platform.integration.OpenAiCompatibleClient;
import com.aieval.platform.persistence.DatabaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Blind A/B test endpoints ported from {@code backend/app/api/blind_test.py}.
 */
@RestController
@RequestMapping("/api/blind-tests")
public class BlindTestController {

    private static final Logger LOGGER = LoggerFactory.getLogger(BlindTestController.class);

    private static final String TASK_TABLE = "blind_test_tasks";
    private static final String ROW_TABLE = "blind_test_row_results";
    private static final String DATASET_TABLE = "datasets";
    private static final String DATA_ROW_TABLE = "dataset_rows";

    private static final String TASK_NOT_FOUND = "Blind test task not found";
    private static final String ROW_NOT_FOUND = "Blind test row not found";
    private static final String DATASET_NOT_FOUND = "Dataset not found";
    private static final String DATASET_NO_ROWS = "数据集暂无样本，无法创建盲测任务";
    private static final String DATASET_NO_USER_INPUT = "盲测数据集必须包含 user_input 字段";
    private static final String TARGET_LLM_REQUIRED = "模型类型的盲测目标必须选择 LLM 配置";
    private static final String TARGET_LLM_MISSING = "盲测引用的 LLM 配置不存在";
    private static final String TARGET_URL_REQUIRED = "接口类型的盲测目标必须填写 URL";

    private static final String STATUS_PENDING = "pending";
    private static final String STATUS_CANCELLED = "cancelled";
    private static final String TARGET_TYPE_LLM = "llm_config";
    private static final String TARGET_TYPE_ENDPOINT = "endpoint";
    private static final String DEFAULT_TRANSPORT_MODE = "json";
    private static final int ANSWER_PREVIEW_LIMIT = 800;
    private static final Set<String> VALID_VOTES = Set.of("left", "right", "tie", "both_bad", "skip");

    private static final List<String> TARGET_FIELDS = Arrays.asList(
            "target_type", "name", "llm_config_id", "endpoint_url", "transport_mode",
            "authorization", "extra_headers", "request_body_template", "response_mode");

    private static final Set<String> SENSITIVE_FIELD_NAMES = Set.of(
            "authorization", "api_key", "apikey", "api-key", "access_token",
            "refresh_token", "secret", "password");

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final DatabaseService db;
    private final BlindTestEngine blindTestEngine;
    private final TaskExecutor taskExecutor;
    private final EndpointInvoker endpointInvoker = new EndpointInvoker();

    public BlindTestController(DatabaseService db,
                               BlindTestEngine blindTestEngine,
                               @Qualifier("taskExecutor") TaskExecutor taskExecutor) {
        this.db = db;
        this.blindTestEngine = blindTestEngine;
        this.taskExecutor = taskExecutor;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> task : db.query(
                "SELECT * FROM " + TASK_TABLE + " ORDER BY created_at DESC")) {
            response.add(toTaskResponse(task));
        }
        return response;
    }

    @PostMapping("/test-target")
    public Map<String, Object> testTarget(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("test_question");
            validateBlindTarget(check, payload, "target");
        });
        try {
            Map<String, Object> target = validateTarget(asMap(payload.get("target")));
            String question = str(payload.get("test_question"));
            String answer = answerTarget(target, question);
            return testResponse(true, "Target reachable",
                    answer.substring(0, Math.min(ANSWER_PREVIEW_LIMIT, answer.length())));
        } catch (Exception exception) {
            LOGGER.warn("Blind test target probe failed", exception);
            String message = exception.getMessage() == null ? exception.toString() : exception.getMessage();
            return testResponse(false, message, null);
        }
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.integer("dataset_id");
            check.optionalInteger("sample_limit");
            validateBlindTarget(check, payload, "target_a");
            validateBlindTarget(check, payload, "target_b");
        });
        long datasetId = ApiSupport.longValue(payload.get("dataset_id"), 0L);
        Map<String, Object> dataset = db.queryOne(
                "SELECT * FROM " + DATASET_TABLE + " WHERE id = ?", datasetId);
        if (dataset == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, DATASET_NOT_FOUND);
        }
        Set<String> fieldNames = new java.util.HashSet<>();
        Object rawSchema = dataset.get("field_schema");
        if (rawSchema instanceof List<?> schema) {
            for (Object field : schema) {
                if (field instanceof Map<?, ?> fieldMap && fieldMap.get("name") != null) {
                    fieldNames.add(String.valueOf(fieldMap.get("name")));
                }
            }
        }
        if (!fieldNames.contains("user_input")) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, DATASET_NO_USER_INPUT);
        }
        List<Map<String, Object>> rows = db.query(
                "SELECT * FROM " + DATA_ROW_TABLE + " WHERE dataset_id = ? ORDER BY row_index ASC", datasetId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, DATASET_NO_ROWS);
        }
        int sampleLimit = ApiSupport.intValue(payload.get("sample_limit"), 0);
        List<Map<String, Object>> selectedRows = sampleLimit > 0
                ? new ArrayList<>(rows.subList(0, Math.min(sampleLimit, rows.size()))) : rows;
        Map<String, Object> targetA = validateTarget(asMap(payload.get("target_a")));
        Map<String, Object> targetB = validateTarget(asMap(payload.get("target_b")));

        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("dataset_id", datasetId);
        values.put("status", STATUS_PENDING);
        values.put("progress", 0D);
        values.put("total_rows", selectedRows.size());
        values.put("completed_rows", 0);
        values.put("voted_rows", 0);
        values.put("sample_limit", payload.get("sample_limit"));
        values.put("target_a", targetA);
        values.put("target_b", targetB);
        values.put("error_message", null);
        values.put("logs", "");
        values.put("summary", null);
        values.put("started_at", null);
        values.put("finished_at", null);
        values.put("created_at", LocalDateTime.now(ZoneOffset.UTC));
        long taskId = db.insert(TASK_TABLE, values);

        for (Map<String, Object> row : selectedRows) {
            long rowId = ApiSupport.longValue(row.get("id"), 0L);
            Map<String, Object> rowValues = ApiSupport.linkedMap();
            rowValues.put("blind_test_task_id", taskId);
            rowValues.put("dataset_row_id", rowId);
            rowValues.put("row_index", row.get("row_index"));
            rowValues.put("answer_a", null);
            rowValues.put("answer_b", null);
            rowValues.put("answer_a_error", null);
            rowValues.put("answer_b_error", null);
            rowValues.put("display_order", (taskId + rowId) % 2 == 0
                    ? List.of("a", "b") : List.of("b", "a"));
            rowValues.put("vote", null);
            rowValues.put("vote_note", null);
            rowValues.put("voted_at", null);
            rowValues.put("created_at", LocalDateTime.now(ZoneOffset.UTC));
            db.insert(ROW_TABLE, rowValues);
        }
        taskExecutor.execute(() -> blindTestEngine.runBlindTest(taskId));
        return ResponseEntity.status(HttpStatus.CREATED).body(toTaskResponse(findTask(taskId)));
    }

    @GetMapping("/{taskId}")
    public Map<String, Object> get(@PathVariable("taskId") long taskId) {
        return toTaskResponse(findTask(taskId));
    }

    @GetMapping("/{taskId}/summary")
    public Map<String, Object> summary(@PathVariable("taskId") long taskId) {
        findTask(taskId);
        Map<String, Object> summary = summarizeVotes(taskId);
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("summary", summary);
        db.update(TASK_TABLE, values, "id = ?", taskId);
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("blind_test_task", toTaskResponse(findTask(taskId)));
        response.putAll(summary);
        return response;
    }

    @GetMapping("/{taskId}/rows")
    public Map<String, Object> rows(@PathVariable("taskId") long taskId,
                                    @RequestParam(value = "page", defaultValue = "1") int page,
                                    @RequestParam(value = "page_size", defaultValue = "20") int pageSize,
                                    @RequestParam(value = "status", required = false) String status) {
        findTask(taskId);
        validatePagination(page, pageSize);
        StringBuilder filter = new StringBuilder("blind_test_task_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        if ("pending_vote".equals(status)) {
            filter.append(" AND vote IS NULL");
        } else if ("voted".equals(status)) {
            filter.append(" AND vote IS NOT NULL");
        } else if ("ready".equals(status)) {
            filter.append(" AND (answer_a IS NOT NULL OR answer_b IS NOT NULL)");
        }
        long total = db.count("SELECT COUNT(*) FROM " + ROW_TABLE + " WHERE " + filter, args.toArray());
        List<Object> queryArgs = new ArrayList<>(args);
        queryArgs.add(pageSize);
        queryArgs.add((long) (page - 1) * pageSize);
        List<Object> items = new ArrayList<>();
        for (Map<String, Object> row : db.query(
                "SELECT * FROM " + ROW_TABLE + " WHERE " + filter + " ORDER BY row_index ASC LIMIT ? OFFSET ?",
                queryArgs.toArray())) {
            items.add(toRowResponse(row));
        }
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("total", total);
        response.put("page", page);
        response.put("page_size", pageSize);
        response.put("items", items);
        return response;
    }

    @PostMapping("/{taskId}/rows/{rowId}/vote")
    public Map<String, Object> vote(@PathVariable("taskId") long taskId,
                                    @PathVariable("rowId") long rowId,
                                    @RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.literal("vote", "'left' or 'right' or 'tie' or 'both_bad' or 'skip'",
                    "left", "right", "tie", "both_bad", "skip");
            check.optionalStr("vote_note");
        });
        Map<String, Object> row = db.queryOne(
                "SELECT * FROM " + ROW_TABLE + " WHERE blind_test_task_id = ? AND id = ?", taskId, rowId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, ROW_NOT_FOUND);
        }
        String vote = str(payload.get("vote"));
        if (!VALID_VOTES.contains(vote)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "vote must be one of left, right, tie, both_bad, skip");
        }
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("vote", vote);
        values.put("vote_note", payload.get("vote_note"));
        values.put("voted_at", LocalDateTime.now(ZoneOffset.UTC));
        db.update(ROW_TABLE, values, "id = ?", rowId);

        long votedRows = db.count("SELECT COUNT(*) FROM " + ROW_TABLE
                + " WHERE blind_test_task_id = ? AND vote IS NOT NULL AND vote <> ?", taskId, "skip");
        Map<String, Object> taskValues = ApiSupport.linkedMap();
        taskValues.put("voted_rows", votedRows);
        taskValues.put("summary", summarizeVotes(taskId));
        db.update(TASK_TABLE, taskValues, "id = ?", taskId);
        return toRowResponse(db.queryOne("SELECT * FROM " + ROW_TABLE + " WHERE id = ?", rowId));
    }

    @PostMapping("/{taskId}/cancel")
    public Map<String, Object> cancel(@PathVariable("taskId") long taskId) {
        findTask(taskId);
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("status", STATUS_CANCELLED);
        values.put("finished_at", LocalDateTime.now(ZoneOffset.UTC));
        db.update(TASK_TABLE, values, "id = ?", taskId);
        return toTaskResponse(findTask(taskId));
    }

    private Map<String, Object> findTask(long taskId) {
        Map<String, Object> task = db.queryOne("SELECT * FROM " + TASK_TABLE + " WHERE id = ?", taskId);
        if (task == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, TASK_NOT_FOUND);
        }
        return task;
    }

    /** BlindTestTargetPayload 的 Pydantic schema 校验(错误并入外部 check)。 */
    private void validateBlindTarget(RequestValidator.Check check, Map<String, Object> payload, String field) {
        Object raw = payload.get(field);
        if (raw == null || !payload.containsKey(field)) {
            check.add("missing", field, "Field required", payload, null);
            return;
        }
        if (!(raw instanceof Map<?, ?> target)) {
            check.add("model_attributes_type", field,
                    "Input should be a valid dictionary or object to extract fields from", raw, null);
            return;
        }
        RequestValidator.Check nested = check.nested(asMap(target), field);
            nested.literal("target_type", "'llm_config' or 'endpoint'", "llm_config", "endpoint");
            nested.str("name");
            nested.optionalInteger("llm_config_id");
            nested.optionalStr("endpoint_url");
            nested.optionalLiteral("transport_mode", "'json' or 'sse'", "json", "sse");
            nested.optionalStr("authorization");
            nested.optionalStr("extra_headers");
            nested.optionalStr("request_body_template");
            nested.optionalLiteral("response_mode", "'answer_only' or 'answer_with_contexts'",
                    "answer_only", "answer_with_contexts");
            check.absorb(nested);
    }

    private Map<String, Object> validateTarget(Map<String, Object> rawPayload) {
        Map<String, Object> target = ApiSupport.linkedMap();
        for (String field : TARGET_FIELDS) {
            target.put(field, rawPayload.get(field));
        }
        String targetType = str(target.get("target_type"));
        if (TARGET_TYPE_LLM.equals(targetType)) {
            long configId = ApiSupport.longValue(target.get("llm_config_id"), 0L);
            if (configId == 0L) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, TARGET_LLM_REQUIRED);
            }
            Map<String, Object> llmConfig = db.queryOne("SELECT * FROM llm_configs WHERE id = ?", configId);
            if (llmConfig == null) {
                throw new ApiException(HttpStatus.NOT_FOUND, TARGET_LLM_MISSING);
            }
            target.put("name", ApiSupport.stringValue(rawPayload.get("name"), str(llmConfig.get("name"))));
        } else {
            if (str(target.get("endpoint_url")).strip().isEmpty()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, TARGET_URL_REQUIRED);
            }
            target.put("name", ApiSupport.stringValue(rawPayload.get("name"), "接口对比对象"));
        }
        return target;
    }

    private String answerTarget(Map<String, Object> target, String question) {
        if (TARGET_TYPE_LLM.equals(str(target.get("target_type")))) {
            long configId = ApiSupport.longValue(target.get("llm_config_id"), 0L);
            Map<String, Object> config = db.queryOne("SELECT * FROM llm_configs WHERE id = ?", configId);
            if (config == null) {
                throw new IllegalStateException(TARGET_LLM_MISSING);
            }
            Map<String, Object> message = ApiSupport.linkedMap();
            message.put("role", "user");
            message.put("content", question);
            String answer = new OpenAiCompatibleClient(new JsonSupport(), config)
                    .chat(List.of(message), false);
            return answer == null ? "" : answer;
        }
        Map<String, Object> config = ApiSupport.linkedMap();
        config.put("endpoint_url", target.get("endpoint_url"));
        config.put("transport_mode", ApiSupport.stringValue(target.get("transport_mode"), DEFAULT_TRANSPORT_MODE));
        config.put("authorization", target.get("authorization") == null ? "" : target.get("authorization"));
        config.put("extra_headers", target.get("extra_headers") == null ? "{}" : target.get("extra_headers"));
        config.put("request_body_template", target.get("request_body_template") == null
                ? "" : target.get("request_body_template"));
        Map<String, Object> rowData = ApiSupport.linkedMap();
        rowData.put("user_input", question);
        Map<String, Object> response = endpointInvoker.invoke(rowData, config);
        Object answer = response.get("answer");
        return answer == null ? "" : str(answer);
    }

    private Map<String, Object> testResponse(boolean success, String message, String answerPreview) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("success", success);
        response.put("message", message);
        response.put("answer_preview", answerPreview);
        return response;
    }

    private Map<String, Object> summarizeVotes(long taskId) {
        List<Map<String, Object>> rows = db.query(
                "SELECT answer_a, answer_b, answer_a_error, answer_b_error, display_order, vote "
                        + "FROM " + ROW_TABLE + " WHERE blind_test_task_id = ?", taskId);
        int total = rows.size();
        int completed = 0;
        int voted = 0;
        int bothBad = 0;
        int ties = 0;
        int modelAWins = 0;
        int modelBWins = 0;
        int noAnswerRows = 0;
        for (Map<String, Object> row : rows) {
            boolean hasAnswerA = !str(row.get("answer_a")).isBlank();
            boolean hasAnswerB = !str(row.get("answer_b")).isBlank();
            if (hasAnswerA || hasAnswerB || !str(row.get("answer_a_error")).isBlank()
                    || !str(row.get("answer_b_error")).isBlank()) {
                completed++;
            }
            String vote = str(row.get("vote"));
            if (!vote.isEmpty() && !"skip".equals(vote)) {
                voted++;
            }
            if ("both_bad".equals(vote)) {
                bothBad++;
            }
            if ("tie".equals(vote)) {
                ties++;
            }
            if (!hasAnswerA && !hasAnswerB) {
                noAnswerRows++;
                continue;
            }
            if (!"left".equals(vote) && !"right".equals(vote)) {
                continue;
            }
            List<Object> displayOrder = OpenAiCompatibleClient.asList(row.get("display_order"));
            String leftSide = displayOrder == null || displayOrder.isEmpty()
                    ? "a" : str(displayOrder.get(0));
            String winner = "left".equals(vote) ? leftSide : ("a".equals(leftSide) ? "b" : "a");
            if ("a".equals(winner)) {
                modelAWins++;
            } else {
                modelBWins++;
            }
        }
        Map<String, Object> summary = ApiSupport.linkedMap();
        summary.put("total_count", total);
        summary.put("completed_count", completed);
        summary.put("voted_count", voted);
        summary.put("pending_vote_count", Math.max(total - voted, 0));
        summary.put("model_a_wins", modelAWins);
        summary.put("model_b_wins", modelBWins);
        summary.put("ties", ties);
        summary.put("both_bad", bothBad);
        summary.put("no_answer_rows", noAnswerRows);
        return summary;
    }

    private Map<String, Object> toTaskResponse(Map<String, Object> task) {
        Map<String, Object> item = ApiSupport.linkedMap();
        item.put("id", task.get("id"));
        item.put("name", task.get("name"));
        item.put("dataset_id", task.get("dataset_id"));
        item.put("status", task.get("status"));
        item.put("progress", nullToZero(task.get("progress")));
        item.put("total_rows", task.get("total_rows"));
        item.put("completed_rows", nullToZero(task.get("completed_rows")));
        item.put("voted_rows", nullToZero(task.get("voted_rows")));
        item.put("sample_limit", task.get("sample_limit"));
        item.put("error_message", task.get("error_message"));
        item.put("summary", task.get("summary"));
        item.put("created_at", task.get("created_at"));
        item.put("started_at", task.get("started_at"));
        item.put("finished_at", task.get("finished_at"));
        item.put("target_a", redactSensitiveMapping(task.get("target_a")));
        item.put("target_b", redactSensitiveMapping(task.get("target_b")));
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
        item.put("dataset", datasetBrief);
        return item;
    }

    private Map<String, Object> toRowResponse(Map<String, Object> row) {
        Map<String, Object> item = ApiSupport.linkedMap();
        item.put("id", row.get("id"));
        item.put("blind_test_task_id", row.get("blind_test_task_id"));
        item.put("dataset_row_id", row.get("dataset_row_id"));
        item.put("row_index", row.get("row_index"));
        item.put("answer_a", row.get("answer_a"));
        item.put("answer_b", row.get("answer_b"));
        item.put("answer_a_error", row.get("answer_a_error"));
        item.put("answer_b_error", row.get("answer_b_error"));
        item.put("display_order", row.get("display_order"));
        item.put("vote", row.get("vote"));
        item.put("vote_note", row.get("vote_note"));
        item.put("voted_at", row.get("voted_at"));
        item.put("created_at", row.get("created_at"));
        Map<String, Object> datasetRow = db.queryOne(
                "SELECT * FROM " + DATA_ROW_TABLE + " WHERE id = ?", row.get("dataset_row_id"));
        Map<String, Object> rowBrief = ApiSupport.linkedMap();
        if (datasetRow != null) {
            rowBrief.put("id", datasetRow.get("id"));
            rowBrief.put("dataset_id", datasetRow.get("dataset_id"));
            rowBrief.put("row_index", datasetRow.get("row_index"));
            rowBrief.put("data", datasetRow.get("data"));
            rowBrief.put("created_at", datasetRow.get("created_at"));
        }
        item.put("dataset_row", rowBrief);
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

    private static void validatePagination(int page, int pageSize) {
        if (page < DEFAULT_PAGE || pageSize < DEFAULT_PAGE || pageSize > MAX_PAGE_SIZE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid pagination parameters");
        }
    }

    private static void requireFields(Map<String, Object> payload, String... fields) {
        for (String field : fields) {
            Object value = payload.get(field);
            if (value == null || (value instanceof String text && text.strip().isEmpty())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "field required: " + field);
            }
        }
    }

    private static Object nullToZero(Object value) {
        return value == null ? 0 : value;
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
}
