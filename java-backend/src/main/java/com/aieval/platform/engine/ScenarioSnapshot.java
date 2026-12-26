package com.aieval.platform.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.aieval.platform.persistence.DatabaseService;

/**
 * Freeze and hydrate the scenario configuration attached to an evaluation task.
 *
 * <p>Port of {@code app.core.scenario_snapshot}. All maps are insertion-ordered so
 * the persisted JSON stays byte-for-byte predictable.</p>
 */
public final class ScenarioSnapshot {

    private static final String KEY_ID = "id";
    private static final String KEY_NAME = "name";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_SCENE_TYPE = "scene_type";
    private static final String KEY_SAMPLE_TYPE = "sample_type";
    private static final String KEY_IS_PRESET = "is_preset";
    private static final String KEY_METRICS = "metrics";
    private static final String KEY_METRIC_DEFINITION_ID = "metric_definition_id";
    private static final String KEY_METRIC_DEFINITION = "metric_definition";
    private static final String KEY_WEIGHT = "weight";
    private static final String KEY_PASS_THRESHOLD = "pass_threshold";
    private static final String KEY_PROMPT_OVERRIDE = "prompt_override";
    private static final String KEY_DISPLAY_NAME = "display_name";
    private static final String KEY_METRIC_TYPE = "metric_type";
    private static final String KEY_CONFIG = "config";
    private static final String KEY_CATEGORY = "category";
    private static final String KEY_IS_BUILTIN = "is_builtin";
    private static final String KEY_SCENARIO_ID = "scenario_id";
    private static final String UNKNOWN_METRIC = "Unknown Metric";

    private static final String LOAD_METRICS_SQL =
            "SELECT sm.id AS id, sm.metric_definition_id AS metric_definition_id, "
                    + "sm.weight AS weight, sm.pass_threshold AS pass_threshold, "
                    + "sm.prompt_override AS prompt_override, "
                    + "md.id AS md_id, md.name AS md_name, md.display_name AS display_name, "
                    + "md.metric_type AS metric_type, md.config AS config, "
                    + "md.category AS category, md.is_builtin AS is_builtin "
                    + "FROM scenario_metrics sm LEFT JOIN metric_definitions md ON md.id = sm.metric_definition_id "
                    + "WHERE sm.scenario_id = ? ORDER BY sm.id";

    private ScenarioSnapshot() {
    }

