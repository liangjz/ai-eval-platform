package com.aieval.platform.persistence;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aieval.platform.common.JsonSupport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DatabaseService {

    private static final Set<String> JSON_COLUMNS = Set.of(
            "field_schema", "data", "config", "response_mapping", "summary_scores",
            "scenario_snapshot", "target_config", "metric_scores", "endpoint_trace",
            "manual_tags", "target_a", "target_b", "summary", "display_order",
            "reference_context_ids", "source_chunk_ids");
    private static final DateTimeFormatter DATE_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbcTemplate;
    private final JsonSupport jsonSupport;

    public DatabaseService(JdbcTemplate jdbcTemplate, JsonSupport jsonSupport) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonSupport = jsonSupport;
    }

    public List<Map<String, Object>> query(String sql, Object... args) {
        return jdbcTemplate.query(sql, this::mapRow, args);
    }

    public Map<String, Object> queryOne(String sql, Object... args) {
        List<Map<String, Object>> rows = query(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long count(String sql, Object... args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    @Transactional
    public long insert(String table, Map<String, Object> values) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("No values for insert into " + table);
        }
        List<String> columns = new ArrayList<>(values.keySet());
        String placeholders = String.join(", ", columns.stream().map(column -> "?").toList());
        String sql = "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (" + placeholders + ")";
        jdbcTemplate.update(sql, bindValues(values, columns));
        Long id = jdbcTemplate.queryForObject("SELECT last_insert_rowid()", Long.class);
        return id == null ? 0L : id;
    }

    @Transactional
    public int update(String table, Map<String, Object> values, String whereClause, Object... args) {
        if (values.isEmpty()) {
            return 0;
        }
        List<String> columns = new ArrayList<>(values.keySet());
        List<Object> parameters = new ArrayList<>(Arrays.asList(bindValues(values, columns)));
        parameters.addAll(Arrays.asList(args));
        String assignments = String.join(", ", columns.stream().map(column -> column + " = ?").toList());
        String sql = "UPDATE " + table + " SET " + assignments + " WHERE " + whereClause;
        return jdbcTemplate.update(sql, parameters.toArray());
    }

    @Transactional
    public int execute(String sql, Object... args) {
        return jdbcTemplate.update(sql, args);
    }

    private Object[] bindValues(Map<String, Object> values, List<String> columns) {
        Object[] result = new Object[columns.size()];
        for (int index = 0; index < columns.size(); index++) {
            Object value = values.get(columns.get(index));
            if (value instanceof LocalDateTime dateTime) {
                result[index] = dateTime.format(DATE_TIME_FORMATTER);
            } else if (value instanceof Map || value instanceof List) {
                result[index] = jsonSupport.writeCompact(value);
            } else {
                result[index] = value;
            }
        }
        return result;
    }

    private Map<String, Object> mapRow(ResultSet resultSet, int rowNumber) throws SQLException {
        ResultSetMetaData metaData = resultSet.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int index = 1; index <= metaData.getColumnCount(); index++) {
            String column = metaData.getColumnLabel(index);
            Object value = column.endsWith("_at") ? resultSet.getString(index) : resultSet.getObject(index);
            if (value instanceof String text && column.endsWith("_at")) {
                value = parseDateTime(text);
            } else if (value instanceof String text && JSON_COLUMNS.contains(column)) {
                value = jsonSupport.read(text);
            }
            row.put(column, value);
        }
        return row;
    }

    private Object parseDateTime(String text) {
        String normalized = text.trim().replace(' ', 'T');
        try {
            return LocalDateTime.parse(normalized);
        } catch (DateTimeParseException exception) {
            return text;
        }
    }
}
