package com.aieval.platform.integration;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.prompt.PromptManager;

/**
 * Invokes the evaluated business endpoint in JSON or SSE mode.
 *
 * <p>Port of {@code app.core.endpoint_eval}: request template rendering, response
 * field extraction and SSE event aggregation follow the Python implementation.</p>
 */
public class EndpointInvoker {

    private static final String MODE_JSON = "json";
    private static final String MODE_SSE = "sse";
    private static final String DONE_EVENT = "[DONE]";
    private static final int RAW_RESPONSE_LIMIT = 20000;
    private static final int MAX_SSE_EVENTS = 50;
    private static final double DEFAULT_TIMEOUT_SECONDS = 180D;
    private static final int ERROR_SNIPPET_LIMIT = 200;

    private static final List<String> ANSWER_PATHS =
            Arrays.asList("answer", "data.answer", "choices.0.message.content");
    private static final List<String> SSE_TEXT_PATHS =
            Arrays.asList("answer", "data.answer", "content", "text", "delta", "choices.0.delta.content");
    private static final List<String> SSE_FINAL_PATHS =
            Arrays.asList("final_answer", "data.final_answer");

    private static final String KEY_ENDPOINT_URL = "endpoint_url";
    private static final String KEY_TRANSPORT_MODE = "transport_mode";
    private static final String KEY_TIMEOUT_SECONDS = "timeout_seconds";
    private static final String KEY_REQUEST_BODY_TEMPLATE = "request_body_template";
    private static final String KEY_AUTHORIZATION = "authorization";
    private static final String KEY_EXTRA_HEADERS = "extra_headers";
    private static final String KEY_STATUS_CODE = "status_code";
    private static final String KEY_CONTENT_TYPE = "content_type";
    private static final String HEADER_CONTENT_TYPE = "content-type";
    private static final String KEY_RAW_RESPONSE = "raw_response";
    private static final String KEY_PARSED_RESPONSE = "parsed_response";
    private static final String KEY_ANSWER = "answer";
    private static final String KEY_REQUEST_BODY = "request_body";
    private static final String KEY_LATENCY_MS = "latency_ms";
    private static final String KEY_FIELDS = "fields";
    private static final String KEY_ERRORS = "errors";
    private static final String KEY_RESPONSE_PATH = "response_path";