    /** Freeze scenario configuration and scenario-level metric overrides into a task snapshot. */
    public static Map<String, Object> build(Map<String, Object> scenario,
                                            List<Map<String, Object>> overrides,
                                            DatabaseService db) {
        Map<Object, Map<String, Object>> overrideMap = overrideMap(overrides);
        List<Map<String, Object>> metrics = new ArrayList<>();
        List<Map<String, Object>> sourceMetrics = loadScenarioMetrics(scenario, db);
        sourceMetrics.sort(Comparator.comparingLong(row -> toLong(row.get(KEY_ID))));

        for (Map<String, Object> source : sourceMetrics) {
            Object definitionId = source.get(KEY_METRIC_DEFINITION_ID);
            if (definitionId == null) {
                continue;
            }
            Map<String, Object> override = overrideMap.get(toLong(definitionId));
            if (override == null) {
                override = Collections.emptyMap();
            }
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_ID, source.get(KEY_ID));
            metric.put(KEY_METRIC_DEFINITION_ID, definitionId);
            metric.put(KEY_WEIGHT, override.containsKey(KEY_WEIGHT)
                    ? override.get(KEY_WEIGHT) : source.get(KEY_WEIGHT));
            metric.put(KEY_PASS_THRESHOLD, override.containsKey(KEY_PASS_THRESHOLD)
                    ? override.get(KEY_PASS_THRESHOLD) : source.get(KEY_PASS_THRESHOLD));
            metric.put(KEY_PROMPT_OVERRIDE, override.containsKey(KEY_PROMPT_OVERRIDE)
                    ? override.get(KEY_PROMPT_OVERRIDE) : source.get(KEY_PROMPT_OVERRIDE));
            metric.put(KEY_METRIC_DEFINITION, metricDefinition(source));
            metrics.add(metric);
        }

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put(KEY_ID, scenario.get(KEY_ID));
        snapshot.put(KEY_NAME, scenario.get(KEY_NAME));
        snapshot.put(KEY_DESCRIPTION, scenario.get(KEY_DESCRIPTION));
        snapshot.put(KEY_SCENE_TYPE, scenario.get(KEY_SCENE_TYPE));
        snapshot.put(KEY_SAMPLE_TYPE, snapshotValue(scenario, KEY_SAMPLE_TYPE));
        snapshot.put(KEY_IS_PRESET, snapshotValue(scenario, KEY_IS_PRESET));
        snapshot.put(KEY_METRICS, metrics);
        return snapshot;
    }

    /** Hydrate a frozen snapshot into the lightweight metric descriptors used by the engine. */
    public static List<Map<String, Object>> restore(Map<String, Object> snapshot) {
        List<Map<String, Object>> hydrated = new ArrayList<>();
        if (snapshot == null) {
            return hydrated;
        }
        Object rawMetrics = snapshot.get(KEY_METRICS);
        if (!(rawMetrics instanceof List<?> metricList)) {
            return hydrated;
        }
        for (Object rawItem : metricList) {
            if (!(rawItem instanceof Map<?, ?> rawMap)) {
                continue;
            }
            Map<String, Object> item = stringKeyed(rawMap);
            Map<String, Object> definition = asMap(item.get(KEY_METRIC_DEFINITION));
            String name = text(definition.get(KEY_NAME));
            String displayName = text(definition.get(KEY_DISPLAY_NAME));
            if (displayName.isEmpty()) {
                displayName = name.isEmpty() ? UNKNOWN_METRIC : name;
            }
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_ID, item.get(KEY_ID));
            metric.put(KEY_SCENARIO_ID, snapshot.get(KEY_ID));
            metric.put(KEY_METRIC_DEFINITION_ID, item.get(KEY_METRIC_DEFINITION_ID));
            metric.put(KEY_WEIGHT, item.containsKey(KEY_WEIGHT) ? item.get(KEY_WEIGHT) : 1.0D);
            metric.put(KEY_PASS_THRESHOLD, item.get(KEY_PASS_THRESHOLD));
            metric.put(KEY_PROMPT_OVERRIDE, item.get(KEY_PROMPT_OVERRIDE));
            metric.put(KEY_NAME, name);
            metric.put(KEY_DISPLAY_NAME, displayName);
            metric.put(KEY_METRIC_TYPE, definition.get(KEY_METRIC_TYPE));
            metric.put(KEY_CONFIG, asMap(definition.get(KEY_CONFIG)));
            metric.put(KEY_CATEGORY, definition.get(KEY_CATEGORY));
            metric.put(KEY_IS_BUILTIN, definition.get(KEY_IS_BUILTIN) == null
                    ? Boolean.FALSE : definition.get(KEY_IS_BUILTIN));
            hydrated.add(metric);
        }
        return hydrated;
    }

    private static Map<Object, Map<String, Object>> overrideMap(List<Map<String, Object>> overrides) {
        Map<Object, Map<String, Object>> result = new LinkedHashMap<>();
        if (overrides == null) {
            return result;
        }
        for (Map<String, Object> item : overrides) {
            if (item == null) {
                continue;
            }
            Object definitionId = item.get(KEY_METRIC_DEFINITION_ID);
            if (definitionId != null) {
                result.put(toLong(definitionId), item);
            }
        }
        return result;
    }

    private static List<Map<String, Object>> loadScenarioMetrics(Map<String, Object> scenario, DatabaseService db) {
        Object rawMetrics = scenario.get(KEY_METRICS);
        if (rawMetrics instanceof List<?> metricList) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object rawItem : metricList) {
                if (rawItem instanceof Map<?, ?> item) {
                    result.add(stringKeyed(item));
                }
            }
            return result;
        }
        Object scenarioId = scenario.get(KEY_ID);
        if (scenarioId == null || db == null) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> rows = db.query(LOAD_METRICS_SQL, scenarioId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put(KEY_ID, row.get(KEY_ID));
            metric.put(KEY_METRIC_DEFINITION_ID, row.get(KEY_METRIC_DEFINITION_ID));
            metric.put(KEY_WEIGHT, row.get(KEY_WEIGHT));
            metric.put(KEY_PASS_THRESHOLD, row.get(KEY_PASS_THRESHOLD));
            metric.put(KEY_PROMPT_OVERRIDE, row.get(KEY_PROMPT_OVERRIDE));
            metric.put(KEY_METRIC_DEFINITION, metricDefinition(row));
            result.add(metric);
        }
        return result;
    }

    private static Map<String, Object> metricDefinition(Map<String, Object> row) {
        Map<String, Object> nested = asMap(row.get(KEY_METRIC_DEFINITION));
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put(KEY_ID, firstNonNull(row.get("md_id"), nested.get(KEY_ID)));
        definition.put(KEY_NAME, firstNonNull(row.get("md_name"), nested.get(KEY_NAME)));
        definition.put(KEY_DISPLAY_NAME, firstNonNull(row.get(KEY_DISPLAY_NAME), nested.get(KEY_DISPLAY_NAME)));
        definition.put(KEY_METRIC_TYPE, firstNonNull(row.get(KEY_METRIC_TYPE), nested.get(KEY_METRIC_TYPE)));
        definition.put(KEY_CONFIG, asMap(firstNonNull(row.get(KEY_CONFIG), nested.get(KEY_CONFIG))));
        definition.put(KEY_CATEGORY, firstNonNull(row.get(KEY_CATEGORY), nested.get(KEY_CATEGORY)));
        definition.put(KEY_IS_BUILTIN, firstNonNull(row.get(KEY_IS_BUILTIN), nested.get(KEY_IS_BUILTIN)));
        return definition;
    }

    private static Object snapshotValue(Map<String, Object> scenario, String key) {
        return scenario.get(key);
    }

    private static Object firstNonNull(Object first, Object second) {
        return first != null ? first : second;
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stringKeyed(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }
}
