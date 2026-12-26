package com.aieval.platform.api;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.persistence.DatabaseService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/datasets")
public class DatasetController {

    private static final Logger LOGGER = LoggerFactory.getLogger(DatasetController.class);

    private static final String DATASET_TABLE = "datasets";
    private static final String ROW_TABLE = "dataset_rows";
    private static final String DATASET_NOT_FOUND = "Dataset not found";
    private static final String ROW_NOT_FOUND = "Dataset row not found";
    private static final String DEFAULT_SAMPLE_TYPE = "single_turn";
    private static final String DEFAULT_DESCRIPTION = "";
    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> NULL_TOKENS = Set.of(
            "", "na", "n/a", "#n/a", "#na", "nan", "null", "none", "<na>");
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private final DatabaseService databaseService;
    private final JsonSupport jsonSupport;
    private final ObjectMapper prettyMapper;
    private final ObjectMapper strictMapper = new ObjectMapper();

    public DatasetController(DatabaseService databaseService, JsonSupport jsonSupport) {
        this.databaseService = databaseService;
        this.jsonSupport = jsonSupport;
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter();
        printer.indentObjectsWith(new DefaultIndenter("  ", "\n"));
        printer.indentArraysWith(new DefaultIndenter("  ", "\n"));
        printer = printer.withSeparators(Separators.createDefaultInstance()
                .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        this.prettyMapper = new ObjectMapper().setDefaultPrettyPrinter(printer);
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> row : databaseService.query("SELECT * FROM " + DATASET_TABLE + " ORDER BY id")) {
            response.add(toDatasetResponse(row));
        }
        return response;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.optionalStr("description");
            check.str("sample_type");
            check.list("field_schema");
        });
        Object schema = payload.get("field_schema");
        List<Map<String, Object>> normalizedSchema = new ArrayList<>();
        if (schema instanceof List<?> schemaList) {
            for (Object item : schemaList) {
                if (!(item instanceof Map<?, ?> rawField)) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid field_schema entry");
                }
                Map<String, Object> field = ApiSupport.linkedMap();
                field.put("name", rawField.get("name"));
                field.put("type", rawField.get("type") == null ? "text" : String.valueOf(rawField.get("type")));
                field.put("required", ApiSupport.booleanValue(rawField.get("required")));
                field.put("description", ApiSupport.stringValue(rawField.get("description"), ""));
                normalizedSchema.add(field);
            }
        }

        LocalDateTime now = LocalDateTime.now();
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("description", ApiSupport.stringValue(payload.get("description"), DEFAULT_DESCRIPTION));
        values.put("sample_type", payload.get("sample_type"));
        values.put("field_schema", normalizedSchema);
        values.put("row_count", 0);
        values.put("created_at", now);
        values.put("updated_at", now);
        long id = databaseService.insert(DATASET_TABLE, values);
        return ResponseEntity.status(HttpStatus.CREATED).body(toDatasetResponse(findDatasetOrThrow(id)));
    }

    @GetMapping("/{datasetId}")
    public Map<String, Object> get(@PathVariable("datasetId") long datasetId) {
        return toDatasetResponse(findDatasetOrThrow(datasetId));
    }

    @PutMapping("/{datasetId}")
    public Map<String, Object> update(@PathVariable("datasetId") long datasetId,
                                      @RequestBody Map<String, Object> payload) {
        findDatasetOrThrow(datasetId);
        Map<String, Object> values = ApiSupport.linkedMap();
        if (payload.containsKey("name")) {
            values.put("name", payload.get("name"));
        }
        if (payload.containsKey("description")) {
            values.put("description", payload.get("description"));
        }
        values.put("updated_at", LocalDateTime.now());
        databaseService.update(DATASET_TABLE, values, "id = ?", datasetId);
        return toDatasetResponse(findDatasetOrThrow(datasetId));
    }

    @DeleteMapping("/{datasetId}")
    public ResponseEntity<Void> delete(@PathVariable("datasetId") long datasetId) {
        findDatasetOrThrow(datasetId);
        databaseService.execute("DELETE FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        databaseService.execute("DELETE FROM " + DATASET_TABLE + " WHERE id = ?", datasetId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{datasetId}/rows")
    public Map<String, Object> listRows(@PathVariable("datasetId") long datasetId,
                                        @RequestParam(value = "page", defaultValue = "1") int page,
                                        @RequestParam(value = "page_size", defaultValue = "20") int pageSize) {
        findDatasetOrThrow(datasetId);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid pagination parameters");
        }
        long total = databaseService.count("SELECT COUNT(*) FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : databaseService.query(
                "SELECT * FROM " + ROW_TABLE + " WHERE dataset_id = ? ORDER BY row_index LIMIT ? OFFSET ?",
                datasetId, pageSize, offset)) {
            items.add(toRowResponse(row));
        }
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("total", total);
        response.put("page", page);
        response.put("page_size", pageSize);
        response.put("items", items);
        return response;
    }

    @PostMapping("/{datasetId}/rows")
    public ResponseEntity<Map<String, Object>> addRow(@PathVariable("datasetId") long datasetId,
                                                      @RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> check.dict("data"));
        Map<String, Object> dataset = findDatasetOrThrow(datasetId);
        Map<String, Object> data = payload.get("data") instanceof Map<?, ?> rawData
                ? stringKeyedMap(rawData) : ApiSupport.linkedMap();
        List<Map<String, Object>> schema = fieldSchema(dataset);
        if (!schema.isEmpty()) {
            List<String> errors = validateRowData(data, schema);
            if (!errors.isEmpty()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, String.join("; ", errors));
            }
        }

        long countBefore = databaseService.count(
                "SELECT COUNT(*) FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        Map<String, Object> maxRow = databaseService.queryOne(
                "SELECT MAX(row_index) AS max_index FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        Object maxIndex = maxRow == null ? null : maxRow.get("max_index");
        int nextIndex = maxIndex == null ? 0 : ApiSupport.intValue(maxIndex, 0) + 1;

        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("dataset_id", datasetId);
        values.put("row_index", nextIndex);
        values.put("data", data);
        values.put("created_at", LocalDateTime.now());
        long rowId = databaseService.insert(ROW_TABLE, values);
        updateRowCount(datasetId, countBefore + 1);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(toRowResponse(databaseService.queryOne(
                        "SELECT * FROM " + ROW_TABLE + " WHERE id = ?", rowId)));
    }

    @DeleteMapping("/{datasetId}/rows/{rowId}")
    public ResponseEntity<Void> deleteRow(@PathVariable("datasetId") long datasetId,
                                          @PathVariable("rowId") long rowId) {
        Map<String, Object> row = databaseService.queryOne(
                "SELECT * FROM " + ROW_TABLE + " WHERE id = ? AND dataset_id = ?", rowId, datasetId);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, ROW_NOT_FOUND);
        }
        long countBefore = databaseService.count(
                "SELECT COUNT(*) FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        databaseService.execute("DELETE FROM " + ROW_TABLE + " WHERE id = ?", rowId);
        if (databaseService.queryOne("SELECT id FROM " + DATASET_TABLE + " WHERE id = ?", datasetId) != null) {
            updateRowCount(datasetId, countBefore - 1);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{datasetId}/import")
    public Map<String, Object> importRows(@PathVariable("datasetId") long datasetId,
                                          @RequestParam("file") MultipartFile file) {
        Map<String, Object> dataset = findDatasetOrThrow(datasetId);
        List<Map<String, Object>> records;
        try {
            records = loadImportRecords(file.getOriginalFilename() == null ? "" : file.getOriginalFilename(),
                    file.getBytes());
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to read uploaded file", exception);
        }

        Set<String> existingKeys = new HashSet<>();
        for (Map<String, Object> row : databaseService.query(
                "SELECT data FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId)) {
            Object data = row.get("data");
            existingKeys.add(ApiSupport.canonicalize(data instanceof Map ? data : ApiSupport.linkedMap()));
        }

        List<Map<String, Object>> schema = fieldSchema(dataset);
        Set<String> seenKeys = new HashSet<>();
        List<Map<String, Object>> normalizedRecords = new ArrayList<>();
        int skippedDuplicates = 0;
        for (Object record : records) {
            Map<String, Object> normalized = normalizeRecord(record, schema);
            String canonical = ApiSupport.canonicalize(normalized);
            if (existingKeys.contains(canonical) || seenKeys.contains(canonical)) {
                skippedDuplicates++;
                continue;
            }
            seenKeys.add(canonical);
            normalizedRecords.add(normalized);
        }

        long countBefore = databaseService.count(
                "SELECT COUNT(*) FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        Map<String, Object> maxRow = databaseService.queryOne(
                "SELECT MAX(row_index) AS max_index FROM " + ROW_TABLE + " WHERE dataset_id = ?", datasetId);
        Object maxIndex = maxRow == null ? null : maxRow.get("max_index");
        int startIndex = maxIndex == null ? 0 : ApiSupport.intValue(maxIndex, 0) + 1;
        for (int index = 0; index < normalizedRecords.size(); index++) {
            Map<String, Object> values = ApiSupport.linkedMap();
            values.put("dataset_id", datasetId);
            values.put("row_index", startIndex + index);
            values.put("data", normalizedRecords.get(index));
            values.put("created_at", LocalDateTime.now());
            databaseService.insert(ROW_TABLE, values);
        }
        updateRowCount(datasetId, countBefore + normalizedRecords.size());

        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("imported_count", normalizedRecords.size());
        response.put("skipped_duplicates", skippedDuplicates);
        return response;
    }

    @GetMapping("/{datasetId}/export")
    public ResponseEntity<byte[]> export(@PathVariable("datasetId") long datasetId,
                                         @RequestParam(value = "format", defaultValue = "csv") String format) {
        Map<String, Object> dataset = findDatasetOrThrow(datasetId);
        List<Map<String, Object>> rows = databaseService.query(
                "SELECT * FROM " + ROW_TABLE + " WHERE dataset_id = ? ORDER BY row_index", datasetId);
        List<Map<String, Object>> records = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object data = row.get("data");
            records.add(data instanceof Map ? stringKeyedMap((Map<?, ?>) data) : ApiSupport.linkedMap());
        }
        String exportFormat = ApiSupport.stringValue(format, "csv").trim().toLowerCase(Locale.ROOT);
        if (exportFormat.isEmpty()) {
            exportFormat = "csv";
        }
        String datasetName = ApiSupport.stringValue(dataset.get("name"), "").trim().replace("/", "-");
        if (datasetName.isEmpty()) {
            datasetName = "dataset-" + datasetId;
        }

        if ("json".equals(exportFormat)) {
            byte[] payload;
            try {
                payload = prettyMapper.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(records).getBytes(StandardCharsets.UTF_8);
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Failed to serialize export", exception);
            }
            return attachment(payload, "application/json; charset=utf-8", datasetName, "json");
        }
        if ("csv".equals(exportFormat)) {
            return attachment(buildCsv(dataset, records), "text/csv; charset=utf-8", datasetName, "csv");
        }
        throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Unsupported export format. Please choose csv or json.");
    }

    private byte[] buildCsv(Map<String, Object> dataset, List<Map<String, Object>> records) {
        List<String> columns = collectExportColumns(dataset, records);
        StringWriter buffer = new StringWriter();
        try (CSVPrinter printer = new CSVPrinter(buffer, CSVFormat.DEFAULT)) {
            printer.printRecord(columns);
            for (Map<String, Object> record : records) {
                List<Object> line = new ArrayList<>(columns.size());
                for (String column : columns) {
                    line.add(serializeCsvValue(record.get(column)));
                }
                printer.printRecord(line);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to build CSV export", exception);
        }
        String text = buffer.toString();
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte[] result = new byte[UTF8_BOM.length + body.length];
        System.arraycopy(UTF8_BOM, 0, result, 0, UTF8_BOM.length);
        System.arraycopy(body, 0, result, UTF8_BOM.length, body.length);
        return result;
    }

    private ResponseEntity<byte[]> attachment(byte[] body, String contentType,
                                              String datasetName, String suffix) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(datasetName, suffix));
        return new ResponseEntity<>(body, headers, HttpStatus.OK);
    }

    private String contentDisposition(String datasetName, String suffix) {
        String safeName = datasetName == null ? "dataset" : datasetName.trim();
        StringBuilder fallback = new StringBuilder();
        for (char ch : safeName.toCharArray()) {
            fallback.append(ch < 128 && ch != '"' && ch != '\\' ? ch : '_');
        }
        String asciiFallback = fallback.toString().replaceAll("^[ ._]+|[ ._]+$", "");
        if (asciiFallback.isEmpty()) {
            asciiFallback = "dataset";
        }
        String utf8Name = percentEncode(safeName + "." + suffix);
        return "attachment; filename=\"" + asciiFallback + "." + suffix
                + "\"; filename*=UTF-8''" + utf8Name;
    }

    private String percentEncode(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte raw : value.getBytes(StandardCharsets.UTF_8)) {
            int current = raw & 0xFF;
            if ((current >= 'a' && current <= 'z') || (current >= 'A' && current <= 'Z')
                    || (current >= '0' && current <= '9')
                    || current == '_' || current == '.' || current == '-' || current == '~') {
                encoded.append((char) current);
            } else {
                encoded.append('%');
                encoded.append(String.format(Locale.ROOT, "%02X", current));
            }
        }
        return encoded.toString();
    }

    private List<String> collectExportColumns(Map<String, Object> dataset, List<Map<String, Object>> records) {
        List<String> columns = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object field : fieldSchema(dataset)) {
            if (!(field instanceof Map<?, ?> fieldMap)) {
                continue;
            }
            Object name = fieldMap.get("name");
            if (name != null && !ApiSupport.stringValue(name, "").isEmpty() && seen.add(String.valueOf(name))) {
                columns.add(String.valueOf(name));
            }
        }
        for (Map<String, Object> record : records) {
            for (String key : record.keySet()) {
                if (seen.add(key)) {
                    columns.add(key);
                }
            }
        }
        return columns;
    }

    private Object serializeCsvValue(Object value) {
        if (value instanceof Map || value instanceof List) {
            return pythonJson(value);
        }
        if (value instanceof Boolean flag) {
            return flag ? "True" : "False";
        }
        return value == null ? "" : value;
    }

    /** Mirrors json.dumps(value, ensure_ascii=False) with its default ", " / ": " separators. */
    private String pythonJson(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String text) {
            return jsonSupport.writeCompact(text);
        }
        if (value instanceof Boolean flag) {
            return flag ? "true" : "false";
        }
        if (value instanceof Map<?, ?> map) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                parts.add(jsonSupport.writeCompact(String.valueOf(entry.getKey())) + ": "
                        + pythonJson(entry.getValue()));
            }
            return "{" + String.join(", ", parts) + "}";
        }
        if (value instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                parts.add(pythonJson(item));
            }
            return "[" + String.join(", ", parts) + "]";
        }
        return String.valueOf(value);
    }

    private List<Map<String, Object>> loadImportRecords(String filename, byte[] content) {
        String lowerName = filename.toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".csv")) {
            return parseCsv(content);
        }
        if (lowerName.endsWith(".json")) {
            Object parsed = jsonSupport.read(new String(content, StandardCharsets.UTF_8));
            if (!(parsed instanceof List<?> list)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "JSON file must contain a list of objects");
            }
            List<Map<String, Object>> records = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "JSON file must contain a list of objects");
                }
                records.add(stringKeyedMap(map));
            }
            return records;
        }
        throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Unsupported file format. Please upload a CSV or JSON file.");
    }

    private List<Map<String, Object>> parseCsv(byte[] content) {
        CSVFormat format = CSVFormat.DEFAULT.withFirstRecordAsHeader();
        List<List<String>> rawRows = new ArrayList<>();
        List<String> headers;
        try (CSVParser parser = format.parse(new StringReader(new String(content, StandardCharsets.UTF_8)))) {
            headers = new ArrayList<>(parser.getHeaderNames());
            for (CSVRecord record : parser) {
                List<String> cells = new ArrayList<>(headers.size());
                for (int index = 0; index < headers.size(); index++) {
                    cells.add(index < record.size() ? record.get(index) : "");
                }
                rawRows.add(cells);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to parse CSV file", exception);
        }

        List<Boolean> integerColumns = new ArrayList<>();
        List<Boolean> numericColumns = new ArrayList<>();
        for (int column = 0; column < headers.size(); column++) {
            boolean integers = true;
            boolean numbers = true;
            boolean hasNull = false;
            for (List<String> row : rawRows) {
                String cell = row.get(column);
                if (isNullToken(cell)) {
                    hasNull = true;
                    continue;
                }
                if (!isInteger(cell)) {
                    integers = false;
                }
                if (!isNumber(cell)) {
                    numbers = false;
                }
            }
            // pandas promotes an integer column containing NaN to float64.
            integerColumns.add(integers && !hasNull);
            numericColumns.add(numbers || (integers && hasNull));
        }

        List<Map<String, Object>> records = new ArrayList<>();
        for (List<String> row : rawRows) {
            Map<String, Object> record = ApiSupport.linkedMap();
            for (int column = 0; column < headers.size(); column++) {
                String cell = row.get(column);
                if (isNullToken(cell)) {
                    record.put(headers.get(column), null);
                } else if (integerColumns.get(column)) {
                    record.put(headers.get(column), Long.parseLong(cell.trim()));
                } else if (numericColumns.get(column)) {
                    record.put(headers.get(column), Double.parseDouble(cell.trim()));
                } else {
                    record.put(headers.get(column), cell);
                }
            }
            records.add(record);
        }
        return records;
    }

    private boolean isNullToken(String value) {
        return value == null || NULL_TOKENS.contains(value.trim().toLowerCase(Locale.ROOT));
    }

    private boolean isInteger(String value) {
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        int start = trimmed.startsWith("+") || trimmed.startsWith("-") ? 1 : 0;
        if (start == trimmed.length()) {
            return false;
        }
        for (int index = start; index < trimmed.length(); index++) {
            if (!Character.isDigit(trimmed.charAt(index))) {
                return false;
            }
        }
        try {
            Long.parseLong(trimmed);
            return true;
        } catch (NumberFormatException exception) {
            LOGGER.debug("CSV value is not a 64-bit integer: {}", trimmed);
            return false;
        }
    }

    private boolean isNumber(String value) {
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        try {
            Double.parseDouble(trimmed);
            return true;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private Map<String, Object> normalizeRecord(Object record, List<Map<String, Object>> schema) {
        if (!(record instanceof Map<?, ?> raw)) {
            return ApiSupport.linkedMap();
        }
        Map<String, Object> normalized = stringKeyedMap(raw);
        if (!schema.isEmpty()) {
            List<String> errors = validateRowData(normalized, schema);
            if (!errors.isEmpty()) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, String.join("; ", errors));
            }
        }
        return normalized;
    }

    /** Mirrors backend/app/api/dataset.py::_validate_row_data, including in-place coercion. */
    private List<String> validateRowData(Map<String, Object> data, List<Map<String, Object>> schema) {
        List<String> errors = new ArrayList<>();
        Map<String, Map<String, Object>> schemaFields = ApiSupport.linkedMap();
        for (Map<String, Object> field : schema) {
            Object name = field.get("name");
            if (name != null) {
                schemaFields.put(String.valueOf(name), field);
            }
            if (ApiSupport.booleanValue(field.get("required")) && name != null
                    && !data.containsKey(String.valueOf(name))) {
                errors.add("缺少必填字段: " + name);
            }
        }
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            Map<String, Object> field = schemaFields.get(entry.getKey());
            if (field == null) {
                continue;
            }
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            String fieldType = ApiSupport.stringValue(field.get("type"), "text");
            String key = entry.getKey();
            if ("number".equals(fieldType)) {
                if (!isNumericValue(value)) {
                    errors.add("字段 " + key + " 应为数值类型");
                }
            } else if ("text_list".equals(fieldType) || "tags".equals(fieldType)) {
                if (value instanceof String text) {
                    entry.setValue(parseTextList(text));
                }
            } else if ("conversation".equals(fieldType) || "tool_call_list".equals(fieldType)) {
                if (value instanceof String text) {
                    String message = "conversation".equals(fieldType)
                            ? "字段 " + key + " 应为 JSON 对话数组"
                            : "字段 " + key + " 应为 JSON 工具调用数组";
                    try {
                        Object parsed = strictMapper.readValue(text, Object.class);
                        if (parsed instanceof List<?> list) {
                            entry.setValue(new ArrayList<>(list));
                        } else {
                            errors.add(message);
                        }
                    } catch (JsonProcessingException exception) {
                        LOGGER.debug("Invalid JSON array for field {}: {}", key, exception.getMessage());
                        errors.add(message);
                    }
                }
            } else if ("json".equals(fieldType) && value instanceof String text) {
                try {
                    entry.setValue(strictMapper.readValue(text, Object.class));
                } catch (JsonProcessingException exception) {
                    LOGGER.debug("Invalid JSON value for field {}: {}", key, exception.getMessage());
                    errors.add("字段 " + key + " 应为 JSON 对象或数组");
                }
            }
        }
        return errors;
    }

    private List<Object> parseTextList(String text) {
        Object parsed = jsonSupport.read(text);
        if (parsed instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        List<Object> lines = new ArrayList<>();
        for (String line : text.split("\\R", -1)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        return lines.isEmpty() ? new ArrayList<>(List.of(text)) : lines;
    }

    private boolean isNumericValue(Object value) {
        if (value instanceof Number || value instanceof Boolean) {
            return true;
        }
        return isNumber(String.valueOf(value));
    }

    private Map<String, Object> findDatasetOrThrow(long datasetId) {
        Map<String, Object> dataset = databaseService.queryOne(
                "SELECT * FROM " + DATASET_TABLE + " WHERE id = ?", datasetId);
        if (dataset == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, DATASET_NOT_FOUND);
        }
        return dataset;
    }

    private void updateRowCount(long datasetId, long rowCount) {
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("row_count", rowCount);
        values.put("updated_at", LocalDateTime.now());
        databaseService.update(DATASET_TABLE, values, "id = ?", datasetId);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> stringKeyedMap(Map<?, ?> source) {
        Map<String, Object> result = ApiSupport.linkedMap();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private List<Map<String, Object>> fieldSchema(Map<String, Object> dataset) {
        Object schema = dataset.get("field_schema");
        if (!(schema instanceof List<?> list)) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                result.add(stringKeyedMap(map));
            }
        }
        return result;
    }

    private Map<String, Object> toDatasetResponse(Map<String, Object> row) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", row.get("id"));
        response.put("name", row.get("name"));
        response.put("description", row.get("description"));
        response.put("sample_type", row.get("sample_type"));
        response.put("field_schema", row.get("field_schema"));
        response.put("row_count", row.get("row_count"));
        response.put("created_at", row.get("created_at"));
        return response;
    }

    private Map<String, Object> toRowResponse(Map<String, Object> row) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", row.get("id"));
        response.put("dataset_id", row.get("dataset_id"));
        response.put("row_index", row.get("row_index"));
        response.put("data", row.get("data"));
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
