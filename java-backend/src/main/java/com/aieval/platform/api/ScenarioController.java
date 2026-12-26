package com.aieval.platform.api;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.persistence.DatabaseService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/scenarios")
public class ScenarioController {

    private static final String SCENARIO_TABLE = "eval_scenarios";
    private static final String METRIC_TABLE = "scenario_metrics";
    private static final String DEFINITION_TABLE = "metric_definitions";
    private static final String NOT_FOUND = "Scenario not found";
    private static final String DEFAULT_DESCRIPTION = "";
    private static final double DEFAULT_WEIGHT = 1.0;

    private final DatabaseService databaseService;

    public ScenarioController(DatabaseService databaseService) {
        this.databaseService = databaseService;
    }

    @GetMapping("/presets")
    public List<Map<String, Object>> listPresets() {
        return buildScenarios("SELECT * FROM " + SCENARIO_TABLE + " WHERE is_preset = 1 ORDER BY id");
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return buildScenarios("SELECT * FROM " + SCENARIO_TABLE + " ORDER BY id");
    }

    @PostMapping
    @Transactional
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.optionalStr("description");
            check.str("scene_type");
            check.str("sample_type");
            check.optionalList("metrics");
        });
        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("description", ApiSupport.stringValue(payload.get("description"), DEFAULT_DESCRIPTION));
        values.put("scene_type", payload.get("scene_type"));
        values.put("sample_type", payload.get("sample_type"));
        values.put("is_preset", false);
        values.put("created_at", now);
        values.put("updated_at", now);
        long id = databaseService.insert(SCENARIO_TABLE, values);
        replaceMetrics(id, payload.get("metrics"));
        return ResponseEntity.status(HttpStatus.CREATED).body(toScenarioResponse(findOrThrow(id)));
    }

    @PutMapping("/{scenarioId}")
    @Transactional
    public Map<String, Object> update(@PathVariable("scenarioId") long scenarioId,
                                      @RequestBody Map<String, Object> payload) {
        Map<String, Object> scenario = findOrThrow(scenarioId);
        if (ApiSupport.booleanValue(scenario.get("is_preset"))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cannot edit a preset scenario");
        }
        requireFields(payload, "name", "scene_type", "sample_type");
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.optionalStr("description");
            check.str("scene_type");
            check.str("sample_type");
            check.optionalList("metrics");
        });
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("description", ApiSupport.stringValue(payload.get("description"), DEFAULT_DESCRIPTION));
        values.put("scene_type", payload.get("scene_type"));
        values.put("sample_type", payload.get("sample_type"));
        values.put("updated_at", LocalDateTime.now());
        databaseService.update(SCENARIO_TABLE, values, "id = ?", scenarioId);
        replaceMetrics(scenarioId, payload.get("metrics"));
        return toScenarioResponse(findOrThrow(scenarioId));
    }

    @GetMapping("/{scenarioId}")
    public Map<String, Object> get(@PathVariable("scenarioId") long scenarioId) {
        return toScenarioResponse(findOrThrow(scenarioId));
    }

    @DeleteMapping("/{scenarioId}")
    public ResponseEntity<Void> delete(@PathVariable("scenarioId") long scenarioId) {
        Map<String, Object> scenario = findOrThrow(scenarioId);
        if (ApiSupport.booleanValue(scenario.get("is_preset"))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cannot delete a preset scenario");
        }
        databaseService.execute("DELETE FROM " + METRIC_TABLE + " WHERE scenario_id = ?", scenarioId);
        databaseService.execute("DELETE FROM " + SCENARIO_TABLE + " WHERE id = ?", scenarioId);
        return ResponseEntity.noContent().build();
    }

    private List<Map<String, Object>> buildScenarios(String sql) {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> scenario : databaseService.query(sql)) {
            response.add(toScenarioResponse(scenario));
        }
        return response;
    }

    private void replaceMetrics(long scenarioId, Object rawMetrics) {
        List<Map<String, Object>> metrics = new ArrayList<>();
        if (rawMetrics instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    metrics.add(stringKeyedMap(map));
                } else {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid metrics entry");
                }
            }
        } else if (rawMetrics != null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "metrics must be a list");
        }

        for (Map<String, Object> metric : metrics) {
            validateMetricDefinition(ApiSupport.longValue(metric.get("metric_definition_id"), 0L));
        }
        databaseService.execute("DELETE FROM " + METRIC_TABLE + " WHERE scenario_id = ?", scenarioId);
        for (Map<String, Object> metric : metrics) {
            Map<String, Object> values = ApiSupport.linkedMap();
            values.put("scenario_id", scenarioId);
            values.put("metric_definition_id", ApiSupport.longValue(metric.get("metric_definition_id"), 0L));
            values.put("weight", ApiSupport.doubleValue(metric.get("weight"), DEFAULT_WEIGHT));
            values.put("pass_threshold", metric.get("pass_threshold"));
            String promptOverride = ApiSupport.stringValue(metric.get("prompt_override"), "").trim();
            values.put("prompt_override", promptOverride.isEmpty() ? null : promptOverride);
            databaseService.insert(METRIC_TABLE, values);
        }
    }

    private void validateMetricDefinition(long metricDefinitionId) {
        Map<String, Object> definition = databaseService.queryOne(
                "SELECT id FROM " + DEFINITION_TABLE + " WHERE id = ?", metricDefinitionId);
        if (definition == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "MetricDefinition with id " + metricDefinitionId + " not found");
        }
    }

    private Map<String, Object> findOrThrow(long scenarioId) {
        Map<String, Object> row = databaseService.queryOne(
                "SELECT * FROM " + SCENARIO_TABLE + " WHERE id = ?", scenarioId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return row;
    }

    private Map<String, Object> toScenarioResponse(Map<String, Object> scenario) {
        List<Map<String, Object>> metrics = new ArrayList<>();
        for (Map<String, Object> row : databaseService.query(
                "SELECT * FROM " + METRIC_TABLE + " WHERE scenario_id = ? ORDER BY id", scenario.get("id"))) {
            metrics.add(toScenarioMetricResponse(row));
        }
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", scenario.get("id"));
        response.put("name", scenario.get("name"));
        response.put("description", scenario.get("description"));
        response.put("scene_type", scenario.get("scene_type"));
        response.put("sample_type", scenario.get("sample_type"));
        response.put("is_preset", ApiSupport.booleanValue(scenario.get("is_preset")));
        response.put("metrics", metrics);
        response.put("created_at", scenario.get("created_at"));
        return response;
    }

    private Map<String, Object> toScenarioMetricResponse(Map<String, Object> row) {
        Map<String, Object> definition = databaseService.queryOne(
                "SELECT * FROM " + DEFINITION_TABLE + " WHERE id = ?", row.get("metric_definition_id"));
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", row.get("id"));
        response.put("metric_definition_id", row.get("metric_definition_id"));
        response.put("weight", row.get("weight"));
        response.put("pass_threshold", row.get("pass_threshold"));
        response.put("prompt_override", row.get("prompt_override"));
        response.put("metric_definition", definition == null ? null : toMetricResponse(definition));
        return response;
    }

    private Map<String, Object> toMetricResponse(Map<String, Object> row) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", row.get("id"));
        response.put("name", row.get("name"));
        response.put("display_name", row.get("display_name"));
        response.put("metric_type", row.get("metric_type"));
        response.put("config", row.get("config"));
        response.put("category", row.get("category"));
        response.put("is_builtin", ApiSupport.booleanValue(row.get("is_builtin")));
        response.put("created_at", row.get("created_at"));
        return response;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> stringKeyedMap(Map<?, ?> source) {
        Map<String, Object> result = ApiSupport.linkedMap();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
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
