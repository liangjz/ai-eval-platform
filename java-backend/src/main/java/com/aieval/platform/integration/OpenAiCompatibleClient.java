package com.aieval.platform.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.aieval.platform.common.JsonSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal OpenAI-compatible chat client shared by the Java evaluation engines.
 */
public class OpenAiCompatibleClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpenAiCompatibleClient.class);

    private static final int MAX_ATTEMPTS = 3;
    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final int DEFAULT_MAX_TOKENS = 2048;
    private static final int MAX_TOKEN_CAP = 2000;
    private static final double DEFAULT_TEMPERATURE = 0.2;
    private static final long RETRY_BASE_MILLIS = 200L;

    private final JsonSupport jsonSupport;
    private final String endpoint;
    private final String authorization;
    private final String model;
    private final double temperature;
    private final int maxTokens;
    private final Duration requestTimeout;
    private final HttpClient httpClient;

    public OpenAiCompatibleClient(JsonSupport jsonSupport, Map<String, Object> config) {
        this(
                jsonSupport,
                requiredString(config, "api_base_url"),
                requiredString(config, "api_key"),
                requiredString(config, "model_name"),
                optionalDouble(config.get("temperature"), DEFAULT_TEMPERATURE),
                optionalInt(config.get("max_tokens"), DEFAULT_MAX_TOKENS),
                Duration.ofSeconds(180));
    }

    public OpenAiCompatibleClient(
            JsonSupport jsonSupport,
            String baseUrl,
            String apiKey,
            String model,
            double temperature,
            int maxTokens,
            Duration requestTimeout) {
        this.jsonSupport = jsonSupport;
        String normalizedBaseUrl = baseUrl == null ? "" : baseUrl.strip();
        while (normalizedBaseUrl.endsWith("/")) {
            normalizedBaseUrl = normalizedBaseUrl.substring(0, normalizedBaseUrl.length() - 1);
        }
        this.endpoint = normalizedBaseUrl + "/chat/completions";
        String rawKey = apiKey == null ? "" : apiKey.strip();
        this.authorization = rawKey.startsWith("Bearer ") ? rawKey : "Bearer " + rawKey;
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = Math.min(maxTokens, MAX_TOKEN_CAP);
        this.requestTimeout = requestTimeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .build();
    }

    public String chat(List<Map<String, Object>> messages, boolean asJson) {
        IllegalStateException lastException = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            boolean structured = asJson && attempt == 1;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("messages", messages);
            payload.put("temperature", temperature);
            payload.put("max_tokens", maxTokens);
            if (structured) {
                Map<String, Object> responseFormat = new LinkedHashMap<>();
                responseFormat.put("type", "json_object");
                payload.put("response_format", responseFormat);
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(requestTimeout)
                        .header("content-type", "application/json")
                        .header("accept", "application/json")
                        .header("authorization", authorization)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                jsonSupport.writeCompact(payload), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("LLM API 返回 HTTP " + response.statusCode());
                }
                return extractContent(response.body());
            } catch (Exception exception) {
                lastException = exception instanceof IllegalStateException
                        ? (IllegalStateException) exception
                        : new IllegalStateException("LLM 调用失败", exception);
                LOGGER.warn("LLM 调用失败，第 {} 次尝试", attempt, exception);
                if (attempt < MAX_ATTEMPTS) {
                    sleepBeforeRetry(attempt);
                }
            }
        }
        throw lastException == null ? new IllegalStateException("LLM 调用失败") : lastException;
    }

    private String extractContent(String responseBody) {
        Map<String, Object> root = jsonSupport.readMap(responseBody);
        List<Object> choices = root == null ? null : asList(root.get("choices"));
        if (choices == null || choices.isEmpty() || !(choices.get(0) instanceof Map<?, ?> firstChoice)) {
            throw new IllegalStateException("LLM 响应缺少 choices");
        }
        Object messageValue = firstChoice.get("message");
        if (!(messageValue instanceof Map<?, ?> message)) {
            throw new IllegalStateException("LLM 响应缺少 choices.0.message");
        }
        Object content = message.get("content");
        return content == null ? "" : String.valueOf(content);
    }

    private void sleepBeforeRetry(int attempt) {
        try {
            TimeUnit.MILLISECONDS.sleep(RETRY_BASE_MILLIS * attempt);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("LLM 重试被中断", exception);
        }
    }

    public static List<Object> asList(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return null;
    }

    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return result;
        }
        return null;
    }

    private static String requiredString(Map<String, Object> config, String key) {
        Object value = config == null ? null : config.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException("LLM 配置缺少 " + key);
        }
        return String.valueOf(value).strip();
    }

    private static double optionalDouble(Object value, double defaultValue) {
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }

    private static int optionalInt(Object value, int defaultValue) {
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        try {
            return (int) Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }
}
