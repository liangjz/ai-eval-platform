package com.aieval.platform.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.integration.OpenAiCompatibleClient;
import com.aieval.platform.persistence.DatabaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Blind A/B test engine ported from the Python implementation.
 */
@Service
public class BlindTestEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(BlindTestEngine.class);

    private static final int BLIND_TEST_CONCURRENCY = 3;
    private static final int CALL_POOL_SIZE = BLIND_TEST_CONCURRENCY * 2;
    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final int REQUEST_TIMEOUT_SECONDS = 180;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_BASE_MILLIS = 800L;
    private static final long MAX_RETRY_MILLIS = 2500L;
    private static final int MAX_ERROR_CHARS = 2000;
    private static final String LOG_TIME_PATTERN = "HH:mm:ss";
    private static final DateTimeFormatter LOG_TIME_FORMATTER = DateTimeFormatter.ofPattern(LOG_TIME_PATTERN);
    private static final String DEFAULT_BLIND_TEST_ENDPOINT_BODY_TEMPLATE = "{\"question\":\"{{question}}\"}";
    private static final Set<String> VALID_MESSAGE_ROLES = Set.of("system", "user", "assistant");
    private static final List<String> ANSWER_PATHS = List.of("answer", "data.answer", "choices.0.message.content");
    private static final List<String> DELTA_PATHS = List.of(
            "content", "text", "delta", "data.content", "data.text", "data.delta", "choices.0.delta.content");

    private final DatabaseService databaseService;
    private final JsonSupport jsonSupport;

    public BlindTestEngine(DatabaseService databaseService, JsonSupport jsonSupport) {
        this.databaseService = databaseService;
        this.jsonSupport = jsonSupport;
    }

    public void runBlindTest(long taskId) {
        Map<String, Object> task = loadTask(taskId);
        if (task == null || STATUS_CANCELLED.equals(str(task.get("status")))) {
            return;
        }

        ExecutorService rowExecutor = Executors.newFixedThreadPool(BLIND_TEST_CONCURRENCY);
        ExecutorService callExecutor = Executors.newFixedThreadPool(CALL_POOL_SIZE);
        try {
            task.put("status", STATUS_RUNNING);
            task.put("started_at", nowUtc());
            task.put("progress", 0.0);
            task.put("completed_rows", 0);
            task.put("logs", "");
            updateTask(taskId, task);
            appendLog(taskId, task, "开始生成盲测答案，共 " + longValue(task.get("total_rows")) + " 条");

            TargetClient clientA = buildTargetClient(task.get("target_a"));
            TargetClient clientB = buildTargetClient(task.get("target_b"));

            List<Map<String, Object>> rowResults = databaseService.query(
                    "SELECT * FROM blind_test_row_results WHERE blind_test_task_id = ? ORDER BY row_index ASC", taskId);
            List<Future<AnswerPair>> futures = new ArrayList<>();
            for (Map<String, Object> row : rowResults) {
                long rowId = longValue(row.get("id"));
                Map<String, Object> rowData = loadRowData(rowId);
                ensureDisplayOrder(taskId, rowId, row.get("display_order"));
                futures.add(rowExecutor.submit(() -> generatePair(clientA, clientB, rowData, callExecutor)));
            }

            long totalRows = longValue(task.get("total_rows"));
            long completedRows = 0;
            for (int index = 0; index < rowResults.size(); index++) {
                Map<String, Object> row = rowResults.get(index);
                long rowId = longValue(row.get("id"));
                AnswerPair pair = futures.get(index).get();

                Map<String, Object> values = new LinkedHashMap<>();
                values.put("answer_a", pair.answerA().answer());
                values.put("answer_b", pair.answerB().answer());
                values.put("answer_a_error", pair.answerA().error());
                values.put("answer_b_error", pair.answerB().error());
                databaseService.update("blind_test_row_results", values, "id = ?", rowId);

                completedRows++;
                double progress = totalRows == 0 ? 0.0 : Math.round((completedRows * 10000.0 / totalRows)) / 10000.0;
                appendLog(taskId, task, "样本 #" + (longValue(row.get("row_index")) + 1)
                        + ": A=" + (pair.answerA().answer() == null ? "失败" : "成功")
                        + " B=" + (pair.answerB().answer() == null ? "失败" : "成功"));

                task.put("completed_rows", completedRows);
                task.put("progress", progress);
                updateTask(taskId, task);
                task = loadTask(taskId);
                if (task == null || STATUS_CANCELLED.equals(str(task.get("status")))) {
                    appendLog(taskId, task == null ? new LinkedHashMap<>() : task, "任务已取消");
                    return;
                }
            }

            task.put("progress", 1.0);
            task.put("status", STATUS_COMPLETED);
            task.put("finished_at", nowUtc());
            task.put("summary", summarizeVotes(taskId));
            updateTask(taskId, task);
            appendLog(taskId, task, "盲测答案生成完成，等待人工投票");
        } catch (Exception exception) {
            LOGGER.error("Blind test task {} failed", taskId, exception);
            Map<String, Object> failedTask = loadTask(taskId);
            if (failedTask != null) {
                failedTask.put("status", STATUS_FAILED);
                failedTask.put("error_message", truncate(exception.getMessage(), MAX_ERROR_CHARS));
                failedTask.put("finished_at", nowUtc());
                updateTask(taskId, failedTask);
                appendLog(taskId, failedTask, "任务失败: " + exception.getMessage());
            }
        } finally {
            rowExecutor.shutdownNow();
            callExecutor.shutdownNow();
        }
    }

    private AnswerPair generatePair(
            TargetClient clientA,
            TargetClient clientB,
            Map<String, Object> rowData,
            ExecutorService callExecutor) throws Exception {
        Future<AnswerOutcome> futureA = callExecutor.submit(() -> safeAnswer(clientA, rowData));
        Future<AnswerOutcome> futureB = callExecutor.submit(() -> safeAnswer(clientB, rowData));
        return new AnswerPair(futureA.get(), futureB.get());
    }

    private AnswerOutcome safeAnswer(TargetClient client, Map<String, Object> rowData) {
        try {
            return new AnswerOutcome(client.answer(rowData), null);
        } catch (Exception exception) {
            LOGGER.warn("盲测目标调用失败", exception);
            return new AnswerOutcome(null, truncate(exception.getMessage(), MAX_ERROR_CHARS));
        }
    }

    private TargetClient buildTargetClient(Object targetValue) {
        Map<String, Object> target = OpenAiCompatibleClient.asMap(targetValue);
        if (target == null) {
            target = jsonSupport.readMap(str(targetValue));
        }
        if (target == null) {
            target = new LinkedHashMap<>();
        }
        String targetType = str(target.get("target_type"));
        if (TARGET_TYPE_LLM.equals(targetType)) {
            long configId = longValue(target.get("llm_config_id"));
            if (configId <= 0) {
                throw new IllegalArgumentException("模型对比对象缺少 llm_config_id");
            }
            Map<String, Object> llmConfig = databaseService.queryOne("SELECT * FROM llm_configs WHERE id = ?", configId);
            if (llmConfig == null) {
                throw new IllegalArgumentException("盲测引用的 LLM 配置不存在");
            }
            OpenAiCompatibleClient client = new OpenAiCompatibleClient(jsonSupport, llmConfig);
            return rowData -> client.chat(normalizeMessages(rowData), false);
        }
        if (TARGET_TYPE_ENDPOINT.equals(targetType)) {
            return new EndpointResponseClient(target);
        }
        throw new IllegalArgumentException("不支持的盲测目标类型: " + targetType);
    }

    private List<Map<String, Object>> normalizeMessages(Map<String, Object> rowData) {
        List<Map<String, Object>> messages = new ArrayList<>();
        String systemPrompt = str(rowData.get("system_prompt")).strip();
        if (!systemPrompt.isEmpty()) {
            messages.add(message("system", systemPrompt));
        }

        Object userInput = rowData.get("user_input");
        if (userInput instanceof List<?> items) {
            for (Object itemValue : items) {
                if (!(itemValue instanceof Map<?, ?> itemMap)) {
                    continue;
                }
                String role = firstNonBlank(itemMap.get("role"), itemMap.get("type"), "user")
                        .toLowerCase(Locale.ROOT);
                if ("human".equals(role)) {
                    role = "user";
                } else if ("bot".equals(role)) {
                    role = "assistant";
                }
                if (!VALID_MESSAGE_ROLES.contains(role)) {
                    role = "user";
                }
                String content = firstNonBlank(itemMap.get("content"), itemMap.get("text"), "").strip();
                if (!content.isEmpty()) {
                    messages.add(message(role, content));
                }
            }
            if (!messages.isEmpty()) {
                return messages;
            }
        }

        String content = userInput instanceof String text ? text : jsonSupport.writeCompact(userInput);
        messages.add(message("user", content));
        return messages;
    }

    private Map<String, Object> message(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private void ensureDisplayOrder(long taskId, long rowId, Object currentValue) {
        List<Object> displayOrder = OpenAiCompatibleClient.asList(currentValue);
        if (displayOrder != null && displayOrder.size() == 2) {
            return;
        }
        List<String> generated = makeDisplayOrder(taskId, rowId);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("display_order", generated);
        databaseService.update("blind_test_row_results", values, "id = ?", rowId);
    }

    private List<String> makeDisplayOrder(long taskId, long rowId) {
        try {
            String digest = hex(MessageDigest.getInstance("MD5")
                    .digest((taskId + ":" + rowId).getBytes(StandardCharsets.UTF_8)));
            int firstByte = Integer.parseInt(digest.substring(0, 2), 16);
            return firstByte % 2 == 0 ? List.of("a", "b") : List.of("b", "a");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("MD5 算法不可用", exception);
        }
    }

    private Map<String, Object> summarizeVotes(long taskId) {
        List<Map<String, Object>> rows = databaseService.query(
                "SELECT answer_a, answer_b, answer_a_error, answer_b_error, display_order, vote "
                        + "FROM blind_test_row_results WHERE blind_test_task_id = ?", taskId);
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
            if (hasAnswerA || hasAnswerB
                    || !str(row.get("answer_a_error")).isBlank()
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
                    ? "a"
                    : str(displayOrder.get(0));
            String winner;
            if ("left".equals(vote)) {
                winner = leftSide;
            } else {
                winner = "a".equals(leftSide) ? "b" : "a";
            }
            if ("a".equals(winner)) {
                modelAWins++;
            } else {
                modelBWins++;
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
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

    private Map<String, Object> loadTask(long taskId) {
        return databaseService.queryOne("SELECT * FROM blind_test_tasks WHERE id = ?", taskId);
    }

    private Map<String, Object> loadRowData(long rowId) {
        Map<String, Object> row = databaseService.queryOne(
                "SELECT d.data AS data FROM blind_test_row_results r "
                        + "LEFT JOIN dataset_rows d ON d.id = r.dataset_row_id WHERE r.id = ?", rowId);
        if (row == null) {
            return new LinkedHashMap<>();
        }
        Object data = row.get("data");
        if (data instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return result;
        }
        Map<String, Object> parsed = jsonSupport.readMap(str(data));
        return parsed == null ? new LinkedHashMap<>() : parsed;
    }

    private void updateTask(long taskId, Map<String, Object> values) {
        databaseService.update("blind_test_tasks", values, "id = ?", taskId);
    }

    private void appendLog(long taskId, Map<String, Object> task, String message) {
        String timestamp = LocalDateTime.now().format(LOG_TIME_FORMATTER);
        String updatedLog = str(task.get("logs")) + "[" + timestamp + "] " + message + "\n";
        task.put("logs", updatedLog);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("logs", updatedLog);
        updateTask(taskId, values);
        LOGGER.info("[Blind Test {}] {}", taskId, message);
    }

    private interface TargetClient {
        String answer(Map<String, Object> rowData);
    }

    private record AnswerOutcome(String answer, String error) {
    }

    private record AnswerPair(AnswerOutcome answerA, AnswerOutcome answerB) {
    }

    private final class EndpointResponseClient implements TargetClient {

        private final String url;
        private final String transportMode;
        private final String authorization;
        private final String extraHeaders;
        private final String bodyTemplate;
        private final HttpClient httpClient;

        private EndpointResponseClient(Map<String, Object> target) {
            this.url = str(target.get("endpoint_url")).strip();
            String mode = str(target.get("transport_mode")).strip();
            this.transportMode = mode.isEmpty() ? "json" : mode;
            this.authorization = str(target.get("authorization")).strip();
            this.extraHeaders = str(target.get("extra_headers"));
            String template = str(target.get("request_body_template"));
            this.bodyTemplate = template.isEmpty() ? DEFAULT_BLIND_TEST_ENDPOINT_BODY_TEMPLATE : template;
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                    .build();
        }

        @Override
        public String answer(Map<String, Object> rowData) {
            if (url.isEmpty()) {
                throw new IllegalArgumentException("目标接口 URL 为空");
            }
            Map<String, Object> headers = buildHeaders();
            Map<String, Object> body = buildBody(rowData);
            String bodyJson = jsonSupport.writeCompact(body);
            Exception lastException = null;
            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
                try {
                    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS));
                    for (Map.Entry<String, Object> header : headers.entrySet()) {
                        builder.header(header.getKey(), String.valueOf(header.getValue()));
                    }
                    HttpRequest request = builder.POST(
                            HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8)).build();
                    HttpResponse<String> response = httpClient.send(
                            request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new IllegalStateException("目标接口返回 HTTP " + response.statusCode());
                    }
                    return "sse".equals(transportMode)
                            ? parseSse(response.body())
                            : parseJsonResponse(response);
                } catch (Exception exception) {
                    lastException = exception;
                    if (attempt >= MAX_RETRIES) {
                        break;
                    }
                    sleepBeforeRetry(attempt);
                }
            }
            throw new IllegalStateException("接口调用失败", lastException);
        }

        private Map<String, Object> buildHeaders() {
            Map<String, Object> headers = new LinkedHashMap<>();
            headers.put("content-type", "application/json");
            headers.put("accept", "sse".equals(transportMode) ? "text/event-stream" : "application/json");
            headers.put("connection", "close");
            if (!authorization.isEmpty()) {
                headers.put("authorization", authorization);
            }
            Map<String, Object> extra = parseJsonObject(extraHeaders, new LinkedHashMap<>());
            for (Map.Entry<String, Object> entry : extra.entrySet()) {
                if (entry.getValue() != null) {
                    headers.put(entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
            return headers;
        }

        private Map<String, Object> buildBody(Map<String, Object> rowData) {
            Map<String, Object> template = parseJsonObject(
                    bodyTemplate,
                    parseJsonObject(DEFAULT_BLIND_TEST_ENDPOINT_BODY_TEMPLATE, new LinkedHashMap<>()));
            Object userInput = rowData.get("user_input");
            String question = userInput instanceof String text ? text : jsonSupport.writeCompact(userInput);
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("question", question);
            context.put("user_input", userInput);
            context.put("row_data", rowData);
            Object rendered = renderTemplateValue(template, context);
            if (!(rendered instanceof Map<?, ?> renderedMap)) {
                throw new IllegalArgumentException("目标接口请求体模板渲染后必须是 JSON 对象");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : renderedMap.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return result;
        }

        private String parseJsonResponse(HttpResponse<String> response) {
            String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("application/json")) {
                Map<String, Object> payload = jsonSupport.readMap(response.body());
                if (payload != null) {
                    Object answer = extractFromDict(payload, ANSWER_PATHS);
                    if (answer != null && !String.valueOf(answer).isBlank()) {
                        return String.valueOf(answer).strip();
                    }
                }
            }
            return response.body() == null ? "" : response.body().strip();
        }

        private String parseSse(String responseBody) {
            List<String> dataLines = new ArrayList<>();
            StringBuilder finalAnswer = new StringBuilder();
            StringBuilder answerParts = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new StringReader(responseBody == null ? "" : responseBody))) {
                String rawLine;
                while ((rawLine = reader.readLine()) != null) {
                    String line = rawLine.strip();
                    if (line.isEmpty()) {
                        if (!dataLines.isEmpty()) {
                            collectStreamMessage(String.join("\n", dataLines).strip(), finalAnswer, answerParts);
                            dataLines.clear();
                        }
                        continue;
                    }
                    if (line.startsWith("data:")) {
                        dataLines.add(line.substring(5).strip());
                    }
                }
            } catch (IOException exception) {
                throw new IllegalStateException("读取 SSE 响应失败", exception);
            }
            if (!dataLines.isEmpty()) {
                collectStreamMessage(String.join("\n", dataLines).strip(), finalAnswer, answerParts);
            }
            String answer = finalAnswer.toString().strip();
            return answer.isEmpty() ? answerParts.toString().strip() : answer;
        }

        private void collectStreamMessage(String payloadText, StringBuilder finalAnswer, StringBuilder answerParts) {
            if (payloadText.isEmpty() || "[DONE]".equals(payloadText)) {
                return;
            }
            Map<String, Object> payload = normalizeEventPayload(payloadText);
            Object finalValue = extractFromDict(payload, ANSWER_PATHS);
            if (finalValue instanceof String text && !text.isBlank()) {
                finalAnswer.setLength(0);
                finalAnswer.append(text.strip());
            }
            Object deltaValue = extractFromDict(payload, DELTA_PATHS);
            if (deltaValue instanceof String text && !text.isBlank()) {
                answerParts.append(text);
            }
        }

        private Map<String, Object> normalizeEventPayload(String payloadText) {
            Map<String, Object> parsed = jsonSupport.readMap(payloadText);
            if (parsed != null) {
                return parsed;
            }
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("text", payloadText);
            return fallback;
        }

        private Map<String, Object> parseJsonObject(String raw, Map<String, Object> defaultObject) {
            if (raw == null || raw.isBlank()) {
                return new LinkedHashMap<>(defaultObject);
            }
            Map<String, Object> parsed = jsonSupport.readMap(raw);
            if (parsed == null) {
                throw new IllegalArgumentException("JSON 配置必须是对象");
            }
            return parsed;
        }

        private Object renderTemplateValue(Object value, Map<String, Object> context) {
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
                    String replacement = rawValue instanceof String stringValue
                            ? stringValue
                            : jsonSupport.writeCompact(rawValue);
                    rendered = rendered.replace("{{" + entry.getKey() + "}}", replacement);
                }
                return rendered;
            }
            if (value instanceof List<?> list) {
                List<Object> rendered = new ArrayList<>();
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

        private Map<String, Object> flattenContext(Map<String, Object> context) {
            Map<String, Object> flattened = new LinkedHashMap<>(context);
            Object rowData = context.get("row_data");
            if (rowData instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    flattened.put("row_data." + entry.getKey(), entry.getValue());
                }
            }
            return flattened;
        }

        private Object extractFromDict(Object payload, List<String> paths) {
            for (String path : paths) {
                Object current = payload;
                boolean found = true;
                for (String part : path.split("\\.")) {
                    if (current instanceof Map<?, ?> map && map.containsKey(part)) {
                        current = map.get(part);
                    } else if (current instanceof List<?> list
                            && part.matches("\\d+")
                            && Integer.parseInt(part) < list.size()) {
                        current = list.get(Integer.parseInt(part));
                    } else {
                        found = false;
                        break;
                    }
                }
                if (found && current != null && !String.valueOf(current).isEmpty()) {
                    return current;
                }
            }
            return null;
        }

        private void sleepBeforeRetry(int attempt) {
            long delayMillis = Math.min(RETRY_BASE_MILLIS * attempt, MAX_RETRY_MILLIS);
            try {
                TimeUnit.MILLISECONDS.sleep(delayMillis);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("盲测接口重试被中断", exception);
            }
        }
    }

    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_CANCELLED = "cancelled";
    private static final String STATUS_COMPLETED = "completed";
    private static final String STATUS_FAILED = "failed";
    private static final String TARGET_TYPE_LLM = "llm_config";
    private static final String TARGET_TYPE_ENDPOINT = "endpoint";

    private static String firstNonBlank(Object... values) {
        for (Object value : values) {
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    private static String hex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(String.format("%02x", value & 0xFF));
        }
        return builder.toString();
    }

    private static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
