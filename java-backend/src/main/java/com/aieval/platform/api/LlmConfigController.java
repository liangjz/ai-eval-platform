package com.aieval.platform.api;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.persistence.DatabaseService;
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
@RequestMapping("/api/llm-configs")
public class LlmConfigController {

    private static final Logger LOGGER = LoggerFactory.getLogger(LlmConfigController.class);

    private static final String TABLE = "llm_configs";
    private static final String NOT_FOUND = "LLM config not found";
    private static final String DEFAULT_PROVIDER = "openai";
    private static final double DEFAULT_TEMPERATURE = 0.01;
    private static final int DEFAULT_MAX_TOKENS = 1024;
    private static final int SMOKE_MAX_TOKENS = 128;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int SAMPLE_LIMIT = 500;

    private final DatabaseService databaseService;
    private final JsonSupport jsonSupport;

    public LlmConfigController(DatabaseService databaseService, JsonSupport jsonSupport) {
        this.databaseService = databaseService;
        this.jsonSupport = jsonSupport;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> row : databaseService.query("SELECT * FROM " + TABLE + " ORDER BY id")) {
            response.add(toResponse(row));
        }
        return response;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.str("api_base_url");
            check.str("api_key");
            check.str("model_name");
            check.optionalDecimal("temperature");
            check.optionalInteger("max_tokens");
            check.optionalBool("is_default");
        });
        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("provider", payload.getOrDefault("provider", DEFAULT_PROVIDER));
        values.put("api_base_url", payload.get("api_base_url"));
        values.put("api_key", payload.get("api_key"));
        values.put("model_name", payload.get("model_name"));
        values.put("temperature", ApiSupport.doubleValue(payload.get("temperature"), DEFAULT_TEMPERATURE));
        values.put("max_tokens", ApiSupport.intValue(payload.get("max_tokens"), DEFAULT_MAX_TOKENS));
        values.put("is_default", ApiSupport.booleanValue(payload.get("is_default")));
        values.put("created_at", now);
        values.put("updated_at", now);
        long id = databaseService.insert(TABLE, values);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(findOrThrow(id)));
    }

    @GetMapping("/{configId}")
    public Map<String, Object> get(@PathVariable("configId") long configId) {
        return toResponse(findOrThrow(configId));
    }

    @PutMapping("/{configId}")
    public Map<String, Object> update(@PathVariable("configId") long configId,
                                      @RequestBody Map<String, Object> payload) {
        findOrThrow(configId);
        Map<String, Object> values = ApiSupport.linkedMap();
        assignIfPresent(values, payload, "name");
        assignIfPresent(values, payload, "provider");
        assignIfPresent(values, payload, "api_base_url");
        assignIfPresent(values, payload, "api_key");
        assignIfPresent(values, payload, "model_name");
        if (payload.containsKey("temperature")) {
            values.put("temperature", ApiSupport.doubleValue(payload.get("temperature"), DEFAULT_TEMPERATURE));
        }
        if (payload.containsKey("max_tokens")) {
            values.put("max_tokens", ApiSupport.intValue(payload.get("max_tokens"), DEFAULT_MAX_TOKENS));
        }
        if (payload.containsKey("is_default")) {
            values.put("is_default", ApiSupport.booleanValue(payload.get("is_default")));
        }
        values.put("updated_at", LocalDateTime.now());
        databaseService.update(TABLE, values, "id = ?", configId);
        return toResponse(findOrThrow(configId));
    }

    @DeleteMapping("/{configId}")
    public ResponseEntity<Void> delete(@PathVariable("configId") long configId) {
        findOrThrow(configId);
        databaseService.execute("DELETE FROM " + TABLE + " WHERE id = ?", configId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{configId}/test")
    public Map<String, Object> test(@PathVariable("configId") long configId) {
        return runSmokeTest(findOrThrow(configId));
    }

    @PostMapping("/test-draft")
    public Map<String, Object> testDraft(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.str("api_base_url");
            check.str("api_key");
            check.str("model_name");
            check.optionalDecimal("temperature");
            check.optionalInteger("max_tokens");
            check.optionalBool("is_default");
        });
        Map<String, Object> draft = ApiSupport.linkedMap();
        draft.put("api_base_url", payload.get("api_base_url"));
        draft.put("api_key", payload.get("api_key"));
        draft.put("model_name", payload.get("model_name"));
        draft.put("max_tokens", ApiSupport.intValue(payload.get("max_tokens"), DEFAULT_MAX_TOKENS));
        draft.put("temperature", ApiSupport.doubleValue(payload.get("temperature"), DEFAULT_TEMPERATURE));
        return runSmokeTest(draft);
    }

    private Map<String, Object> findOrThrow(long configId) {
        Map<String, Object> row = databaseService.queryOne("SELECT * FROM " + TABLE + " WHERE id = ?", configId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return row;
    }

    private Map<String, Object> toResponse(Map<String, Object> row) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", row.get("id"));
        response.put("name", row.get("name"));
        response.put("provider", row.get("provider"));
        response.put("api_base_url", row.get("api_base_url"));
        response.put("api_key_masked", ApiSupport.maskApiKey(ApiSupport.stringValue(row.get("api_key"), "")));
        response.put("model_name", row.get("model_name"));
        response.put("temperature", row.get("temperature"));
        response.put("max_tokens", row.get("max_tokens"));
        response.put("is_default", ApiSupport.booleanValue(row.get("is_default")));
        response.put("created_at", row.get("created_at"));
        response.put("updated_at", row.get("updated_at"));
        return response;
    }

    private Map<String, Object> runSmokeTest(Map<String, Object> config) {
        long started = System.nanoTime();
        try {
            String baseUrl = ApiSupport.stringValue(config.get("api_base_url"), "").trim();
            if (baseUrl.endsWith("/")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            String url = baseUrl + "/chat/completions";

            Map<String, Object> body = ApiSupport.linkedMap();
            body.put("model", ApiSupport.stringValue(config.get("model_name"), ""));
            List<Map<String, Object>> messages = new ArrayList<>();
            Map<String, Object> message = ApiSupport.linkedMap();
            message.put("role", "user");
            message.put("content", "请用一句话介绍你自己。");
            messages.add(message);
            body.put("messages", messages);
            int maxTokens = ApiSupport.intValue(config.get("max_tokens"), SMOKE_MAX_TOKENS);
            body.put("max_tokens", Math.min(maxTokens == 0 ? SMOKE_MAX_TOKENS : maxTokens, SMOKE_MAX_TOKENS));
            double temperature = ApiSupport.doubleValue(config.get("temperature"), DEFAULT_TEMPERATURE);
            body.put("temperature", temperature == 0.0 ? DEFAULT_TEMPERATURE : temperature);

            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            try {
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Authorization",
                        "Bearer " + ApiSupport.stringValue(config.get("api_key"), ""));
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(jsonSupport.writeCompact(body).getBytes(StandardCharsets.UTF_8));
                }

                int status = connection.getResponseCode();
                InputStream stream = status >= HttpStatus.BAD_REQUEST.value()
                        ? connection.getErrorStream() : connection.getInputStream();
                String responseBody = readAll(stream);
                if (status >= HttpStatus.BAD_REQUEST.value()) {
                    throw new IllegalStateException("HTTP " + status + " " + connection.getResponseMessage()
                            + ": " + responseBody);
                }

                String sampleOutput = extractSampleOutput(jsonSupport.read(responseBody));
                double latency = (System.nanoTime() - started) / 1_000_000.0;
                return testResult(true, "Connection successful", round2(latency),
                        sampleOutput.substring(0, Math.min(SAMPLE_LIMIT, sampleOutput.length())));
            } finally {
                connection.disconnect();
            }
        } catch (Exception exception) {
            LOGGER.warn("LLM smoke test failed", exception);
            return testResult(false, "Connection failed: " + exception.getMessage(), null, null);
        }
    }

    private String extractSampleOutput(Object parsed) {
        if (!(parsed instanceof Map<?, ?> root)) {
            return "";
        }
        Object choices = root.get("choices");
        if (!(choices instanceof List<?> choiceList) || choiceList.isEmpty()) {
            return "";
        }
        Object first = choiceList.get(0);
        if (!(first instanceof Map<?, ?> choice)) {
            return "";
        }
        Object message = choice.get("message");
        if (!(message instanceof Map<?, ?> messageMap)) {
            return "";
        }
        Object content = messageMap.get("content");
        return content == null ? "" : String.valueOf(content);
    }

    private Map<String, Object> testResult(Boolean success, String message, Double latencyMs, String sampleOutput) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("success", success);
        response.put("message", message);
        response.put("latency_ms", latencyMs);
        response.put("sample_output", sampleOutput);
        return response;
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private String readAll(InputStream stream) throws Exception {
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

    private void assignIfPresent(Map<String, Object> target, Map<String, Object> payload, String key) {
        if (payload.containsKey(key)) {
            target.put(key, payload.get(key));
        }
    }

    private void requireFields(Map<String, Object> payload, String... fields) {
        for (String field : fields) {
            Object value = payload.get(field);
            if (value == null || (value instanceof String text && text.trim().isEmpty())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "field required: " + field);
            }
        }
    }
}
