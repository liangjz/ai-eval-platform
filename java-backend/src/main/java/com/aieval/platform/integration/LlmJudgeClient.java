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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.prompt.PromptManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenAI-compatible JSON judge client backed by {@link java.net.http.HttpClient}.
 *
 * <p>Port of {@code OpenAIJudgeClient} in the Python evaluation engine. A JSON-mode
 * request is attempted first; any failure falls back to one request without
 * {@code response_format}, exactly as the Python implementation does.</p>
 */
public class LlmJudgeClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(LlmJudgeClient.class);

    private static final double DEFAULT_TEMPERATURE = 0.01;
    private static final int DEFAULT_MAX_TOKENS = 1024;
    private static final int MAX_TOKENS_CAP = 1200;
    private static final int MAX_RETRIES = 2;
    private static final long RETRY_BACKOFF_MS = 60_000L;
    private static final long RETRY_BACKOFF_MAX_MS = 120_000L;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(180);
    private static final int ERROR_SNIPPET_LIMIT = 200;
    private static final String CHAT_COMPLETIONS_PATH = "/chat/completions";

    private static final String KEY_MODEL = "model";
    private static final String KEY_MESSAGES = "messages";
    private static final String KEY_TEMPERATURE = "temperature";
    private static final String KEY_MAX_TOKENS = "max_tokens";
    private static final String KEY_RESPONSE_FORMAT = "response_format";
    private static final String KEY_TYPE = "type";
    private static final String KEY_JSON_OBJECT = "json_object";
    private static final String KEY_ROLE = "role";
    private static final String KEY_CONTENT = "content";
    private static final String KEY_CHOICES = "choices";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_SCORE = "score";
    private static final String KEY_REASON = "reason";

    private static final Pattern JSON_OBJECT_RE = Pattern.compile("\\{.*\\}", Pattern.DOTALL);

    private final JsonSupport jsonSupport = new JsonSupport();
    private final String model;
    private final Object temperature;
    private final int maxTokens;
    private final String endpoint;
    private final String apiKey;
    private final HttpClient httpClient;

    private List<Map<String, Object>> lastMessages;
    private String lastRawResponse;

    public LlmJudgeClient(Map<String, Object> llmConfig) {
        Map<String, Object> config = llmConfig == null ? new LinkedHashMap<>() : llmConfig;
        this.model = String.valueOf(config.getOrDefault(KEY_MODEL, config.get("model_name")));
        Object configuredTemperature = config.get(KEY_TEMPERATURE);
        this.temperature = configuredTemperature == null ? DEFAULT_TEMPERATURE : configuredTemperature;
        this.maxTokens = resolveMaxTokens(config.get(KEY_MAX_TOKENS));
        String baseUrl = String.valueOf(config.getOrDefault("api_base_url", ""));
        this.endpoint = normalizeEndpoint(baseUrl);
        this.apiKey = String.valueOf(config.getOrDefault("api_key", ""));
        this.httpClient = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build();
    }

    /** Send a judge payload and parse the JSON object returned by the model. */
    public Map<String, Object> judgeJson(Map<String, Object> payload) {
        String userPrompt = jsonSupport.writeCompact(payload);
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(systemMessage());
        messages.add(userMessage(userPrompt));
        this.lastMessages = messages;
        this.lastRawResponse = null;
        LOGGER.info("LLM judge request prepared: model={}, messages={}", model, messages.size());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put(KEY_MODEL, model);
        body.put(KEY_MESSAGES, messages);
        body.put(KEY_TEMPERATURE, temperature);
        body.put(KEY_MAX_TOKENS, maxTokens);
        Map<String, Object> responseFormat = new LinkedHashMap<>();
        responseFormat.put(KEY_TYPE, KEY_JSON_OBJECT);
        body.put(KEY_RESPONSE_FORMAT, responseFormat);

        HttpResponse<String> response;
        try {
            response = send(body);
        } catch (Exception exception) {
            LOGGER.warn("Judge JSON mode failed, retrying without response_format: {}", exception.toString());
            body.remove(KEY_RESPONSE_FORMAT);
            try {
                response = send(body);
            } catch (Exception retryException) {
                throw new IllegalStateException("Judge request failed without response_format", retryException);
            }
        }

        String content = extractContent(parseResponse(response));
        this.lastRawResponse = content;
        return parseJsonObject(content);
    }

    public List<Map<String, Object>> getLastMessages() {
        return lastMessages;
    }

    public String getLastRawResponse() {
        return lastRawResponse;
    }

    private Map<String, Object> systemMessage() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put(KEY_ROLE, "system");
        message.put(KEY_CONTENT, PromptManager.JUDGE_SYSTEM_PROMPT);
        return message;
    }

    private Map<String, Object> userMessage(String userPrompt) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put(KEY_ROLE, "user");
        message.put(KEY_CONTENT, userPrompt);
        return message;
    }

    private HttpResponse<String> send(Map<String, Object> body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(jsonSupport.writeCompact(body), StandardCharsets.UTF_8))
                .build();
        int attempt = 0;
        while (true) {
            try {
                HttpResponse<String> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status >= 400) {
                    String message = "LLM returned HTTP " + status + ": " + snippet(response.body());
                    if (status == 429 || status >= 500) {
                        throw new RetryableException(message);
                    }
                    throw new IllegalStateException(message);
                }
                return response;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Judge request interrupted", exception);
            } catch (Exception exception) {
                if (attempt >= MAX_RETRIES || !isRetryable(exception)) {
                    throw exception;
                }
                attempt++;
                long backoffMs = RETRY_BACKOFF_MS * attempt;
                if (backoffMs > RETRY_BACKOFF_MAX_MS) {
                    backoffMs = RETRY_BACKOFF_MAX_MS;
                }
                if (exception instanceof RetryableException) {
                    LOGGER.warn("LLM request retryable failure, waiting {}ms before retry {}/{}: {}",
                            backoffMs, attempt, MAX_RETRIES, exception.getMessage());
                } else {
                    LOGGER.warn("Judge request failed, waiting {}ms before retry {}/{}",
                            backoffMs, attempt, MAX_RETRIES, exception);
                }
                sleepQuietly(backoffMs);
            }
        }
    }

    private static boolean isRetryable(Exception exception) {
        return exception instanceof RetryableException || exception instanceof java.io.IOException;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Judge retry sleep interrupted", exception);
        }
    }

    private Map<String, Object> parseResponse(HttpResponse<String> response) {
        Map<String, Object> parsed = jsonSupport.readMap(response.body());
        if (parsed == null) {
            throw new IllegalStateException("Judge response is not a JSON object: "
                    + snippet(response.body()));
        }
        return parsed;
    }

    private String extractContent(Map<String, Object> response) {
        Object rawChoices = response.get(KEY_CHOICES);
        if (!(rawChoices instanceof List<?> choices) || choices.isEmpty()
                || !(choices.get(0) instanceof Map<?, ?> choice)) {
            return "";
        }
        Object rawMessage = choice.get(KEY_MESSAGE);
        if (!(rawMessage instanceof Map<?, ?> message)) {
            return "";
        }
        Object content = message.get(KEY_CONTENT);
        return content == null ? "" : String.valueOf(content);
    }

    private Map<String, Object> parseJsonObject(String content) {
        Map<String, Object> parsed = jsonSupport.readMap(content);
        if (parsed == null) {
            Matcher matcher = JSON_OBJECT_RE.matcher(content);
            if (!matcher.find()) {
                throw new IllegalArgumentException("Judge response is not JSON: " + snippet(content));
            }
            parsed = jsonSupport.readMap(matcher.group());
            if (parsed == null) {
                throw new IllegalArgumentException("Judge response is not JSON: " + snippet(content));
            }
        }
        return parsed;
    }

    private static int resolveMaxTokens(Object configured) {
        int value = DEFAULT_MAX_TOKENS;
        if (configured instanceof Number number) {
            value = number.intValue();
        } else if (configured != null && !String.valueOf(configured).isBlank()) {
            value = Integer.parseInt(String.valueOf(configured).trim());
        }
        if (value <= 0) {
            value = DEFAULT_MAX_TOKENS;
        }
        return Math.min(value, MAX_TOKENS_CAP);
    }

    private static String normalizeEndpoint(String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.strip();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.endsWith(CHAT_COMPLETIONS_PATH)) {
            return normalized;
        }
        return normalized + CHAT_COMPLETIONS_PATH;
    }

    private static String snippet(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= ERROR_SNIPPET_LIMIT ? text : text.substring(0, ERROR_SNIPPET_LIMIT);
    }

    private static final class RetryableException extends Exception {
        private static final long serialVersionUID = 1L;

        private RetryableException(String message) {
            super(message);
        }
    }
}
