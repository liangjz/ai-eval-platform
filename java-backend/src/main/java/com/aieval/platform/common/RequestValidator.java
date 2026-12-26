package com.aieval.platform.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * FastAPI (Pydantic) 风格请求体校验器。
 * <p>
 * 声明式描述各写操作端点的请求体 schema,按 Pydantic 字段声明顺序收集校验错误,
 * 最终抛出 {@link ValidationErrors}(HTTP 422,错误体为结构化数组)。
 * <p>
 * 对齐 Pydantic v2 行为:先做类型强制解析(str->int/float/bool、int->float、bool->int),
 * 解析失败或类型不符时按 Pydantic 的 type/msg 措辞生成错误。
 */
public final class RequestValidator {

    private RequestValidator() {
    }

    /* ========== 校验入口 ========== */

    /**
     * 对请求体执行一组字段校验。body 为原始 JSON 反序列化结果。
     */
    public static void validate(Map<String, Object> body, Consumer<Check> checks) {
        Check check = new Check(body);
        checks.accept(check);
        check.throwIfAny();
    }

    /* ========== 校验上下文 ========== */

    /** 收集一批字段校验错误。 */
    public static final class Check {
        private final Map<String, Object> body;
        private final List<Map<String, Object>> errors = new ArrayList<>();

        private Check(Map<String, Object> body) {
            this.body = body == null ? new LinkedHashMap<>() : body;
        }

        /** 以指定父字段为前缀,构造嵌套校验上下文(用于嵌套模型校验)。 */
        public Check nested(Map<String, Object> body, String parentField) {
            Check nested = new Check(body);
            nested.parent = parentField;
            return nested;
        }

        private String parent = null;

        /** 将内部收集的错误改写为带父字段前缀的 loc,并追加到本上下文。 */
        public void absorb(Check child) {
            for (Map<String, Object> error : child.errors) {
                Object locRaw = error.get("loc");
                if (locRaw instanceof List<?> loc && loc.size() >= 2) {
                    List<Object> prefixed = new ArrayList<>(loc);
                    prefixed.add(1, child.parent);
                    error.put("loc", prefixed);
                }
                errors.add(error);
            }
        }

        public Map<String, Object> body() {
            return body;
        }

        public Object raw(String field) {
            return body.get(field);
        }

        public boolean has(String field) {
            return body.containsKey(field) && body.get(field) != null;
        }

        public void throwIfAny() {
            if (!errors.isEmpty()) {
                throw new ValidationErrors(errors);
            }
        }

        public void addError(Map<String, Object> error) {
            errors.add(error);
        }

        public List<Map<String, Object>> errors() {
            return errors;
        }

        /* ---- 必填 ---- */

        /** 必填字段缺失(未提供或为 null)。 */
        public void required(String field) {
            if (!has(field)) {
                errors.add(ValidationErrors.missing(field, body));
            }
        }

        /* ---- 字符串 ---- */

