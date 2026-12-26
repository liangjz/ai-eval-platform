package com.aieval.platform.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.common.JsonSupport;
import com.aieval.platform.common.TextCleaner;
import com.aieval.platform.config.AppProperties;
import com.aieval.platform.integration.DocumentParser;
import com.aieval.platform.integration.OpenAiCompatibleClient;
import com.aieval.platform.persistence.DatabaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * RAG dataset generation engine ported from the Python implementation.
 */
@Service
public class RagDatasetGenerator {

    private static final Logger LOGGER = LoggerFactory.getLogger(RagDatasetGenerator.class);

    private static final long RAG_JOB_TIMEOUT_SECONDS = 15L * 60L;
    private static final long QUESTION_GENERATION_TIMEOUT_SECONDS = 120L;
    private static final int MAX_CONTENT_CHARS = 12000;
    private static final int MAX_ERROR_CHARS = 1000;
    private static final int MAX_JOB_ERROR_CHARS = 2000;
    private static final int MIN_TIMEOUT_MILLIS = 1;
    private static final String UTC_LOG_TIME_PATTERN = "HH:mm:ss";

    private static final String SCOPE_FULL = "full";
    private static final String SCOPE_RETRY_FAILED = "retry_failed";
    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_COMPLETED = "completed";
    private static final String STATUS_PARTIAL = "partial";
    private static final String STATUS_FAILED = "failed";
    private static final String STATUS_PENDING = "pending";
    private static final String MODE_AUTO = "auto";

