package com.aieval.platform.api;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.persistence.DatabaseService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/endpoint-targets")
public class EndpointTargetController {

    private static final Logger LOGGER = LoggerFactory.getLogger(EndpointTargetController.class);

    private static final String TABLE = "endpoint_targets";
    private static final String NOT_FOUND = "Endpoint target not found";
    private static final String DEFAULT_TRANSPORT_MODE = "json";
    private static final String DEFAULT_EXTRA_HEADERS = "{}";
    private static final String DEFAULT_BODY_TEMPLATE = "{\"question\":\"{{user_input}}\"}";
    private static final String DEFAULT_RESPONSE_PATH = "data.answer";
    private static final int TIMEOUT_MS = 180_000;
    private static final int RAW_RESPONSE_LIMIT = 20_000;
    private static final int SSE_EVENT_LIMIT = 50;

    private final DatabaseService databaseService;
    private final JsonSupport jsonSupport;
    private final ObjectMapper strictMapper = new ObjectMapper();

    public EndpointTargetController(DatabaseService databaseService, JsonSupport jsonSupport) {
        this.databaseService = databaseService;
        this.jsonSupport = jsonSupport;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> row : databaseService.query(
                "SELECT * FROM " + TABLE + " ORDER BY created_at DESC")) {
            response.add(toResponse(row));
        }
        return response;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.optionalStr("description");
            check.str("endpoint_url");
            check.optionalLiteral("transport_mode", "'json' or 'sse'", "json", "sse");
            check.optionalStr("authorization");
            check.optionalStr("extra_headers");
            check.optionalStr("request_body_template");
            check.optionalDict("response_mapping");
            check.optionalStr("default_test_input");
        });
        requireEndpointUrl(payload.get("endpoint_url"));
        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("description", payload.get("description"));
        values.put("endpoint_url", payload.get("endpoint_url"));
        values.put("transport_mode", payload.getOrDefault("transport_mode", DEFAULT_TRANSPORT_MODE));
        values.put("authorization", payload.get("authorization"));
        values.put("extra_headers", payload.getOrDefault("extra_headers", DEFAULT_EXTRA_HEADERS));
        values.put("request_body_template", payload.get("request_body_template"));
        values.put("response_mapping", payload.get("response_mapping"));
        values.put("default_test_input", payload.get("default_test_input"));
        values.put("created_at", now);
        values.put("updated_at", now);
        long id = databaseService.insert(TABLE, values);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(findOrThrow(id)));
    }

    @PutMapping("/{targetId}")
    public Map<String, Object> update(@PathVariable("targetId") long targetId,
                                      @RequestBody Map<String, Object> payload) {
        findOrThrow(targetId);
        if (payload.containsKey("endpoint_url")) {
            requireEndpointUrl(payload.get("endpoint_url"));
        }
        Map<String, Object> values = ApiSupport.linkedMap();
        for (String key : List.of("name", "description", "endpoint_url", "transport_mode",
                "extra_headers", "request_body_template", "response_mapping", "default_test_input")) {
            if (payload.containsKey(key)) {
                values.put(key, payload.get(key));
            }
        }
        if (payload.containsKey("authorization")) {
            Object authorization = payload.get("authorization");
            if (authorization != null && !ApiSupport.stringValue(authorization, "").trim().isEmpty()) {
                values.put("authorization", authorization);
            }
        }
        values.put("updated_at", LocalDateTime.now());
        databaseService.update(TABLE, values, "id = ?", targetId);
        return toResponse(findOrThrow(targetId));
    }

    @DeleteMapping("/{targetId}")
    public ResponseEntity<Void> delete(@PathVariable("targetId") long targetId) {
        findOrThrow(targetId);
        databaseService.execute("DELETE FROM " + TABLE + " WHERE id = ?", targetId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{targetId}/test")
    public Map<String, Object> test(@PathVariable("targetId") long targetId,
                                    @RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> check.dict("row_data"));
        Map<String, Object> target = findOrThrow(targetId);
        Object rawData = payload.get("row_data");
        Map<String, Object> rowData = rawData instanceof Map<?, ?> map ? stringKeyedMap(map) : ApiSupport.linkedMap();
        try {
            Map<String, Object> responsePayload = invokeEndpoint(rowData, targetConfig(target));
            Object mapping = target.get("response_mapping");
            Map<String, Object> responseMapping = mapping instanceof Map<?, ?> map
                    ? stringKeyedMap(map) : ApiSupport.linkedMap();
            Map<String, Object> extracted = ApiSupport.linkedMap();
            Map<String, Object> errors = ApiSupport.linkedMap();
            extractEvalFields(responsePayload, responseMapping, extracted, errors);

            Map<String, Object> response = ApiSupport.linkedMap();
            response.put("success", true);
            response.put("message", "接口调用成功");
            response.put("request_body", responsePayload.get("request_body"));
            response.put("status_code", responsePayload.get("status_code"));
            response.put("latency_ms", responsePayload.get("latency_ms"));
            response.put("raw_response", responsePayload.get("raw_response"));
            response.put("extracted_fields", extracted);
            response.put("mapping_errors", errors);
            return response;
        } catch (Exception exception) {
            LOGGER.warn("Endpoint target test failed", exception);
            Map<String, Object> response = ApiSupport.linkedMap();
            response.put("success", false);
            response.put("message", exception.getMessage() == null ? exception.toString() : exception.getMessage());
            response.put("request_body", null);
            response.put("status_code", null);
            response.put("latency_ms", null);
            response.put("raw_response", null);
            response.put("extracted_fields", null);
            response.put("mapping_errors", null);
            return response;
        }
    }

    private Map<String, Object> findOrThrow(long targetId) {
        Map<String, Object> row = databaseService.queryOne("SELECT * FROM " + TABLE + " WHERE id = ?", targetId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return row;
    }

    private Map<String, Object> toResponse(Map<String, Object> row) {
        String authorization = ApiSupport.stringValue(row.get("authorization"), "");
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("name", row.get("name"));
        response.put("description", row.get("description"));
        response.put("endpoint_url", row.get("endpoint_url"));
        response.put("transport_mode", row.get("transport_mode"));
        response.put("authorization", null);
        response.put("extra_headers", row.get("extra_headers"));
        response.put("request_body_template", row.get("request_body_template"));
        response.put("response_mapping", row.get("response_mapping"));
        response.put("default_test_input", row.get("default_test_input"));
        response.put("id", row.get("id"));
        response.put("authorization_masked", ApiSupport.maskSecret(authorization));
        response.put("created_at", row.get("created_at"));
        response.put("updated_at", row.get("updated_at"));
        return response;
    }

    private Map<String, Object> targetConfig(Map<String, Object> target) {
        Map<String, Object> config = ApiSupport.linkedMap();
        config.put("endpoint_url", target.get("endpoint_url"));
        config.put("transport_mode", ApiSupport.stringValue(target.get("transport_mode"), "")
                .trim().isEmpty() ? DEFAULT_TRANSPORT_MODE : target.get("transport_mode"));
        config.put("authorization", target.get("authorization") == null ? "" : target.get("authorization"));
        config.put("extra_headers", target.get("extra_headers") == null
                ? DEFAULT_EXTRA_HEADERS : target.get("extra_headers"));
        config.put("request_body_template", target.get("request_body_template") == null
                ? "" : target.get("request_body_template"));
        return config;
    }

    private Map<String, Object> invokeEndpoint(Map<String, Object> rowData, Map<String, Object> config)
            throws Exception {
        String url = ApiSupport.stringValue(config.get("endpoint_url"), "").trim();
        if (url.isEmpty()) {
            throw new IllegalArgumentException("被测接口地址为空");
        }
        String transportMode = ApiSupport.stringValue(config.get("transport_mode"), DEFAULT_TRANSPORT_MODE).trim();
        if (transportMode.isEmpty()) {
            transportMode = DEFAULT_TRANSPORT_MODE;
        }
        Map<String, Object> requestBody = buildRequestBody(rowData,
                ApiSupport.stringValue(config.get("request_body_template"), ""));
        Map<String, String> headers = buildHeaders(config);

        long started = System.nanoTime();
        Map<String, Object> responsePayload;
        if ("sse".equals(transportMode)) {
            responsePayload = invokeSse(url, headers, requestBody);
        } else {
            responsePayload = invokeJson(url, headers, requestBody);
        }
        responsePayload.put("latency_ms", (System.nanoTime() - started) / 1_000_000L);
        responsePayload.put("request_body", requestBody);
        return responsePayload;
    }

    private Map<String, Object> invokeJson(String url, Map<String, String> headers,
                                           Map<String, Object> requestBody) throws Exception {
        HttpURLConnection connection = openConnection(url, headers, requestBody);
        try {
            int status = connection.getResponseCode();
            String contentType = ApiSupport.stringValue(connection.getHeaderField("content-type"), "")
                    .toLowerCase(Locale.ROOT);
            String rawText = readResponse(status >= HttpStatus.BAD_REQUEST.value()
                    ? connection.getErrorStream() : connection.getInputStream());
            if (status >= HttpStatus.BAD_REQUEST.value()) {
                throw new IllegalStateException("HTTP " + status + " " + connection.getResponseMessage()
                        + ": " + rawText);
            }
            Object parsed = jsonSupport.read(rawText);
            Object answer = ApiSupport.firstPath(parsed,
                    "answer", "data.answer", "choices.0.message.content");

            Map<String, Object> response = ApiSupport.linkedMap();
            response.put("status_code", status);
            response.put("content_type", contentType);
            response.put("raw_response", truncate(rawText));
            response.put("parsed_response", parsed instanceof Map || parsed instanceof List ? parsed : null);
            response.put("answer", answer);
            return response;
        } finally {
            connection.disconnect();
        }
    }

    private Map<String, Object> invokeSse(String url, Map<String, String> headers,
                                          Map<String, Object> requestBody) throws Exception {
        HttpURLConnection connection = openConnection(url, headers, requestBody);
        try {
            int status = connection.getResponseCode();
            String contentType = ApiSupport.stringValue(connection.getHeaderField("content-type"), "");
            if (status >= HttpStatus.BAD_REQUEST.value()) {
                String rawText = readResponse(connection.getErrorStream());
                throw new IllegalStateException("HTTP " + status + " " + connection.getResponseMessage()
                        + ": " + rawText);
            }

            List<String> answerParts = new ArrayList<>();
            List<String> rawEvents = new ArrayList<>();
            String finalAnswer = null;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("data:")) {
                        continue;
                    }
                    String payloadText = trimmed.substring(5).trim();
                    if (payloadText.isEmpty() || "[DONE]".equals(payloadText)) {
                        continue;
                    }
                    rawEvents.add(payloadText);
                    Object payload = safeJson(payloadText);
                    Object text = ApiSupport.firstPath(payload,
                            "answer", "data.answer", "content", "text", "delta", "choices.0.delta.content");
                    if (text instanceof String value && !value.isEmpty()) {
                        answerParts.add(value);
                    }
                    Object maybeFinal = ApiSupport.firstPath(payload, "final_answer", "data.final_answer");
                    if (maybeFinal instanceof String value && !value.isEmpty()) {
                        finalAnswer = value;
                    }
                }
            }
            String answer = finalAnswer == null ? String.join("", answerParts).trim() : finalAnswer;
            List<String> limitedEvents = rawEvents.subList(0, Math.min(rawEvents.size(), SSE_EVENT_LIMIT));
            Map<String, Object> parsed = ApiSupport.linkedMap();
            parsed.put("answer", answer);
            parsed.put("events", new ArrayList<>(limitedEvents));

            Map<String, Object> response = ApiSupport.linkedMap();
            response.put("status_code", status);
            response.put("content_type", contentType);
            response.put("raw_response", truncate(String.join("\n", rawEvents)));
            response.put("parsed_response", parsed);
            response.put("answer", answer);
            return response;
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection openConnection(String url, Map<String, String> headers,
                                             Map<String, Object> requestBody) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setDoOutput(true);
        for (Map.Entry<String, String> header : headers.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        try (OutputStream output = connection.getOutputStream()) {
            output.write(jsonSupport.writeCompact(requestBody).getBytes(StandardCharsets.UTF_8));
        }
        return connection;
    }

    private Map<String, String> buildHeaders(Map<String, Object> config) {
        Map<String, String> headers = ApiSupport.linkedMap();
        String transportMode = ApiSupport.stringValue(config.get("transport_mode"), DEFAULT_TRANSPORT_MODE);
        headers.put("content-type", "application/json");
        headers.put("accept", "sse".equals(transportMode) ? "text/event-stream" : "application/json");
        headers.put("connection", "close");
        String authorization = ApiSupport.stringValue(config.get("authorization"), "").trim();
        if (!authorization.isEmpty()) {
            headers.put("authorization", authorization);
        }
        String rawHeaderText = ApiSupport.stringValue(config.get("extra_headers"), "");
        if (!rawHeaderText.trim().isEmpty()) {
            Object rawHeaders;
            try {
                rawHeaders = strictMapper.readValue(rawHeaderText, Object.class);
            } catch (JsonProcessingException exception) {
                throw new IllegalArgumentException("JSON 配置必须是对象", exception);
            }
            if (!(rawHeaders instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("JSON 配置必须是对象");
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getValue() != null) {
                    headers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return headers;
    }

    private Map<String, Object> buildRequestBody(Map<String, Object> rowData, String bodyTemplate) {
        Object template;
        if (bodyTemplate == null || bodyTemplate.trim().isEmpty()) {
            template = jsonSupport.read(DEFAULT_BODY_TEMPLATE);
        } else {
            try {
                template = strictMapper.readValue(bodyTemplate, Object.class);
            } catch (JsonProcessingException exception) {
                throw new IllegalArgumentException("JSON 配置必须是对象", exception);
            }
        }
        if (!(template instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("JSON 配置必须是对象");
        }
        Map<String, Object> context = ApiSupport.linkedMap();
        context.put("user_input", rowData.get("user_input"));
        context.put("question", rowData.get("user_input"));
        context.put("row_data", rowData);
        Object rendered = renderTemplateValue(stringKeyedMap(map), context);
        if (!(rendered instanceof Map<?, ?> renderedMap)) {
            throw new IllegalArgumentException("请求体模板渲染后必须是 JSON 对象");
        }
        return stringKeyedMap(renderedMap);
    }

    private Object renderTemplateValue(Object value, Map<String, Object> context) {
        if (value instanceof String text) {
            return renderString(text, context);
        }
        if (value instanceof List<?> list) {
            List<Object> rendered = new ArrayList<>(list.size());
            for (Object item : list) {
                rendered.add(renderTemplateValue(item, context));
            }
            return rendered;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> rendered = ApiSupport.linkedMap();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                rendered.put(String.valueOf(entry.getKey()),
                        renderTemplateValue(entry.getValue(), context));
            }
            return rendered;
        }
        return value;
    }

    private Object renderString(String text, Map<String, Object> context) {
        Map<String, Object> flatContext = ApiSupport.linkedMap();
        flatContext.putAll(context);
        Object rawRowData = context.get("row_data");
        if (rawRowData instanceof Map<?, ?> rowData) {
            for (Map.Entry<?, ?> entry : rowData.entrySet()) {
                flatContext.put("row_data." + entry.getKey(), entry.getValue());
            }
        }
        String stripped = text.trim();
        for (Map.Entry<String, Object> entry : flatContext.entrySet()) {
            if (stripped.equals("{{" + entry.getKey() + "}}")) {
                return entry.getValue();
            }
        }
        String rendered = text;
        for (Map.Entry<String, Object> entry : flatContext.entrySet()) {
            Object rawValue = entry.getValue();
            String replacement = rawValue instanceof String stringValue
                    ? stringValue : jsonSupport.writeCompact(rawValue);
            rendered = rendered.replace("{{" + entry.getKey() + "}}", replacement);
        }
        return rendered;
    }

    private void extractEvalFields(Map<String, Object> responsePayload, Map<String, Object> mapping,
                                   Map<String, Object> extracted, Map<String, Object> errors) {
        Object parsed = responsePayload.get("parsed_response");
        Object rawText = responsePayload.get("raw_response");
        Map<String, Object> pathByField = ApiSupport.linkedMap();
        pathByField.put("response", ApiSupport.stringValue(mapping.get("response_path"), "")
                .trim().isEmpty() ? DEFAULT_RESPONSE_PATH : mapping.get("response_path"));
        pathByField.put("retrieved_contexts", mapping.get("retrieved_contexts_path"));
        pathByField.put("tool_calls", mapping.get("tool_calls_path"));
        pathByField.put("retrieved_context_ids", mapping.get("retrieved_context_ids_path"));

        for (Map.Entry<String, Object> entry : pathByField.entrySet()) {
            String path = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
            if (path.trim().isEmpty()) {
                continue;
            }
            Object value = parsed == null ? null : ApiSupport.getPath(parsed, path);
            if (value == null && "response".equals(entry.getKey())) {
                value = responsePayload.get("answer");
            }
            if (value == null) {
                errors.put(entry.getKey(), "响应字段路径不存在: " + path);
                continue;
            }
            extracted.put(entry.getKey(), value);
        }
        if (!extracted.containsKey("response") && rawText instanceof String text && !text.trim().isEmpty()) {
            extracted.put("response", text.trim());
        }
    }

    private Object safeJson(String value) {
        try {
            Object parsed = jsonSupport.read(value);
            return parsed == null ? ApiSupport.linkedMap() : parsed;
        } catch (Exception exception) {
            LOGGER.debug("Invalid SSE payload: {}", exception.getMessage());
            Map<String, Object> fallback = ApiSupport.linkedMap();
            fallback.put("text", value);
            return fallback;
        }
    }

    private String truncate(String value) {
        return value == null ? "" : value.substring(0, Math.min(RAW_RESPONSE_LIMIT, value.length()));
    }

    private String readResponse(InputStream stream) throws Exception {
        if (stream == null) {
            return "";
        }
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int length;
            while ((length = input.read(buffer)) != -1) {
                output.write(buffer, 0, length);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }

    private void requireEndpointUrl(Object value) {
        String url = ApiSupport.stringValue(value, "").trim();
        if (url.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "endpoint_url is required");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> stringKeyedMap(Map<?, ?> source) {
        Map<String, Object> result = ApiSupport.linkedMap();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }
}