        /** 字符串字段:必填 + 类型(str)。Pydantic 对 int/float 等非 str 类型直接报 string_type。 */
        public void str(String field) {
            required(field);
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof String)) {
                    errors.add(ValidationErrors.stringType(field, value));
                }
            }
        }

        /* ---- 整数 ---- */

        /** 字符串字段(可选):仅当存在且非 null 时校验类型。 */
        public void optionalStr(String field) {
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof String)) {
                    errors.add(ValidationErrors.stringType(field, value));
                }
            }
        }

        /** 整数字段:必填 + int 解析(Pydantic 允许 "123"->123, 1.0->1)。 */
        public void integer(String field) {
            required(field);
            if (has(field)) {
                coerceInt(field, body.get(field));
            }
        }

        /** 可选整数:仅当存在且非 null 时校验类型。 */
        public void optionalInteger(String field) {
            if (has(field)) {
                coerceInt(field, body.get(field));
            }
        }

        private void coerceInt(String field, Object value) {
            if (value instanceof Integer || value instanceof Long) {
                return;
            }
            if (value instanceof Boolean) {
                errors.add(ValidationErrors.intParsing(field, value));
                return;
            }
            if (value instanceof String text) {
                try {
                    Long.parseLong(text.trim());
                    return;
                } catch (NumberFormatException ignored) {
                    // fall through
                }
                try {
                    Double.parseDouble(text.trim());
                    errors.add(ValidationErrors.intParsing(field, value));
                    return;
                } catch (NumberFormatException ignored) {
                    // fall through
                }
                errors.add(ValidationErrors.intParsing(field, value));
                return;
            }
            if (value instanceof Double || value instanceof Float) {
                double d = ((Number) value).doubleValue();
                if (d == Math.rint(d) && !Double.isInfinite(d)) {
                    return;
                }
                errors.add(ValidationErrors.intParsing(field, value));
                return;
            }
            errors.add(ValidationErrors.intType(field, value));
        }

        /* ---- 浮点 ---- */

        /** 浮点字段:必填 + float 解析(Pydantic 允许 "1.5"->1.5, 1->1.0)。 */
        public void decimal(String field) {
            required(field);
            if (has(field)) {
                coerceFloat(field, body.get(field));
            }
        }

        /** 可选浮点:仅当存在时校验。 */
        public void optionalDecimal(String field) {
            if (has(field)) {
                coerceFloat(field, body.get(field));
            }
        }

        private void coerceFloat(String field, Object value) {
            if (value instanceof Number) {
                return;
            }
            if (value instanceof String text) {
                try {
                    Double.parseDouble(text.trim());
                    return;
                } catch (NumberFormatException ignored) {
                    // fall through
                }
                errors.add(ValidationErrors.floatParsing(field, value));
                return;
            }
            errors.add(ValidationErrors.floatType(field, value));
        }

        /* ---- 布尔 ---- */

        /** 布尔字段:必填 + bool 解析。 */
        public void bool(String field) {
            required(field);
            if (has(field)) {
                coerceBool(field, body.get(field));
            }
        }

        /** 可选布尔:仅当存在时校验。 */
        public void optionalBool(String field) {
            if (has(field)) {
                coerceBool(field, body.get(field));
            }
        }

        private void coerceBool(String field, Object value) {
            if (value instanceof Boolean) {
                return;
            }
            if (value instanceof String text) {
                String lower = text.trim().toLowerCase();
                if (Set.of("true", "false", "1", "0", "yes", "no", "on", "off").contains(lower)) {
                    return;
                }
                errors.add(ValidationErrors.boolParsing(field, value));
                return;
            }
            if (value instanceof Number) {
                errors.add(ValidationErrors.boolParsing(field, value));
                return;
            }
            errors.add(ValidationErrors.boolType(field, value));
        }

        /* ---- 列表 / 字典 ---- */

        /** 列表字段:必填 + list 类型。 */
        public void list(String field) {
            required(field);
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof List<?>)) {
                    errors.add(ValidationErrors.listType(field, value));
                }
            }
        }

        /** 可选列表:仅当存在时校验。 */
        public void optionalList(String field) {
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof List<?>)) {
                    errors.add(ValidationErrors.listType(field, value));
                }
            }
        }

        /** 字典字段:必填 + dict 类型。 */
        public void dict(String field) {
            required(field);
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof Map<?, ?>)) {
                    errors.add(ValidationErrors.dictType(field, value));
                }
            }
        }

        /** 可选字典:仅当存在时校验。 */
        public void optionalDict(String field) {
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof Map<?, ?>)) {
                    errors.add(ValidationErrors.dictType(field, value));
                }
            }
        }

        /* ---- 字面量枚举 ---- */

        /**
         * 字面量枚举:值必须命中允许列表。
         *
         * @param expected 用于 msg 与 ctx 的展示文本,如 "'offline' or 'endpoint'"
         */
        public void literal(String field, String expected, String... allowed) {
            required(field);
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof String text)) {
                    errors.add(ValidationErrors.literalError(field, value, expected));
                    return;
                }
                boolean hit = false;
                for (String candidate : allowed) {
                    if (candidate.equals(text)) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    errors.add(ValidationErrors.literalError(field, value, expected));
                }
            }
        }

        /** 可选字面量枚举:仅当存在时校验。 */
        public void optionalLiteral(String field, String expected, String... allowed) {
            if (has(field)) {
                Object value = body.get(field);
                if (!(value instanceof String text)) {
                    errors.add(ValidationErrors.literalError(field, value, expected));
                    return;
                }
                boolean hit = false;
                for (String candidate : allowed) {
                    if (candidate.equals(text)) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    errors.add(ValidationErrors.literalError(field, value, expected));
                }
            }
        }

        /** 自定义 ValueError(用于 model_validator 类业务校验)。 */
        public void valueError(String field, String message) {
            errors.add(ValidationErrors.valueError(field, body.get(field), message));
        }

        /** 直接追加一条原始错误。 */
        public void add(String type, String field, String msg, Object input, Map<String, Object> ctx) {
            errors.add(ValidationErrors.error(type, field == null ? List.of() : List.of("body", field),
                    msg, input, ctx));
        }

        /** 全部错误(按收集顺序)。 */
        public Set<String> fieldNames() {
            Set<String> names = new LinkedHashSet<>();
            for (Map<String, Object> error : errors) {
                Object loc = error.get("loc");
                if (loc instanceof List<?> list && list.size() >= 2) {
                    names.add(String.valueOf(list.get(1)));
                }
            }
            return names;
        }
    }
}
