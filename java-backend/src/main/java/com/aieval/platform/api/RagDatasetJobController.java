package com.aieval.platform.api;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.RequestValidator;
import com.aieval.platform.common.TextCleaner;
import com.aieval.platform.engine.RagDatasetGenerator;
import com.aieval.platform.persistence.DatabaseService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * RAG dataset generation workflow endpoints ported from
 * {@code backend/app/api/rag_dataset_job.py}.
 */
@RestController
@RequestMapping("/api/rag-dataset-jobs")
public class RagDatasetJobController {

    private static final String JOB_TABLE = "rag_dataset_jobs";
    private static final String DOCUMENT_TABLE = "rag_dataset_documents";
    private static final String CHUNK_TABLE = "rag_dataset_chunks";
    private static final String SAMPLE_TABLE = "rag_dataset_samples";

    private static final String JOB_NOT_FOUND = "RAG dataset job not found";
    private static final String LLM_NOT_FOUND = "Question LLM config not found";
    private static final String RUNNING_CONFLICT = "任务运行中，请等待当前执行完成";
    private static final String RUNNING_UPLOAD_CONFLICT = "任务运行中，暂不能修改文档";
    private static final String NO_DOCUMENTS = "请先上传至少一份知识库文档";
    private static final String CUSTOM_COUNT_REQUIRED = "自定义总题数模式下必须提供 requested_question_count";

    private static final String STATUS_DRAFT = "draft";
    private static final String STATUS_RUNNING = "running";
    private static final String MODE_AUTO = "auto";
    private static final String MODE_CUSTOM = "custom";
    private static final String SCOPE_FULL = "full";
    private static final String SCOPE_RETRY_FAILED = "retry_failed";
    private static final String DEFAULT_TRANSPORT_MODE = "sse";
    private static final String DEFAULT_RESPONSE_MODE = "answer_with_contexts";

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private static final List<String> SUPPORTED_METRICS =
            Arrays.asList("factual_correctness", "answer_completeness");
    private static final List<String> UNSUPPORTED_METRICS = Arrays.asList(
            "answer_relevancy", "faithfulness", "context_recall", "context_precision",
            "contextual_relevancy", "retrieval_hit_rate", "retrieval_mrr");
    private static final List<String> GENERATION_NOTES = Arrays.asList(
            "文档生成数据源只产出 user_input、reference 和标准证据分片，不再调用被测接口生成 response。",
            "需要评测 response 或 retrieved_contexts 时，请在评测执行中选择被测接口，由执行链路实时写入相关字段。");

    private final DatabaseService db;
    private final RagDatasetGenerator generator;
    private final TaskExecutor taskExecutor;