    /** java.net.http manages these itself and rejects them in HttpRequest.Builder.header. */
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "connection", "content-length", "host", "upgrade", "via");

    private final JsonSupport jsonSupport = new JsonSupport();
    private final PromptManager promptManager = new PromptManager();

    /** Call the configured endpoint and return the normalized response payload. */
    public Map<String, Object> invoke(Map<String, Object> rowData, Map<String, Object> targetConfig) {
        Map<String, Object> config = targetConfig == null ? new LinkedHashMap<>() : targetConfig;
        Map<String, Object> data = rowData == null ? new LinkedHashMap<>() : rowData;
        String url = str(config.get(KEY_ENDPOINT_URL)).strip();
        if (url.isEmpty()) {
            throw new IllegalArgumentException("被测接口地址为空");
        }
        String transportMode = str(config.get(KEY_TRANSPORT_MODE)).strip();
        if (transportMode.isEmpty()) {
            transportMode = MODE_JSON;
        }
        Duration timeout = Duration.ofMillis((long) (toDouble(config.get(KEY_TIMEOUT_SECONDS),
                DEFAULT_TIMEOUT_SECONDS) * 1000));
        Map<String, Object> requestBody = buildRequestBody(data, str(config.get(KEY_REQUEST_BODY_TEMPLATE)));
        Map<String, String> headers = buildHeaders(config);
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
        HttpRequest request = buildRequest(url, headers, jsonSupport.writeCompact(requestBody), timeout);

        long startedAt = System.currentTimeMillis();
        Map<String, Object> responsePayload;
        if (MODE_SSE.equals(transportMode)) {
            responsePayload = invokeSse(client, request);
        } else {
            responsePayload = invokeJson(client, request);
        }
        responsePayload.put(KEY_LATENCY_MS, (int) (System.currentTimeMillis() - startedAt));
        responsePayload.put(KEY_REQUEST_BODY, requestBody);
        return responsePayload;
    }

    /** Extract evaluation fields from an endpoint response using the configured paths. */
    public Map<String, Object> extractEvalFields(Map<String, Object> responsePayload,
                                                 Map<String, Object> responseMapping) {
        Map<String, Object> mapping = responseMapping == null ? new LinkedHashMap<>() : responseMapping;
        Map<String, Object> payload = responsePayload == null ? new LinkedHashMap<>() : responsePayload;
        Object parsed = payload.get(KEY_PARSED_RESPONSE);
        Object rawText = payload.get(KEY_RAW_RESPONSE);
        Map<String, Object> extracted = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();

        Map<String, Object> pathByField = new LinkedHashMap<>();
        pathByField.put(KEY_ANSWER, str(mapping.get(KEY_RESPONSE_PATH)).isEmpty()
                ? PromptManager.DEFAULT_RESPONSE_PATH : mapping.get(KEY_RESPONSE_PATH));
        pathByField.put("retrieved_contexts", mapping.get("retrieved_contexts_path"));
        pathByField.put("tool_calls", mapping.get("tool_calls_path"));
        pathByField.put("retrieved_context_ids", mapping.get("retrieved_context_ids_path"));

        for (Map.Entry<String, Object> entry : pathByField.entrySet()) {
            String field = entry.getKey();
            Object rawPath = entry.getValue();
            if (rawPath == null || str(rawPath).isEmpty()) {
                continue;
            }
            String path = str(rawPath);
            Object value = parsed == null ? null : getPath(parsed, path);
            if (value == null && KEY_ANSWER.equals(field)) {
                value = payload.get(KEY_ANSWER);
            }
            if (value == null) {
                errors.put(field, "响应字段路径不存在: " + path);
                continue;
            }
            extracted.put(field, value);
        }
        if (!extracted.containsKey(KEY_ANSWER) && rawText instanceof String text && !text.strip().isEmpty()) {
            extracted.put(KEY_ANSWER, text.strip());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(KEY_FIELDS, extracted);
        result.put(KEY_ERRORS, errors);
        return result;
    }

    /** Resolve a dotted path across maps and list indices. */
    public static Object getPath(Object payload, String path) {
        String rawPath = path == null ? "" : path.strip();
        if (rawPath.isEmpty()) {
            return null;
        }
        Object current = payload;
        for (String part : rawPath.split("\\.", -1)) {
            if (current instanceof Map<?, ?> map && map.containsKey(part)) {
                current = map.get(part);
            } else if (current instanceof List<?> list && isDigits(part) && Integer.parseInt(part) < list.size()) {
                current = list.get(Integer.parseInt(part));
            } else {
                return null;
            }
        }
        return current;
    }

    private Map<String, Object> buildRequestBody(Map<String, Object> rowData, String bodyTemplate) {
        Map<String, Object> defaultTemplate = parseJsonObject(PromptManager.DEFAULT_ENDPOINT_BODY_TEMPLATE, null);
        Map<String, Object> template = bodyTemplate == null || bodyTemplate.strip().isEmpty()
                ? new LinkedHashMap<>(defaultTemplate)
                : parseJsonObject(bodyTemplate, defaultTemplate);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("user_input", rowData.get("user_input"));
        context.put("question", rowData.get("user_input"));
        context.put("row_data", rowData);
        Object rendered = promptManager.renderTemplateValue(template, context);
        if (!(rendered instanceof Map<?, ?> renderedMap)) {
            throw new IllegalArgumentException("请求体模板渲染后必须是 JSON 对象");
        }
        return stringKeyed(renderedMap);
    }

    private Map<String, String> buildHeaders(Map<String, Object> config) {
        String transportMode = str(config.get(KEY_TRANSPORT_MODE));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/json");
        headers.put("accept", MODE_SSE.equals(transportMode) ? "text/event-stream" : "application/json");
        headers.put("connection", "close");
        String authorization = str(config.get(KEY_AUTHORIZATION)).strip();
        if (!authorization.isEmpty()) {
            headers.put(KEY_AUTHORIZATION, authorization);
        }
        Map<String, Object> extraHeaders = parseJsonObject(str(config.get(KEY_EXTRA_HEADERS)),
                new LinkedHashMap<>());
        for (Map.Entry<String, Object> entry : extraHeaders.entrySet()) {
            if (entry.getValue() != null) {
                headers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return headers;
    }

    private HttpRequest buildRequest(String url, Map<String, String> headers, String body, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(timeout);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!RESTRICTED_HEADERS.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private Map<String, Object> invokeJson(HttpClient client, HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Endpoint request interrupted", exception);
        } catch (IOException exception) {
            throw new IllegalStateException("Endpoint request failed", exception);
        }
        String rawText = response.body();
        if (response.statusCode() >= 400) {
            throw new IllegalStateException("被测接口返回 HTTP " + response.statusCode()
                    + ": " + limit(rawText, ERROR_SNIPPET_LIMIT));
        }
        String contentType = response.headers().firstValue(HEADER_CONTENT_TYPE).orElse("")
                .toLowerCase(Locale.ROOT);
        Object parsed = jsonSupport.read(rawText);
        Object answer = firstPath(parsed, ANSWER_PATHS);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(KEY_STATUS_CODE, response.statusCode());
        result.put(KEY_CONTENT_TYPE, contentType);
        result.put(KEY_RAW_RESPONSE, limit(rawText, RAW_RESPONSE_LIMIT));
        result.put(KEY_PARSED_RESPONSE, parsed instanceof Map || parsed instanceof List ? parsed : null);
        result.put(KEY_ANSWER, answer);
        return result;
    }

    private Map<String, Object> invokeSse(HttpClient client, HttpRequest request) {
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Endpoint request interrupted", exception);
        } catch (IOException exception) {
            throw new IllegalStateException("Endpoint request failed", exception);
        }
        int statusCode = response.statusCode();
        String contentType = response.headers().firstValue(HEADER_CONTENT_TYPE).orElse("");
        if (statusCode >= 400) {
            throw new IllegalStateException("被测接口返回 HTTP " + statusCode);
        }
        List<String> answerParts = new ArrayList<>();
        List<String> rawEvents = new ArrayList<>();
        String finalAnswer = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String rawLine;
            while ((rawLine = reader.readLine()) != null) {
                String line = rawLine.strip();
                if (line.isEmpty() || !line.startsWith("data:")) {
                    continue;
                }
                String payloadText = line.substring(5).strip();
                if (payloadText.isEmpty() || DONE_EVENT.equals(payloadText)) {
                    continue;
                }
                rawEvents.add(payloadText);
                Object payload = safeJson(payloadText);
                Object text = firstPath(payload, SSE_TEXT_PATHS);
                if (text instanceof String value && !value.isEmpty()) {
                    answerParts.add(value);
                }
                Object maybeFinal = firstPath(payload, SSE_FINAL_PATHS);
                if (maybeFinal instanceof String value && !value.isEmpty()) {
                    finalAnswer = value;
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read SSE response", exception);
        }
        String answer = finalAnswer != null ? finalAnswer : String.join("", answerParts).strip();
        Map<String, Object> parsedResponse = new LinkedHashMap<>();
        parsedResponse.put(KEY_ANSWER, answer);
        parsedResponse.put("events", new ArrayList<>(rawEvents.subList(0, Math.min(rawEvents.size(), MAX_SSE_EVENTS))));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(KEY_STATUS_CODE, statusCode);
        result.put(KEY_CONTENT_TYPE, contentType);
        result.put(KEY_RAW_RESPONSE, limit(String.join("\n", rawEvents), RAW_RESPONSE_LIMIT));
        result.put(KEY_PARSED_RESPONSE, parsedResponse);
        result.put(KEY_ANSWER, answer);
        return result;
    }

    private static Object firstPath(Object payload, List<String> paths) {
        for (String path : paths) {
            Object value = getPath(payload, path);
            if (value != null && !"".equals(value)) {
                return value;
            }
        }
        return null;
    }

    private Object safeJson(String value) {
        Object parsed = jsonSupport.read(value);
        if (parsed == null) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("text", value);
            return fallback;
        }
        return parsed;
    }

    private Map<String, Object> parseJsonObject(String value, Map<String, Object> defaultMap) {
        String raw = value == null ? "" : value.strip();
        if (raw.isEmpty()) {
            return defaultMap == null ? new LinkedHashMap<>() : new LinkedHashMap<>(defaultMap);
        }
        Object parsed = jsonSupport.read(raw);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("JSON 配置必须是对象");
        }
        return stringKeyed(map);
    }

    private static boolean isDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            if (!Character.isDigit(value.charAt(index))) {
                return false;
            }
        }
        return true;
    }

    private static double toDouble(Object value, double defaultValue) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null || str(value).isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(str(value).strip());
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String limit(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static Map<String, Object> stringKeyed(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }
}
