package com.aieval.platform.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class JsonSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(JsonSupport.class);

    private final ObjectMapper compactMapper = new ObjectMapper();
    private final ObjectMapper prettyMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public String writeCompact(Object value) {
        try {
            return compactMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize JSON", exception);
        }
    }

    public String writePretty(Object value) {
        try {
            return prettyMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize JSON", exception);
        }
    }

    public Object read(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            return compactMapper.readValue(json, Object.class);
        } catch (JsonProcessingException exception) {
            LOGGER.debug("Failed to parse JSON: {}", exception.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> readMap(String json) {
        Object value = read(json);
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    public List<Object> readList(String json) {
        Object value = read(json);
        return value instanceof List ? (List<Object>) value : null;
    }
}
