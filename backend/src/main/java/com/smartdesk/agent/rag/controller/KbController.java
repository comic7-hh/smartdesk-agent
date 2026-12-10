package com.smartdesk.agent.rag.controller;

import com.smartdesk.agent.common.ApiResponse;
import com.smartdesk.agent.rag.eval.RagEvalService;
import com.smartdesk.agent.rag.model.KbDtos.CreateDocumentRequest;
import com.smartdesk.agent.rag.model.KbDtos.DocumentSummary;
import com.smartdesk.agent.rag.model.KbDtos.EvalReport;
import com.smartdesk.agent.rag.model.KbDtos.SearchRequest;
import com.smartdesk.agent.rag.model.KbDtos.SearchResponse;
import com.smartdesk.agent.rag.pipeline.DocumentIngestService;
import com.smartdesk.agent.rag.retrieval.HybridRagService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 阶段 2 知识库异步入库、ACL 混合检索与自动化评测控制器
 */
@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
public class KbController {

    private final DocumentIngestService ingestService;
    private final HybridRagService hybridRagService;
    private final RagEvalService ragEvalService;

    /**
     * 上传文档并异步投递 RabbitMQ 切片入库
     * 可选 forceFail=true 用于演示/测试重试 3 次后自动路由死信队列 (DLQ)
     */
    @PostMapping("/documents")
    public ApiResponse<DocumentSummary> uploadDocument(
            @Valid @RequestBody CreateDocumentRequest request,
            @RequestParam(name = "forceFail", defaultValue = "false") boolean forceFail
    ) {
        return ApiResponse.ok(ingestService.submitAsync(request, forceFail));
    }

    @GetMapping("/documents")
    public ApiResponse<List<DocumentSummary>> listDocuments(
            @RequestParam(name = "tenantId", defaultValue = "demo_tenant") String tenantId
    ) {
        return ApiResponse.ok(ingestService.listDocuments(tenantId));
    }

    @GetMapping("/documents/{docId}")
    public ApiResponse<DocumentSummary> getDocument(@PathVariable long docId) {
        DocumentSummary doc = ingestService.getDocument(docId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + docId));
        return ApiResponse.ok(doc);
    }

    /**
     * ACL 权限隔离 + 混合检索 (支持 VECTOR_ONLY / KEYWORD_ONLY / HYBRID_RRF)
     */
    @PostMapping("/search")
    public ApiResponse<SearchResponse> search(@Valid @RequestBody SearchRequest request) {
        return ApiResponse.ok(hybridRagService.search(request));
    }

    /**
     * 一键灌入多权限测试知识库并运行 RAG 检索准确率 (Recall@5 / MRR) 与 ACL 越权安全评测
     */
    @PostMapping("/eval/seed-and-run")
    public ApiResponse<EvalReport> seedAndRunEval() {
        return ApiResponse.ok(ragEvalService.seedAndEvaluate());
    }
}
