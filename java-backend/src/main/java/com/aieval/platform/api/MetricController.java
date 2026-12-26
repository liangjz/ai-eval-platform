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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/metrics")
public class MetricController {

    private static final String TABLE = "metric_definitions";
    private static final String NOT_FOUND = "Metric not found";
    private static final String DUPLICATE_NAME = "Metric name already exists";
    private static final String DEFAULT_CATEGORY = "custom";

    private final DatabaseService databaseService;

    public MetricController(DatabaseService databaseService) {
        this.databaseService = databaseService;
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
            check.str("display_name");
            check.str("metric_type");
            check.optionalDict("config");
            check.optionalStr("category");
        });
        ensureNameAvailable(ApiSupport.stringValue(payload.get("name"), ""), null);

        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("display_name", payload.get("display_name"));
        values.put("metric_type", payload.get("metric_type"));
        values.put("config", payload.getOrDefault("config", ApiSupport.linkedMap()));
        values.put("category", payload.getOrDefault("category", DEFAULT_CATEGORY));
        values.put("is_builtin", false);
        values.put("created_at", LocalDateTime.now());
        long id = databaseService.insert(TABLE, values);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(findOrThrow(id)));
    }

    @PutMapping("/{metricId}")
    public Map<String, Object> update(@PathVariable("metricId") long metricId,
                                      @RequestBody Map<String, Object> payload) {
        Map<String, Object> metric = findOrThrow(metricId);
        if (ApiSupport.booleanValue(metric.get("is_builtin"))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cannot update a built-in metric");
        }
        requireFields(payload, "name", "display_name", "metric_type");
        ensureNameAvailable(ApiSupport.stringValue(payload.get("name"), ""), metricId);

        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.str("display_name");
            check.str("metric_type");
            check.optionalDict("config");
            check.optionalStr("category");
        });
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("display_name", payload.get("display_name"));
        values.put("metric_type", payload.get("metric_type"));
        values.put("config", payload.getOrDefault("config", ApiSupport.linkedMap()));
        values.put("category", payload.getOrDefault("category", DEFAULT_CATEGORY));
        databaseService.update(TABLE, values, "id = ?", metricId);
        return toResponse(findOrThrow(metricId));
    }

    @DeleteMapping("/{metricId}")
    public ResponseEntity<Void> delete(@PathVariable("metricId") long metricId) {
        Map<String, Object> metric = findOrThrow(metricId);
        if (ApiSupport.booleanValue(metric.get("is_builtin"))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cannot delete a built-in metric");
        }
        databaseService.execute("DELETE FROM " + TABLE + " WHERE id = ?", metricId);
        return ResponseEntity.noContent().build();
    }

    private Map<String, Object> findOrThrow(long metricId) {
        Map<String, Object> row = databaseService.queryOne("SELECT * FROM " + TABLE + " WHERE id = ?", metricId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return row;
    }

    private void ensureNameAvailable(String name, Long excludedId) {
        Map<String, Object> existing;
        if (excludedId == null) {
            existing = databaseService.queryOne("SELECT id FROM " + TABLE + " WHERE name = ?", name);
        } else {
            existing = databaseService.queryOne(
                    "SELECT id FROM " + TABLE + " WHERE name = ? AND id != ?", name, excludedId);
        }
        if (existing != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, DUPLICATE_NAME);
        }
    }

    private Map<String, Object> toResponse(Map<String, Object> row) {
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

    private void requireFields(Map<String, Object> payload, String... fields) {
        for (String field : fields) {
            Object value = payload.get(field);
            if (value == null || (value instanceof String text && text.trim().isEmpty())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "field required: " + field);
            }
        }
    }
}
