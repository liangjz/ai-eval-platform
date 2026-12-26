package com.aieval.platform.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Shared helpers for the resource-domain controllers.
 *
 * <p>Kept deliberately small: conversion of loosely typed request maps, stable
 * response ordering and the secret masking rules shared with the Python API.
 */
final class ApiSupport {

    private static final ObjectMapper CANONICAL_MAPPER =
            new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private ApiSupport() {
    }

    static <K, V> Map<K, V> linkedMap() {
        return new LinkedHashMap<>();
    }

    static String stringValue(Object value, String defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        return String.valueOf(value);
    }

    static boolean booleanValue(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            return "1".equals(trimmed) || Boolean.parseBoolean(trimmed);
        }
        return false;
    }

    static int intValue(Object value, int defaultValue) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.trim().isEmpty()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    static long longValue(Object value, long defaultValue) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.trim().isEmpty()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    static double doubleValue(Object value, double defaultValue) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.trim().isEmpty()) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /** Equivalent to Python json.dumps(..., sort_keys=True, separators=(",", ":")). */
    static String canonicalize(Object value) {
        try {
            return CANONICAL_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to canonicalize record", exception);
        }
    }

    /** Mirrors LLMConfigResponse.from_orm_with_mask. */
    static String maskApiKey(String key) {
        String value = key == null ? "" : key;
        if (value.length() > 8) {
            return value.substring(0, 3) + "****" + value.substring(value.length() - 4);
        }
        return "****";
    }

    /** Mirrors app.schemas.sensitive.mask_secret. */
    static String maskSecret(Object value) {
        String secret = value == null ? "" : String.valueOf(value);
        if (secret.isEmpty()) {
            return "";
        }
        if (secret.length() > 16) {
            return secret.substring(0, 8) + "****" + secret.substring(secret.length() - 4);
        }
        return "****";
    }

    /** Mirrors endpoint_eval.get_path. */
    static Object getPath(Object payload, String path) {
        String rawPath = path == null ? "" : path.trim();
        if (rawPath.isEmpty()) {
            return null;
        }
        Object current = payload;
        for (String part : rawPath.split("\\.")) {
            if (current instanceof Map<?, ?> map && map.containsKey(part)) {
                current = map.get(part);
            } else if (current instanceof List<?> list && isDigits(part)) {
                int index = Integer.parseInt(part);
                if (index < list.size()) {
                    current = list.get(index);
                } else {
                    return null;
                }
            } else {
                return null;
            }
        }
        return current;
    }

    /** Mirrors endpoint_eval._first_path. */
    static Object firstPath(Object payload, String... paths) {
        for (String path : paths) {
            Object value = getPath(payload, path);
            if (value != null && !"".equals(value)) {
                return value;
            }
        }
        return null;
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
}
