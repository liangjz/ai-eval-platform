package com.aieval.platform.api;

import java.util.Map;

import com.aieval.platform.common.ApiException;
import com.aieval.platform.service.ReportService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Report endpoints ported from {@code backend/app/api/report.py}.
 *
 * <p>Response shaping lives in {@link ReportService}; this controller only
 * handles request validation and routing.</p>
 */
@RestController
@RequestMapping("/api/reports")
public class ReportController {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final ReportService reportService;

    public ReportController(ReportService reportService) {
        this.reportService = reportService;
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "20") int pageSize,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "evaluation_mode", required = false) String evaluationMode,
            @RequestParam(value = "keyword", required = false) String keyword) {
        validatePagination(page, pageSize);
        return reportService.listReports(page, pageSize, status, evaluationMode, keyword);
    }

    @GetMapping("/{evalId}/summary")
    public Map<String, Object> summary(@PathVariable("evalId") long evalId) {
        return reportService.getSummary(evalId);
    }

    @GetMapping("/{evalId}/rows")
    public Map<String, Object> rows(
            @PathVariable("evalId") long evalId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "20") int pageSize,
            @RequestParam(value = "status", required = false) String status) {
        validatePagination(page, pageSize);
        return reportService.getRows(evalId, page, pageSize, status);
    }

    @GetMapping("/{evalId}/rows/{rowId}")
    public Map<String, Object> rowDetail(@PathVariable("evalId") long evalId,
                                         @PathVariable("rowId") long rowId) {
        return reportService.getRowDetail(evalId, rowId);
    }

    @PatchMapping("/{evalId}/rows/{rowId}/review")
    public Map<String, Object> review(@PathVariable("evalId") long evalId,
                                      @PathVariable("rowId") long rowId,
                                      @RequestBody(required = false) Map<String, Object> payload) {
        return reportService.reviewRow(evalId, rowId, payload);
    }

    @GetMapping("/{evalId}/compare")
    public Map<String, Object> compare(
            @PathVariable("evalId") long evalId,
            @RequestParam(value = "baseline_eval_id", required = false) Long baselineEvalId) {
        if (baselineEvalId == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "field required: baseline_eval_id");
        }
        return reportService.compareReport(evalId, baselineEvalId);
    }

    private static void validatePagination(int page, int pageSize) {
        if (page < DEFAULT_PAGE || pageSize < DEFAULT_PAGE || pageSize > MAX_PAGE_SIZE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Invalid pagination parameters");
        }
    }
}