    public RagDatasetJobController(DatabaseService db,
                                   RagDatasetGenerator generator,
                                   @Qualifier("taskExecutor") TaskExecutor taskExecutor) {
        this.db = db;
        this.generator = generator;
        this.taskExecutor = taskExecutor;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        generator.recoverStaleJobs();
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> job : loadJobs()) {
            response.add(serializeJob(job, false));
        }
        return response;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> payload) {
        RequestValidator.validate(payload, check -> {
            check.str("name");
            check.optionalStr("description");
            check.integer("question_llm_config_id");
            check.optionalLiteral("question_count_mode", "'auto' or 'custom'", "auto", "custom");
            check.optionalInteger("requested_question_count");
        });
        long llmConfigId = ApiSupport.longValue(payload.get("question_llm_config_id"), 0L);
        if (db.queryOne("SELECT id FROM llm_configs WHERE id = ?", llmConfigId) == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, LLM_NOT_FOUND);
        }
        String mode = ApiSupport.stringValue(payload.get("question_count_mode"), MODE_AUTO);
        if (!MODE_AUTO.equals(mode) && !MODE_CUSTOM.equals(mode)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "question_count_mode must be auto or custom");
        }
        if (MODE_CUSTOM.equals(mode) && ApiSupport.longValue(payload.get("requested_question_count"), 0L) == 0L) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, CUSTOM_COUNT_REQUIRED);
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Map<String, Object> values = ApiSupport.linkedMap();
        values.put("name", payload.get("name"));
        values.put("description", ApiSupport.stringValue(payload.get("description"), ""));
        values.put("status", STATUS_DRAFT);
        values.put("question_llm_config_id", llmConfigId);
        values.put("target_llm_config_id", llmConfigId);
        values.put("target_transport_mode", DEFAULT_TRANSPORT_MODE);
        values.put("target_response_mode", DEFAULT_RESPONSE_MODE);
        values.put("question_count_mode", mode);
        values.put("requested_question_count", payload.get("requested_question_count"));
        values.put("suggested_question_count", null);
        values.put("total_documents", 0);
        values.put("total_chunks", 0);
        values.put("total_samples", 0);
        values.put("completed_samples", 0);
        values.put("failed_samples", 0);
        values.put("dataset_id", null);
        values.put("error_message", null);
        values.put("logs", "");
        values.put("started_at", null);
        values.put("finished_at", null);
        values.put("created_at", now);
        values.put("updated_at", now);
        long jobId = db.insert(JOB_TABLE, values);
        return ResponseEntity.status(HttpStatus.CREATED).body(serializeJob(loadJob(jobId), false));
    }

    @GetMapping("/{jobId}")
    public Map<String, Object> get(@PathVariable("jobId") long jobId) {
        generator.recoverStaleJobs();
        Map<String, Object> job = findJob(jobId);
        return serializeJob(job, true);
    }

    @PostMapping("/{jobId}/documents")
    public List<Map<String, Object>> uploadDocuments(@PathVariable("jobId") long jobId,
                                                     @RequestParam("files") List<MultipartFile> files) {
        generator.recoverStaleJobs();
        Map<String, Object> job = findJob(jobId);
        if (STATUS_RUNNING.equals(str(job.get("status")))) {
            throw new ApiException(HttpStatus.CONFLICT, RUNNING_UPLOAD_CONFLICT);
        }
        List<Object> created = new ArrayList<>();
        for (MultipartFile upload : files == null ? List.<MultipartFile>of() : files) {
            byte[] content;
            try {
                content = upload.getBytes();
            } catch (IOException exception) {
                throw new IllegalStateException("读取上传文件失败: " + exception.getMessage(), exception);
            }
            if (content.length == 0) {
                continue;
            }
            String filename = upload.getOriginalFilename() == null ? "unknown.txt" : upload.getOriginalFilename();
            long documentId;
            try {
                documentId = generator.persistUploadedDocument(jobId, filename, content);
            } catch (ApiException exception) {
                if (exception.getStatus() == HttpStatus.BAD_REQUEST) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, exception.getMessage());
                }
                throw exception;
            }
            created.add(serializeDocument(db.queryOne(
                    "SELECT * FROM " + DOCUMENT_TABLE + " WHERE id = ?", documentId)));
        }
        Map<String, Object> counts = ApiSupport.linkedMap();
        counts.put("total_documents", db.count(
                "SELECT COUNT(*) FROM " + DOCUMENT_TABLE + " WHERE job_id = ?", jobId));
        counts.put("total_chunks", db.count(
                "SELECT COUNT(*) FROM " + CHUNK_TABLE + " c JOIN " + DOCUMENT_TABLE
                        + " d ON d.id = c.document_id WHERE d.job_id = ?", jobId));
        db.update(JOB_TABLE, counts, "id = ?", jobId);
        List<Map<String, Object>> response = new ArrayList<>();
        for (Object document : created) {
            response.add(asMap(document));
        }
        return response;
    }

    @GetMapping("/{jobId}/documents")
    public List<Map<String, Object>> documents(@PathVariable("jobId") long jobId) {
        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> document : db.query(
                "SELECT * FROM " + DOCUMENT_TABLE + " WHERE job_id = ? ORDER BY id DESC", jobId)) {
            response.add(serializeDocument(document));
        }
        return response;
    }

    @GetMapping("/{jobId}/chunks")
    public Map<String, Object> chunks(@PathVariable("jobId") long jobId,
                                     @RequestParam(value = "document_id", required = false) Long documentId) {
        StringBuilder sql = new StringBuilder("SELECT c.* FROM " + CHUNK_TABLE + " c JOIN " + DOCUMENT_TABLE
                + " d ON d.id = c.document_id WHERE d.job_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(jobId);
        if (documentId != null) {
            sql.append(" AND c.document_id = ?");
            args.add(documentId);
        }
        sql.append(" ORDER BY c.document_id, c.chunk_index");
        List<Object> items = new ArrayList<>();
        for (Map<String, Object> chunk : db.query(sql.toString(), args.toArray())) {
            Map<String, Object> quality = TextCleaner.evaluateChunkQuality(str(chunk.get("content")));
            Map<String, Object> item = ApiSupport.linkedMap();
            item.put("id", chunk.get("id"));
            item.put("document_id", chunk.get("document_id"));
            item.put("chunk_index", chunk.get("chunk_index"));
            item.put("chunk_key", chunk.get("chunk_key"));
            item.put("content", chunk.get("content"));
            item.put("char_count", chunk.get("char_count"));
            item.put("suggested_question_count", chunk.get("suggested_question_count"));
            item.put("allocated_question_count", chunk.get("allocated_question_count"));
            item.put("quality_label", quality.get("label"));
            item.put("quality_score", quality.get("score"));
            item.put("quality_reasons", quality.get("reasons"));
            item.put("generation_status", chunk.get("generation_status"));
            item.put("generation_error", chunk.get("generation_error"));
            item.put("created_at", chunk.get("created_at"));
            items.add(item);
        }
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("items", items);
        return response;
    }

    @GetMapping("/{jobId}/samples")
    public Map<String, Object> samples(@PathVariable("jobId") long jobId,
                                       @RequestParam(value = "page", defaultValue = "1") int page,
                                       @RequestParam(value = "page_size", defaultValue = "20") int pageSize,
                                       @RequestParam(value = "status", required = false) String status) {
        validatePagination(page, pageSize);
        StringBuilder filter = new StringBuilder("job_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(jobId);
        if (status != null && !status.strip().isEmpty()) {
            filter.append(" AND status = ?");
            args.add(status);
        }
        long total = db.count("SELECT COUNT(*) FROM " + SAMPLE_TABLE + " WHERE " + filter, args.toArray());
        List<Object> queryArgs = new ArrayList<>(args);
        queryArgs.add(pageSize);
        queryArgs.add((long) (page - 1) * pageSize);
        List<Object> items = new ArrayList<>();
        for (Map<String, Object> sample : db.query(
                "SELECT * FROM " + SAMPLE_TABLE + " WHERE " + filter + " ORDER BY id LIMIT ? OFFSET ?",
                queryArgs.toArray())) {
            items.add(serializeSample(sample));
        }
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("total", total);
        response.put("page", page);
        response.put("page_size", pageSize);
        response.put("items", items);
        return response;
    }

    @PostMapping("/{jobId}/start")
    public Map<String, Object> start(@PathVariable("jobId") long jobId) {
        generator.recoverStaleJobs();
        Map<String, Object> job = findJob(jobId);
        ensureNotRunning(job);
        long documents = db.count("SELECT COUNT(*) FROM " + DOCUMENT_TABLE + " WHERE job_id = ?", jobId);
        if (documents == 0L) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, NO_DOCUMENTS);
        }
        return launch(jobId, SCOPE_FULL, "已启动文档测试数据生成任务");
    }

    @PostMapping("/{jobId}/retry-failed")
    public Map<String, Object> retryFailed(@PathVariable("jobId") long jobId) {
        generator.recoverStaleJobs();
        ensureNotRunning(findJob(jobId));
        return launch(jobId, SCOPE_RETRY_FAILED, "已启动失败样本重试");
    }

    private Map<String, Object> launch(long jobId, String scope, String message) {
        String taskId = "rag-job-" + jobId + "-" + scope;
        taskExecutor.execute(() -> generator.runRagJob(jobId, scope));
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("task_id", taskId);
        response.put("job_id", jobId);
        response.put("status", STATUS_RUNNING);
        response.put("scope", scope);
        response.put("chunk_ids", new ArrayList<>());
        response.put("message", message);
        return response;
    }

    private List<Map<String, Object>> loadJobs() {
        return db.query("SELECT * FROM " + JOB_TABLE + " ORDER BY created_at DESC");
    }

    private Map<String, Object> loadJob(long jobId) {
        return db.queryOne("SELECT * FROM " + JOB_TABLE + " WHERE id = ?", jobId);
    }

    private Map<String, Object> findJob(long jobId) {
        Map<String, Object> job = loadJob(jobId);
        if (job == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, JOB_NOT_FOUND);
        }
        return job;
    }

    private void ensureNotRunning(Map<String, Object> job) {
        if (STATUS_RUNNING.equals(str(job.get("status")))) {
            throw new ApiException(HttpStatus.CONFLICT, RUNNING_CONFLICT);
        }
    }

    private Map<String, Object> serializeJob(Map<String, Object> job, boolean detail) {
        Map<String, Object> payload = ApiSupport.linkedMap();
        payload.put("id", job.get("id"));
        payload.put("name", job.get("name"));
        payload.put("description", job.get("description"));
        payload.put("status", job.get("status"));
        payload.put("question_count_mode", job.get("question_count_mode"));
        payload.put("requested_question_count", job.get("requested_question_count"));
        payload.put("suggested_question_count", job.get("suggested_question_count"));
        payload.put("total_documents", job.get("total_documents"));
        payload.put("total_chunks", job.get("total_chunks"));
        payload.put("total_samples", job.get("total_samples"));
        payload.put("completed_samples", job.get("completed_samples"));
        payload.put("failed_samples", job.get("failed_samples"));
        payload.put("error_message", job.get("error_message"));
        payload.put("logs", job.get("logs") == null ? "" : job.get("logs"));
        payload.put("started_at", job.get("started_at"));
        payload.put("finished_at", job.get("finished_at"));
        payload.put("created_at", job.get("created_at"));
        payload.put("updated_at", job.get("updated_at"));
        payload.put("dataset_id", job.get("dataset_id"));
        Map<String, Object> dataset = db.queryOne(
                "SELECT * FROM datasets WHERE id = ?", job.get("dataset_id"));
        payload.put("dataset", dataset == null ? null : serializeDataset(dataset));
        List<Object> documents = new ArrayList<>();
        for (Map<String, Object> document : db.query(
                "SELECT * FROM " + DOCUMENT_TABLE + " WHERE job_id = ? ORDER BY id", job.get("id"))) {
            documents.add(serializeDocument(document));
        }
        payload.put("documents", documents);
        Map<String, Object> llmConfig = db.queryOne(
                "SELECT * FROM llm_configs WHERE id = ?", job.get("question_llm_config_id"));
        payload.put("question_llm_config", llmConfig == null ? null : serializeLlmConfig(llmConfig));
        if (detail) {
            Map<String, Object> summary = ApiSupport.linkedMap();
            summary.put("supported_metrics", SUPPORTED_METRICS);
            summary.put("unsupported_metrics", UNSUPPORTED_METRICS);
            summary.put("notes", GENERATION_NOTES);
            payload.put("generation_summary", summary);
        }
        return payload;
    }

    private Map<String, Object> serializeDataset(Map<String, Object> dataset) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", dataset.get("id"));
        response.put("name", dataset.get("name"));
        response.put("description", dataset.get("description"));
        response.put("sample_type", dataset.get("sample_type"));
        response.put("field_schema", dataset.get("field_schema"));
        response.put("row_count", dataset.get("row_count"));
        response.put("created_at", dataset.get("created_at"));
        return response;
    }

    private Map<String, Object> serializeLlmConfig(Map<String, Object> config) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", config.get("id"));
        response.put("name", config.get("name"));
        response.put("provider", config.get("provider"));
        response.put("api_base_url", config.get("api_base_url"));
        response.put("api_key_masked", ApiSupport.maskApiKey(str(config.get("api_key"))));
        response.put("model_name", config.get("model_name"));
        response.put("temperature", config.get("temperature"));
        response.put("max_tokens", config.get("max_tokens"));
        response.put("is_default", ApiSupport.booleanValue(config.get("is_default")));
        response.put("created_at", config.get("created_at"));
        response.put("updated_at", config.get("updated_at"));
        return response;
    }

    private Map<String, Object> serializeDocument(Map<String, Object> document) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", document.get("id"));
        response.put("job_id", document.get("job_id"));
        response.put("filename", document.get("filename"));
        response.put("file_path", document.get("file_path"));
        response.put("char_count", document.get("char_count"));
        response.put("chunk_count", document.get("chunk_count"));
        response.put("created_at", document.get("created_at"));
        return response;
    }

    private Map<String, Object> serializeSample(Map<String, Object> sample) {
        Map<String, Object> response = ApiSupport.linkedMap();
        response.put("id", sample.get("id"));
        response.put("job_id", sample.get("job_id"));
        response.put("document_id", sample.get("document_id"));
        response.put("chunk_id", sample.get("chunk_id"));
        response.put("dataset_row_id", sample.get("dataset_row_id"));
        response.put("question", sample.get("question"));
        response.put("reference", sample.get("reference"));
        response.put("reference_context_ids", sample.get("reference_context_ids"));
        response.put("source_chunk_ids", sample.get("source_chunk_ids"));
        response.put("status", sample.get("status"));
        response.put("error_message", sample.get("error_message"));
        response.put("retry_count", sample.get("retry_count"));
        response.put("selected", ApiSupport.booleanValue(sample.get("selected")));
        response.put("created_at", sample.get("created_at"));
        response.put("updated_at", sample.get("updated_at"));
        return response;
    }

    private static void validatePagination(int page, int pageSize) {
        if (page < DEFAULT_PAGE || pageSize < DEFAULT_PAGE || pageSize > MAX_PAGE_SIZE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid pagination parameters");
        }
    }

    private static void requireFields(Map<String, Object> payload, String... fields) {
        for (String field : fields) {
            Object value = payload.get(field);
            if (value == null || (value instanceof String text && text.strip().isEmpty())) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "field required: " + field);
            }
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return ApiSupport.linkedMap();
    }
}