    private static final Pattern FENCED_JSON_PATTERN =
            Pattern.compile("```json\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);
    private static final Pattern TEMPLATE_VARIABLE_PATTERN =
            Pattern.compile("\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}");

    private static final String QUESTION_GENERATION_PROMPT = """
            你是一个严谨的 RAG 测试集构建助手。请只基于给定文档分片内容，生成 {n} 个高质量问题及标准答案。

            ## 文档
            - 文件名: {filename}
            - 分片ID: {chunk_key}

            ## 分片内容
            {content}

            ## 要求
            1. 问题必须能直接依据分片内容回答，不能依赖外部知识。
            2. 问题要覆盖事实、规则、步骤、例外等不同角度，避免重复。
            3. 标准答案必须简洁准确，严格以分片内容为依据。
            4. 生成数量严格为 {n} 个。
            5. 不要生成“文档里提到了什么”这类元问题。
            6. 优先生成真实业务会问的问题，而不是照抄标题。
            7. 每道题尽量只考查一个明确知识点，避免含糊表述。

            ## 输出格式
            只输出 JSON：
            {
              "items": [
                {
                  "question": "问题文本",
                  "reference": "标准答案"
                }
              ]
            }
            """;

    private static final String QUESTION_VALIDATION_PROMPT = """
            你是一个严格的数据集质检助手。请检查下面每个候选问题是否真的适合作为 RAG 评测样本。

            ## 分片内容
            {content}

            ## 候选问题
            {items_json}

            ## 评估标准
            1. 问题必须能仅凭分片内容回答。
            2. 标准答案必须被分片直接支持，不能有外推。
            3. 问题不能是“文档提到了什么”“这一节讲了什么”之类元问题。
            4. 问题应具体、清晰、像真实用户会问的问题。
            5. 重复或高度近似的问题只保留质量更高的那个。

            ## 输出格式
            只输出 JSON：
            {
              "items": [
                {
                  "question": "原问题",
                  "keep": true,
                  "score": 0.0,
                  "reason": "一句中文理由"
                }
              ]
            }
            """;

    private final DatabaseService databaseService;
    private final JsonSupport jsonSupport;
    private final AppProperties appProperties;

    public RagDatasetGenerator(DatabaseService databaseService, JsonSupport jsonSupport, AppProperties appProperties) {
        this.databaseService = databaseService;
        this.jsonSupport = jsonSupport;
        this.appProperties = appProperties;
    }

    public void runRagJob(long jobId) {
        runRagJob(jobId, SCOPE_FULL);
    }

    public void runRagJob(long jobId, String scope) {
        Map<String, Object> job = loadJob(jobId);
        if (job == null) {
            LOGGER.error("RAG dataset job {} not found", jobId);
            return;
        }

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            if (STATUS_RUNNING.equals(str(job.get("status")))) {
                appendLog(jobId, job, "已有相同任务在运行，忽略本次触发。");
                return;
            }
            int claimed = databaseService.update("rag_dataset_jobs",
                    Map.of("status", STATUS_RUNNING), "id = ? AND status != ?", jobId, STATUS_RUNNING);
            if (claimed == 0) {
                appendLog(jobId, job, "已有相同任务在运行，忽略本次触发。");
                return;
            }
            job.put("status", STATUS_RUNNING);

            List<DocumentRow> documents = loadDocuments(jobId);
            if (documents.isEmpty()) {
                job.put("status", STATUS_FAILED);
                job.put("error_message", "请先上传知识库文档");
                job.put("finished_at", nowUtc());
                updateJob(jobId, job);
                appendLog(jobId, job, "✗ 没有可用文档");
                return;
            }

            Map<String, Object> llmConfig = loadLlmConfig(longValue(job.get("question_llm_config_id")));
            if (llmConfig == null) {
                throw new IllegalStateException("问题生成 LLM 配置不存在");
            }
            OpenAiCompatibleClient questionClient = new OpenAiCompatibleClient(jsonSupport, llmConfig);
            Instant deadline = Instant.now().plusSeconds(RAG_JOB_TIMEOUT_SECONDS);

            job.put("status", STATUS_RUNNING);
            job.put("error_message", null);
            job.put("started_at", nowUtc());
            job.put("finished_at", null);
            updateJob(jobId, job);
            appendLog(jobId, job, "========== 开始 RAG 数据集生成（scope=" + scope + "） ==========");

            List<ChunkRow> chunks = loadChunks(documents);
            AllocationPlan allocationPlan = allocateQuestionCounts(
                    chunks, str(job.get("question_count_mode")), job.get("requested_question_count"));
            job.put("suggested_question_count", allocationPlan.suggestedTotal());
            Map<String, Object> jobCounts = new LinkedHashMap<>();
            jobCounts.put("suggested_question_count", allocationPlan.suggestedTotal());
            updateJob(jobId, jobCounts);

            for (ChunkRow chunk : chunks) {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("suggested_question_count", TextCleaner.suggestQuestionCountForChunk(chunk.content()));
                values.put("allocated_question_count", allocationPlan.allocations().getOrDefault(chunk.id(), 0));
                databaseService.update("rag_dataset_chunks", values, "id = ?", chunk.id());
            }

            List<SampleRow> existingSamples = loadSamples(jobId);
            for (DocumentRow document : documents) {
                for (ChunkRow chunk : chunks) {
                    if (chunk.documentId() != document.id()) {
                        continue;
                    }
                    int allocatedCount = allocationPlan.allocations().getOrDefault(chunk.id(), 0);
                    boolean hasSelectedSamples = existingSamples.stream()
                            .anyMatch(sample -> sample.selected()
                                    && sample.chunkId() != null
                                    && sample.chunkId() == chunk.id());
                    boolean shouldGenerate;
                    if (SCOPE_RETRY_FAILED.equals(scope)) {
                        shouldGenerate = allocatedCount > 0
                                && (STATUS_FAILED.equals(chunk.generationStatus()) || !hasSelectedSamples);
                    } else {
                        shouldGenerate = allocatedCount > 0 && !hasSelectedSamples;
                    }
                    if (!shouldGenerate) {
                        continue;
                    }

                    Map<String, Object> runningValues = new LinkedHashMap<>();
                    runningValues.put("generation_status", STATUS_RUNNING);
                    runningValues.put("generation_error", null);
                    databaseService.update("rag_dataset_chunks", runningValues, "id = ?", chunk.id());
                    appendLog(jobId, job, "生成问题：" + document.filename() + " / " + chunk.chunkKey()
                            + "（" + allocatedCount + " 题）");

                    try {
                        List<QuestionItem> generated = generateWithTimeout(
                                executor, questionClient, chunk, document.filename(), allocatedCount, deadline);
                        if (generated.isEmpty()) {
                            throw new IllegalArgumentException("未生成任何问题");
                        }
                        for (QuestionItem item : generated) {
                            Map<String, Object> values = new LinkedHashMap<>();
                            values.put("job_id", jobId);
                            values.put("document_id", document.id());
                            values.put("chunk_id", chunk.id());
                            values.put("question", item.question());
                            values.put("reference", item.reference());
                            values.put("reference_context_ids", List.of(chunk.chunkKey()));
                            values.put("source_chunk_ids", List.of(chunk.chunkKey()));
                            values.put("status", STATUS_COMPLETED);
                            values.put("error_message", null);
                            values.put("retry_count", 0);
                            values.put("selected", 1);
                            values.put("created_at", nowUtc());
                            values.put("updated_at", nowUtc());
                            databaseService.insert("rag_dataset_samples", values);
                        }
                        Map<String, Object> completedValues = new LinkedHashMap<>();
                        completedValues.put("generation_status", STATUS_COMPLETED);
                        databaseService.update("rag_dataset_chunks", completedValues, "id = ?", chunk.id());
                        appendLog(jobId, job, "✓ 已生成 " + generated.size() + " 条候选问题");
                    } catch (TimeoutException exception) {
                        markChunkFailed(chunk.id(), exception);
                        appendLog(jobId, job, "✗ 问题生成超时：" + exception.getMessage());
                        throw exception;
                    } catch (Exception exception) {
                        markChunkFailed(chunk.id(), exception);
                        appendLog(jobId, job, "✗ 问题生成失败：" + exception.getMessage());
                    }
                }
            }

            syncGeneratedDataset(jobId, job, documents);
            recountJob(jobId, job, documents.size());

            long totalSamples = longValue(job.get("total_samples"));
            long completedSamples = longValue(job.get("completed_samples"));
            long failedSamples = longValue(job.get("failed_samples"));
            if (totalSamples == 0) {
                job.put("status", STATUS_FAILED);
                job.put("error_message", "没有成功生成任何样本");
                appendLog(jobId, job, "✗ 未生成可用样本");
            } else if (completedSamples > 0 && failedSamples == 0) {
                job.put("status", STATUS_COMPLETED);
                appendLog(jobId, job, "✓ 全部完成，共 " + completedSamples + " 条样本");
            } else if (completedSamples > 0) {
                job.put("status", STATUS_PARTIAL);
                appendLog(jobId, job, "⚠ 部分完成：成功 " + completedSamples + "，失败 " + failedSamples);
            } else {
                job.put("status", STATUS_FAILED);
                job.put("error_message", "所有样本都生成失败");
                appendLog(jobId, job, "✗ 所有样本均失败");
            }
            job.put("finished_at", nowUtc());
            updateJob(jobId, job);
            appendLog(jobId, job, "========== RAG 数据集生成结束 ==========");
        } catch (Exception exception) {
            LOGGER.error("RAG dataset job {} failed", jobId, exception);
            Map<String, Object> failedJob = loadJob(jobId);
            if (failedJob != null) {
                String errorMessage = str(exception.getMessage()).strip();
                if (errorMessage.isEmpty() && exception instanceof TimeoutException) {
                    errorMessage = "任务执行超时（超过 " + (RAG_JOB_TIMEOUT_SECONDS / 60L) + " 分钟）";
                }
                failedJob.put("status", STATUS_FAILED);
                failedJob.put("error_message", truncate(errorMessage, MAX_JOB_ERROR_CHARS));
                failedJob.put("finished_at", nowUtc());
                updateJob(jobId, failedJob);
                appendLog(jobId, failedJob, "✗✗✗ 任务异常终止：" + errorMessage);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    public void recoverStaleJobs() {
        List<Map<String, Object>> runningJobs = databaseService.query(
                "SELECT id FROM rag_dataset_jobs WHERE status = ?", STATUS_RUNNING);
        for (Map<String, Object> row : runningJobs) {
            recoverStaleJob(longValue(row.get("id")));
        }
    }

    public long persistUploadedDocument(long jobId, String filename, byte[] content) {
        String rawText = DocumentParser.parseUploadedFile(filename, content);
        String safeFilename = safeFilename(filename);
        Path storedPath;
        try {
            Path uploadRoot = Path.of(appProperties.getUploadDir() == null ? "" : appProperties.getUploadDir())
                    .toAbsolutePath()
                    .normalize()
                    .resolve("rag_jobs")
                    .resolve(String.valueOf(jobId));
            Files.createDirectories(uploadRoot);
            String storedName = UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "_" + safeFilename;
            storedPath = uploadRoot.resolve(storedName);
            Files.write(storedPath, content);
        } catch (IOException exception) {
            LOGGER.error("保存 RAG 上传文档失败，jobId={}, filename={}", jobId, safeFilename, exception);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "保存上传文档失败: " + exception.getMessage());
        }

        String contentHash = sha256Hex(content);
        Map<String, Object> documentValues = new LinkedHashMap<>();
        documentValues.put("job_id", jobId);
        documentValues.put("filename", safeFilename);
        documentValues.put("file_path", storedPath.toString());
        documentValues.put("content_hash", contentHash);
        documentValues.put("raw_content", rawText);
        documentValues.put("char_count", rawText.length());
        documentValues.put("chunk_count", 0);
        documentValues.put("created_at", nowUtc());
        long documentId = databaseService.insert("rag_dataset_documents", documentValues);

        List<String> chunks = TextCleaner.splitIntoChunks(rawText);
        for (int index = 0; index < chunks.size(); index++) {
            String chunkContent = chunks.get(index);
            Map<String, Object> chunkValues = new LinkedHashMap<>();
            chunkValues.put("document_id", documentId);
            chunkValues.put("chunk_index", index);
            chunkValues.put("chunk_key", "doc-" + documentId + "-chunk-" + index);
            chunkValues.put("content", chunkContent);
            chunkValues.put("char_count", chunkContent.length());
            chunkValues.put("suggested_question_count", TextCleaner.suggestQuestionCountForChunk(chunkContent));
            chunkValues.put("allocated_question_count", 0);
            chunkValues.put("generation_status", STATUS_PENDING);
            chunkValues.put("created_at", nowUtc());
            databaseService.insert("rag_dataset_chunks", chunkValues);
        }
        Map<String, Object> documentUpdate = new LinkedHashMap<>();
        documentUpdate.put("chunk_count", chunks.size());
        databaseService.update("rag_dataset_documents", documentUpdate, "id = ?", documentId);
        return documentId;
    }

    private void recoverStaleJob(long jobId) {
        Map<String, Object> job = loadJob(jobId);
        if (job == null || !STATUS_RUNNING.equals(str(job.get("status")))) {
            return;
        }
        LocalDateTime referenceTime = firstNonNull(
                toLocalDateTime(job.get("started_at")),
                toLocalDateTime(job.get("updated_at")),
                toLocalDateTime(job.get("created_at")));
        if (referenceTime == null) {
            return;
        }
        long ageSeconds = Duration.between(referenceTime, nowUtc()).getSeconds();
        if (ageSeconds < RAG_JOB_TIMEOUT_SECONDS) {
            return;
        }

        String timeoutMessage = "任务执行超时（超过 "
                + Math.max(1L, RAG_JOB_TIMEOUT_SECONDS / 60L) + " 分钟），已自动标记为失败";
        databaseService.execute(
                "UPDATE rag_dataset_chunks SET generation_status = ?, generation_error = ? "
                        + "WHERE generation_status = ? AND document_id IN "
                        + "(SELECT id FROM rag_dataset_documents WHERE job_id = ?)",
                STATUS_FAILED, timeoutMessage, STATUS_RUNNING, jobId);
        databaseService.execute(
                "UPDATE rag_dataset_samples SET status = ?, error_message = ?, "
                        + "retry_count = COALESCE(retry_count, 0) + 1 WHERE job_id = ? AND status = ?",
                STATUS_FAILED, timeoutMessage, jobId, STATUS_RUNNING);

        List<DocumentRow> documents = loadDocuments(jobId);
        List<SampleRow> samples = loadSamples(jobId);
        boolean hasCompletedSelectedSample = samples.stream().anyMatch(sample -> sample.selected()
                && STATUS_COMPLETED.equals(sample.status()));
        if (hasCompletedSelectedSample || job.get("dataset_id") != null) {
            syncGeneratedDataset(jobId, job, documents);
        }
        recountJob(jobId, job, documents.size());
        job.put("status", longValue(job.get("completed_samples")) == 0 ? STATUS_FAILED : STATUS_PARTIAL);
        job.put("error_message", timeoutMessage);
        job.put("finished_at", nowUtc());
        updateJob(jobId, job);
        appendLog(jobId, job, "✗ 自动回收陈旧运行任务：" + timeoutMessage);
    }

    private List<QuestionItem> generateWithTimeout(
            ExecutorService executor,
            OpenAiCompatibleClient client,
            ChunkRow chunk,
            String filename,
            int questionCount,
            Instant deadline) throws Exception {
        Future<List<QuestionItem>> future = executor.submit(
                () -> generateChunkSamples(client, chunk, filename, questionCount));
        try {
            long timeoutMillis = Math.max(
                    MIN_TIMEOUT_MILLIS,
                    (long) (remainingTimeout(deadline, QUESTION_GENERATION_TIMEOUT_SECONDS) * 1000L));
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            future.cancel(true);
            throw new TimeoutException("任务执行超时（超过 " + (RAG_JOB_TIMEOUT_SECONDS / 60L) + " 分钟）");
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof Exception checkedException) {
                throw checkedException;
            }
            throw new IllegalStateException("问题生成线程异常终止", cause);
        }
    }

    private double remainingTimeout(Instant deadline, double capSeconds) throws TimeoutException {
        double remaining = Duration.between(Instant.now(), deadline).toMillis() / 1000.0;
        if (remaining <= 0) {
            throw new TimeoutException("任务执行超时（超过 " + (RAG_JOB_TIMEOUT_SECONDS / 60L) + " 分钟）");
        }
        return Math.max(0.001, Math.min(capSeconds, remaining));
    }

    private List<QuestionItem> generateChunkSamples(
            OpenAiCompatibleClient client,
            ChunkRow chunk,
            String filename,
            int questionCount) {
        int requestCount = questionCount + Math.min(3, Math.max(1, questionCount));
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("filename", filename);
        variables.put("chunk_key", chunk.chunkKey());
        variables.put("content", truncate(chunk.content(), MAX_CONTENT_CHARS));
        variables.put("n", requestCount);
        String prompt = renderTemplate(QUESTION_GENERATION_PROMPT, variables);

        String content = client.chat(List.of(userMessage(prompt)), true);
        Map<String, Object> payload = extractJsonObject(content);
        List<Object> items = payload == null ? null : OpenAiCompatibleClient.asList(payload.get("items"));
        if (items == null) {
            throw new IllegalArgumentException("问题生成模型未返回 items 数组");
        }

        List<QuestionItem> samples = new ArrayList<>();
        for (Object itemValue : items) {
            if (!(itemValue instanceof Map<?, ?> itemMap)) {
                continue;
            }
            String question = str(itemMap.get("question")).strip();
            String reference = str(itemMap.get("reference")).strip();
            if (!question.isEmpty() && !reference.isEmpty()) {
                samples.add(new QuestionItem(question, reference));
            }
        }
        if (samples.isEmpty()) {
            throw new IllegalArgumentException("问题生成结果为空");
        }
        List<QuestionItem> validated = validateGeneratedSamples(client, chunk.content(), samples);
        if (validated.isEmpty()) {
            throw new IllegalArgumentException("候选问题经校验后全部无效");
        }
        return new ArrayList<>(validated.subList(0, Math.min(questionCount, validated.size())));
    }

    private List<QuestionItem> validateGeneratedSamples(
            OpenAiCompatibleClient client,
            String chunkContent,
            List<QuestionItem> samples) {
        List<QuestionItem> deduped = new ArrayList<>();
        List<String> seenQuestions = new ArrayList<>();
        for (QuestionItem item : samples) {
            String normalizedQuestion = item.question().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (normalizedQuestion.isEmpty() || seenQuestions.contains(normalizedQuestion)) {
                continue;
            }
            if (normalizedQuestion.contains("文档")
                    && (normalizedQuestion.contains("提到了什么") || normalizedQuestion.contains("说了什么"))) {
                continue;
            }
            seenQuestions.add(normalizedQuestion);
            deduped.add(item);
        }
        if (deduped.isEmpty()) {
            return List.of();
        }

        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("content", truncate(chunkContent, MAX_CONTENT_CHARS));
        variables.put("items_json", jsonSupport.writeCompact(deduped));
        String prompt = renderTemplate(QUESTION_VALIDATION_PROMPT, variables);
        String content = client.chat(List.of(userMessage(prompt)), true);
        Map<String, Object> payload = extractJsonObject(content);
        List<Object> verdictItems = payload == null ? null : OpenAiCompatibleClient.asList(payload.get("items"));
        if (verdictItems == null) {
            return deduped;
        }

        Map<String, Verdict> verdictByQuestion = new LinkedHashMap<>();
        for (Object itemValue : verdictItems) {
            if (!(itemValue instanceof Map<?, ?> itemMap)) {
                continue;
            }
            String question = str(itemMap.get("question")).strip();
            if (question.isEmpty()) {
                continue;
            }
            boolean keep = Boolean.TRUE.equals(itemMap.get("keep"));
            double score = coerceDouble(itemMap.get("score"));
            verdictByQuestion.put(question, new Verdict(keep, score));
        }

        List<Map.Entry<QuestionItem, Double>> kept = new ArrayList<>();
        for (QuestionItem item : deduped) {
            Verdict verdict = verdictByQuestion.get(item.question());
            if (verdict == null || verdict.keep()) {
                kept.add(Map.entry(item, verdict == null ? 0.5 : verdict.score()));
            }
        }
        kept.sort((left, right) -> Double.compare(right.getValue(), left.getValue()));
        return kept.stream().map(Map.Entry::getKey).toList();
    }

    private AllocationPlan allocateQuestionCounts(
            List<ChunkRow> chunks,
            String mode,
            Object requestedQuestionCount) {
        List<ChunkRow> chunkList = chunks.stream()
                .filter(chunk -> chunk.content() != null && !chunk.content().strip().isEmpty())
                .toList();
        if (chunkList.isEmpty()) {
            return new AllocationPlan(new LinkedHashMap<>(), 0);
        }

        Map<Long, Double> weights = new LinkedHashMap<>();
        for (ChunkRow chunk : chunkList) {
            weights.put(chunk.id(), (double) TextCleaner.suggestQuestionCountForChunk(chunk.content()));
        }
        Map<Long, Integer> allocations = new LinkedHashMap<>();
        for (ChunkRow chunk : chunkList) {
            allocations.put(chunk.id(), 0);
        }
        List<ChunkRow> eligible = chunkList.stream()
                .filter(chunk -> weights.get(chunk.id()) > 0)
                .toList();
        if (eligible.isEmpty()) {
            return new AllocationPlan(allocations, 0);
        }

        double suggestedWeight = eligible.stream()
                .mapToDouble(chunk -> weights.get(chunk.id()))
                .sum();
        int suggestedTotal = Math.max(1, (int) Math.round(suggestedWeight));
        Integer requested = requestedQuestionCount == null ? null : (int) longValue(requestedQuestionCount);
        int targetTotal = MODE_AUTO.equals(mode) || requested == null
                ? suggestedTotal
                : Math.max(1, requested);
        int remaining = targetTotal;

        List<ChunkRow> ordered = new ArrayList<>(eligible);
        ordered.sort(Comparator.comparingDouble((ChunkRow chunk) -> weights.get(chunk.id()))
                .thenComparingInt(ChunkRow::charCount)
                .reversed());
        for (ChunkRow chunk : ordered) {
            if (remaining <= 0) {
                break;
            }
            allocations.merge(chunk.id(), 1, Integer::sum);
            remaining--;
        }

        if (remaining > 0) {
            double totalWeight = weights.values().stream().mapToDouble(Double::doubleValue).sum();
            if (totalWeight <= 0) {
                totalWeight = 1.0;
            }
            List<Map.Entry<Long, Double>> fractional = new ArrayList<>();
            for (ChunkRow chunk : ordered) {
                double share = targetTotal * weights.get(chunk.id()) / totalWeight;
                double extra = Math.max(0.0, share - allocations.get(chunk.id()));
                fractional.add(Map.entry(chunk.id(), extra));
            }
            fractional.sort((left, right) -> {
                int comparison = Double.compare(right.getValue(), left.getValue());
                return comparison != 0 ? comparison : Long.compare(right.getKey(), left.getKey());
            });
            int index = 0;
            while (remaining > 0 && !fractional.isEmpty()) {
                long chunkId = fractional.get(index % fractional.size()).getKey();
                allocations.merge(chunkId, 1, Integer::sum);
                remaining--;
                index++;
            }
        }
        return new AllocationPlan(allocations, suggestedTotal);
    }

    private void syncGeneratedDataset(long jobId, Map<String, Object> job, List<DocumentRow> documents) {
        List<String> supportedMetrics = List.of("factual_correctness", "answer_completeness");
        List<String> unsupportedMetrics = List.of(
                "answer_relevancy", "faithfulness", "context_recall", "context_precision",
                "contextual_relevancy", "retrieval_hit_rate", "retrieval_mrr");
        List<String> notes = List.of(
                "文档生成数据源只产出 user_input、reference 和标准证据分片，不再调用被测接口生成 response。",
                "需要评测 response 或 retrieved_contexts 时，请在评测执行中选择被测接口，由执行链路实时写入相关字段。");

        List<SampleRow> completedSamples = loadSamples(jobId).stream()
                .filter(sample -> sample.selected() && STATUS_COMPLETED.equals(sample.status()))
                .sorted(Comparator.comparingLong(SampleRow::id))
                .toList();

        String datasetName = str(job.get("name")).strip();
        if (datasetName.isEmpty()) {
            datasetName = "RAG 自动数据集 #" + jobId;
        }
        List<String> descriptionLines = new ArrayList<>();
        descriptionLines.add("自动生成的 RAG 评测数据集。");
        descriptionLines.add("支持指标: " + (supportedMetrics.isEmpty() ? "无" : String.join(", ", supportedMetrics)));
        if (!unsupportedMetrics.isEmpty()) {
            descriptionLines.add("当前不支持的指标: " + String.join(", ", unsupportedMetrics));
        }
        descriptionLines.addAll(notes);

        Map<String, Object> datasetValues = new LinkedHashMap<>();
        datasetValues.put("name", datasetName);
        datasetValues.put("description", String.join("\n", descriptionLines));
        datasetValues.put("sample_type", "single_turn");
        datasetValues.put("field_schema", buildRagDatasetFieldSchema());
        datasetValues.put("updated_at", nowUtc());

        long datasetId = longValue(job.get("dataset_id"));
        if (datasetId <= 0) {
            Map<String, Object> insertValues = new LinkedHashMap<>(datasetValues);
            insertValues.put("row_count", 0);
            insertValues.put("created_at", nowUtc());
            datasetId = databaseService.insert("datasets", insertValues);
            job.put("dataset_id", datasetId);
            Map<String, Object> jobUpdate = new LinkedHashMap<>();
            jobUpdate.put("dataset_id", datasetId);
            updateJob(jobId, jobUpdate);
        } else {
            databaseService.update("datasets", datasetValues, "id = ?", datasetId);
        }

        Map<String, Object> maxRow = databaseService.queryOne(
                "SELECT MAX(row_index) AS max_index FROM dataset_rows WHERE dataset_id = ?", datasetId);
        long nextRowIndex = maxRow == null || maxRow.get("max_index") == null
                ? 0L
                : longValue(maxRow.get("max_index")) + 1L;

        Map<Long, String> documentNames = new LinkedHashMap<>();
        for (DocumentRow document : documents) {
            documentNames.put(document.id(), document.filename());
        }
        for (SampleRow sample : completedSamples) {
            Map<String, Object> payload = buildDatasetRowPayload(jobId, sample, documentNames.get(sample.documentId()));
            if (sample.datasetRowId() != null && sample.datasetRowId() > 0) {
                Map<String, Object> rowUpdate = new LinkedHashMap<>();
                rowUpdate.put("data", payload);
                int updated = databaseService.update("dataset_rows", rowUpdate, "id = ?", sample.datasetRowId());
                if (updated > 0) {
                    continue;
                }
            }
            Map<String, Object> rowValues = new LinkedHashMap<>();
            rowValues.put("dataset_id", datasetId);
            rowValues.put("row_index", nextRowIndex);
            rowValues.put("data", payload);
            rowValues.put("created_at", nowUtc());
            long rowId = databaseService.insert("dataset_rows", rowValues);
            Map<String, Object> sampleUpdate = new LinkedHashMap<>();
            sampleUpdate.put("dataset_row_id", rowId);
            databaseService.update("rag_dataset_samples", sampleUpdate, "id = ?", sample.id());
            nextRowIndex++;
        }

        Map<String, Object> rowCountUpdate = new LinkedHashMap<>();
        rowCountUpdate.put("row_count", databaseService.count(
                "SELECT COUNT(*) FROM dataset_rows WHERE dataset_id = ?", datasetId));
        databaseService.update("datasets", rowCountUpdate, "id = ?", datasetId);
    }

    private List<Map<String, Object>> buildRagDatasetFieldSchema() {
        List<Map<String, Object>> schema = new ArrayList<>();
        schema.add(fieldSchema("user_input", "text", true, "自动生成的问题"));
        schema.add(fieldSchema("reference", "text", true, "基于知识库分片生成的标准答案"));
        schema.add(fieldSchema("reference_context_ids", "text_list", true, "标准证据分片 ID，用于 HitRate@K / MRR 等检索指标"));
        schema.add(fieldSchema("source_chunk_ids", "text_list", true, "该题来源的知识库分片 ID，便于回溯和 chunk 预览"));
        schema.add(fieldSchema("source_document_names", "text_list", false, "该题对应的源文档名称"));
        schema.add(fieldSchema("generation_meta", "json", false, "生成任务、文档、分片等元信息"));
        return schema;
    }

    private Map<String, Object> fieldSchema(String name, String type, boolean required, String description) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("type", type);
        field.put("required", required);
        field.put("description", description);
        return field;
    }

