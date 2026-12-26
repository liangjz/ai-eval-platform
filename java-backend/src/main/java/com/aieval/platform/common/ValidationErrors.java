package com.aieval.platform.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FastAPI (Pydantic) 风格的 422 校验错误体。
 * <p>
 * 响应体结构:
 * <pre>
 * {"detail": [{"type": "missing", "loc": ["body", "name"], "msg": "Field required",
 *              "input": {...}}]}
 * </pre>
 */
public class ValidationErrors extends RuntimeException {

    private final List<Map<String, Object>> errors;

    public ValidationErrors(List<Map<String, Object>> errors) {
        super("Request validation failed");
        this.errors = errors;
    }

    public List<Map<String, Object>> getErrors() {
        return errors;
    }

    /**
     * 组装 FastAPI 422 响应体。
     */
    public Map<String, Object> body() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", errors);
        return body;
    }

    /* ---------- 错误条目构造 ---------- */

    public static Map<String, Object> missing(String field, Object input) {
        return error("missing", List.of("body", field), "Field required", input, null);
    }

    public static Map<String, Object> literalError(String field, Object input, String expected) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("expected", expected);
        return error("literal_error", List.of("body", field),
                "Input should be " + expected, input, ctx);
    }

    public static Map<String, Object> literalErrorMsg(String field, Object input, String expected, String message) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("expected", expected);
        return error("literal_error", List.of("body", field), message, input, ctx);
    }

    public static Map<String, Object> intParsing(String field, Object input) {
        return error("int_parsing", List.of("body", field),
                "Input should be a valid integer, unable to parse string as an integer", input, null);
    }

    public static Map<String, Object> floatParsing(String field, Object input) {
        return error("float_parsing", List.of("body", field),
                "Input should be a valid number, unable to parse string as a number", input, null);
    }

    public static Map<String, Object> boolParsing(String field, Object input) {
        return error("bool_parsing", List.of("body", field),
                "Input should be a valid boolean, unable to interpret input", input, null);
    }

    public static Map<String, Object> stringType(String field, Object input) {
        return error("string_type", List.of("body", field),
                "Input should be a valid string", input, null);
    }

    public static Map<String, Object> intType(String field, Object input) {
        return error("int_type", List.of("body", field),
                "Input should be a valid integer", input, null);
    }

    public static Map<String, Object> floatType(String field, Object input) {
        return error("float_type", List.of("body", field),
                "Input should be a valid number", input, null);
    }

    public static Map<String, Object> boolType(String field, Object input) {
        return error("bool_type", List.of("body", field),
                "Input should be a valid boolean", input, null);
    }

    public static Map<String, Object> listType(String field, Object input) {
        return error("list_type", List.of("body", field),
                "Input should be a valid list", input, null);
    }

    public static Map<String, Object> dictType(String field, Object input) {
        return error("dict_type", List.of("body", field),
                "Input should be a valid dictionary", input, null);
    }

    public static Map<String, Object> modelAttributesType(String field, Object input) {
        return error("model_attributes_type", List.of("body", field),
                "Input should be a valid dictionary or object to extract fields from", input, null);
    }

    public static Map<String, Object> valueError(String field, Object input, String message) {
        return error("value_error", List.of("body", field), message, input, null);
    }

    public static Map<String, Object> error(String type, List<String> loc, String msg, Object input,
                                            Map<String, Object> ctx) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("type", type);
        entry.put("loc", loc);
        entry.put("msg", msg);
        if (input != null) {
            entry.put("input", input);
        }
        if (ctx != null) {
            entry.put("ctx", ctx);
        }
        return entry;
    }

    /* ---------- 收集器 ---------- */

    public static final class Collector {
        private final List<Map<String, Object>> errors = new ArrayList<>();

        public void add(Map<String, Object> error) {
            errors.add(error);
        }

        public boolean isEmpty() {
            return errors.isEmpty();
        }

        public void throwIfAny() {
            if (!errors.isEmpty()) {
                throw new ValidationErrors(errors);
            }
        }

        public List<Map<String, Object>> getErrors() {
            return errors;
        }
    }
}