    private Map<String, Object> buildDatasetRowPayload(
            long jobId,
            SampleRow sample,
            String documentName) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user_input", sample.question());
        payload.put("reference", sample.reference());
        payload.put("reference_context_ids", OpenAiCompatibleClient.asList(sample.referenceContextIds()) == null
                ? List.of()
                : OpenAiCompatibleClient.asList(sample.referenceContextIds()));
        payload.put("source_chunk_ids", OpenAiCompatibleClient.asList(sample.sourceChunkIds()) == null
                ? List.of()
                : OpenAiCompatibleClient.asList(sample.sourceChunkIds()));
        payload.put("source_document_names", documentName == null ? List.of() : List.of(documentName));
        Map<String, Object> generationMeta = new LinkedHashMap<>();
        generationMeta.put("sample_id", sample.id());
        generationMeta.put("job_id", jobId);
        generationMeta.put("chunk_id", sample.chunkId());
        payload.put("generation_meta", generationMeta);
        return payload;
    }

    private void recountJob(long jobId, Map<String, Object> job, int documentCount) {
        long totalChunks = databaseService.count(
                "SELECT COUNT(*) FROM rag_dataset_chunks c JOIN rag_dataset_documents d ON d.id = c.document_id "
                        + "WHERE d.job_id = ?", jobId);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("total_documents", documentCount);
        values.put("total_chunks", totalChunks);
        values.put("total_samples", databaseService.count(
                "SELECT COUNT(*) FROM rag_dataset_samples WHERE job_id = ? AND selected = 1", jobId));
        values.put("completed_samples", databaseService.count(
                "SELECT COUNT(*) FROM rag_dataset_samples WHERE job_id = ? AND selected = 1 AND status = ?",
                jobId, STATUS_COMPLETED));
        values.put("failed_samples", databaseService.count(
                "SELECT COUNT(*) FROM rag_dataset_samples WHERE job_id = ? AND selected = 1 AND status = ?",
                jobId, STATUS_FAILED));
        databaseService.update("rag_dataset_jobs", values, "id = ?", jobId);
        job.putAll(values);
    }

    private void markChunkFailed(long chunkId, Exception exception) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("generation_status", STATUS_FAILED);
        values.put("generation_error", truncate(exception.getMessage(), MAX_ERROR_CHARS));
        databaseService.update("rag_dataset_chunks", values, "id = ?", chunkId);
    }

    private Map<String, Object> loadJob(long jobId) {
        return databaseService.queryOne("SELECT * FROM rag_dataset_jobs WHERE id = ?", jobId);
    }

    private Map<String, Object> loadLlmConfig(long configId) {
        return databaseService.queryOne("SELECT * FROM llm_configs WHERE id = ?", configId);
    }

    private List<DocumentRow> loadDocuments(long jobId) {
        return databaseService.query(
                "SELECT id, filename FROM rag_dataset_documents WHERE job_id = ? ORDER BY id", jobId).stream()
                .map(row -> new DocumentRow(longValue(row.get("id")), str(row.get("filename"))))
                .toList();
    }

    private List<ChunkRow> loadChunks(List<DocumentRow> documents) {
        List<ChunkRow> chunks = new ArrayList<>();
        for (DocumentRow document : documents) {
            List<Map<String, Object>> rows = databaseService.query(
                    "SELECT id, document_id, chunk_key, content, char_count, generation_status "
                            + "FROM rag_dataset_chunks WHERE document_id = ? ORDER BY chunk_index",
                    document.id());
            for (Map<String, Object> row : rows) {
                chunks.add(new ChunkRow(
                        longValue(row.get("id")),
                        longValue(row.get("document_id")),
                        str(row.get("chunk_key")),
                        str(row.get("content")),
                        (int) longValue(row.get("char_count")),
                        str(row.get("generation_status"))));
            }
        }
        return chunks;
    }

    private List<SampleRow> loadSamples(long jobId) {
        List<Map<String, Object>> rows = databaseService.query(
                "SELECT id, job_id, document_id, chunk_id, dataset_row_id, question, reference, "
                        + "reference_context_ids, source_chunk_ids, status, selected "
                        + "FROM rag_dataset_samples WHERE job_id = ? ORDER BY id", jobId);
        List<SampleRow> samples = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            samples.add(new SampleRow(
                    longValue(row.get("id")),
                    longValue(row.get("job_id")),
                    longValue(row.get("document_id")),
                    nullableLong(row.get("chunk_id")),
                    nullableLong(row.get("dataset_row_id")),
                    str(row.get("question")),
                    str(row.get("reference")),
                    row.get("reference_context_ids"),
                    row.get("source_chunk_ids"),
                    str(row.get("status")),
                    isSelected(row.get("selected"))));
        }
        return samples;
    }

    private void updateJob(long jobId, Map<String, Object> values) {
        databaseService.update("rag_dataset_jobs", values, "id = ?", jobId);
    }

    private void appendLog(long jobId, Map<String, Object> job, String message) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern(UTC_LOG_TIME_PATTERN));
        String updatedLog = str(job.get("logs")) + "[" + timestamp + "] " + message + "\n";
        job.put("logs", updatedLog);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("logs", updatedLog);
        updateJob(jobId, values);
        LOGGER.info("[RAG Builder {}] {}", jobId, message);
    }

    private Map<String, Object> userMessage(String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", content);
        return message;
    }

    private Map<String, Object> extractJsonObject(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher fenced = FENCED_JSON_PATTERN.matcher(text);
        if (fenced.find()) {
            Map<String, Object> parsed = jsonSupport.readMap(fenced.group(1).strip());
            if (parsed != null) {
                return parsed;
            }
        }
        Map<String, Object> parsedWhole = jsonSupport.readMap(text.strip());
        if (parsedWhole != null) {
            return parsedWhole;
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return jsonSupport.readMap(text.substring(start, end + 1));
        }
        return null;
    }

    private String renderTemplate(String template, Map<String, Object> variables) {
        Matcher matcher = TEMPLATE_VARIABLE_PATTERN.matcher(template);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            Object value = variables.get(matcher.group(1));
            matcher.appendReplacement(result, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private double coerceDouble(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return 0.0;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0.0;
        }
    }

    private static String safeFilename(String filename) {
        String name = filename == null || filename.isBlank() ? "upload" : filename.strip();
        return Path.of(name).getFileName().toString().replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private static String sha256Hex(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            StringBuilder builder = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                builder.append(String.format("%02x", value & 0xFF));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 算法不可用", exception);
        }
    }

    private static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static LocalDateTime toLocalDateTime(Object value) {
        if (value instanceof LocalDateTime dateTime) {
            return dateTime;
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        return null;
    }

    private static LocalDateTime firstNonNull(LocalDateTime... values) {
        for (LocalDateTime value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static boolean isSelected(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static Long nullableLong(Object value) {
        if (value == null) {
            return null;
        }
        return longValue(value);
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    private record DocumentRow(long id, String filename) {
    }

    private record ChunkRow(
            long id,
            long documentId,
            String chunkKey,
            String content,
            int charCount,
            String generationStatus) {
    }

    private record SampleRow(
            long id,
            long jobId,
            long documentId,
            Long chunkId,
            Long datasetRowId,
            String question,
            String reference,
            Object referenceContextIds,
            Object sourceChunkIds,
            String status,
            boolean selected) {
    }

    private record QuestionItem(String question, String reference) {
    }

    private record AllocationPlan(Map<Long, Integer> allocations, int suggestedTotal) {
    }

    private record Verdict(boolean keep, double score) {
    }
}
