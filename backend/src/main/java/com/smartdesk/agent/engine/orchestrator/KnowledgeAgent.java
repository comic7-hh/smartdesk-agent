package com.smartdesk.agent.engine.orchestrator;

import com.smartdesk.agent.engine.llm.LlmGateway;
import com.smartdesk.agent.engine.llm.LlmGateway.LlmStreamResult;
import com.smartdesk.agent.engine.trace.TraceService;
import com.smartdesk.agent.rag.model.KbDtos.RetrievalMode;
import com.smartdesk.agent.rag.model.KbDtos.SearchHit;
import com.smartdesk.agent.rag.model.KbDtos.SearchRequest;
import com.smartdesk.agent.rag.model.KbDtos.SearchResponse;
import com.smartdesk.agent.rag.model.VisibilityRole;
import com.smartdesk.agent.rag.retrieval.HybridRagService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 知识问答智能体 (KnowledgeAgent)：
 * 基于用户角色执行 SQL 级 ACL 混合检索，强制带溯源角标 [Ref#N] 生成流式回复。
 */
@Component
@RequiredArgsConstructor
public class KnowledgeAgent {

    private final HybridRagService hybridRagService;
    private final LlmGateway llmGateway;
    private final TraceService traceService;

    public String answer(
            String sessionId,
            String turnId,
            String tenantId,
            VisibilityRole userRole,
            String maskedQuery,
            Consumer<String> onToken,
            Consumer<Map<String, Object>> onTraceEvent
    ) {
        SearchResponse ragResp = hybridRagService.search(new SearchRequest(
                tenantId, userRole.name(), maskedQuery, RetrievalMode.HYBRID_RRF, 3
        ));

        List<Map<String, Object>> hitSummaries = ragResp.hits().stream()
                .map(h -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("refTag", h.refTag());
                    m.put("docTitle", h.docTitle());
                    m.put("visibilityRole", h.visibilityRole());
                    m.put("score", h.score());
                    m.put("vectorRank", h.vectorRank());
                    m.put("keywordRank", h.keywordRank());
                    return m;
                })
                .toList();

        var ragSpan = traceService.recordSpan(
                sessionId, turnId, null, "RAG", "HybridRagSearch(ACL=" + userRole.name() + ")",
                Map.of("query", maskedQuery, "userRole", userRole.name(), "allowedRoles", ragResp.allowedRoles()),
                Map.of("hitCount", ragResp.hits().size(), "hits", hitSummaries),
                ragResp.latencyMs(), null, 0, 0, "OK"
        );
        onTraceEvent.accept(Map.of("spanType", "RAG", "name", ragSpan.name(), "latencyMs", ragSpan.latencyMs(), "hits", hitSummaries));

        String systemPrompt = buildSystemPrompt(userRole, ragResp.hits());
        String mockDraft = buildGroundedDraft(userRole, ragResp.hits());

        LlmStreamResult llmResult = llmGateway.streamAnswer(systemPrompt, maskedQuery, mockDraft, onToken);

        traceService.recordSpan(
                sessionId, turnId, ragSpan.spanId(), "LLM", "KnowledgeAgentStream(" + llmResult.mode() + ")",
                Map.of("maskedQuery", maskedQuery, "refCount", ragResp.hits().size()),
                Map.of("replyLength", llmResult.content().length()),
                llmResult.latencyMs(), llmResult.ttftMs(), llmResult.promptTokens(), llmResult.completionTokens(), "OK"
        );
        onTraceEvent.accept(Map.of(
                "spanType", "LLM",
                "name", "KnowledgeAgentStream",
                "ttftMs", llmResult.ttftMs(),
                "latencyMs", llmResult.latencyMs(),
                "tokens", llmResult.promptTokens() + llmResult.completionTokens()
        ));

        return llmResult.content();
    }

    private String buildSystemPrompt(VisibilityRole role, List<SearchHit> hits) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是企业级智能客服助手（当前访客权限：").append(role.name()).append("）。\n");
        sb.append("严格依据以下检索到的知识库证据作答，并在关键结论后标注引用角标如 [Ref#1]。\n");
        sb.append("严禁编造未出现的政策，也严禁透露超出当前权限范围的内部赔付底线或风控参数。\n\n");
        for (SearchHit h : hits) {
            sb.append(h.refTag()).append(" 《").append(h.docTitle()).append("》(")
                    .append(h.visibilityRole()).append("):\n")
                    .append(h.content()).append("\n\n");
        }
        return sb.toString();
    }

    private String buildGroundedDraft(VisibilityRole role, List<SearchHit> hits) {
        if (hits.isEmpty()) {
            return String.format(
                    "根据您当前权限（%s）可访问的知识库范围，暂未检索到与该问题直接匹配的政策条款。如涉及内部授权规则或特殊售后诉求，建议联系人工高级坐席进一步核实。",
                    role.name()
            );
        }
        SearchHit top1 = hits.get(0);
        StringBuilder sb = new StringBuilder();
        sb.append("根据知识库检索结果（当前权限：").append(role.name()).append("），为您整理相关政策如下：\n\n");
        sb.append(cleanChunkForDisplay(top1.content())).append(" ").append(top1.refTag()).append("\n");
        if (hits.size() > 1 && hits.get(1).score() >= top1.score() * 0.7) {
            SearchHit top2 = hits.get(1);
            sb.append("\n补充参考：").append(cleanChunkForDisplay(top2.content())).append(" ").append(top2.refTag()).append("\n");
        }
        sb.append("\n来源文档：");
        for (int i = 0; i < Math.min(2, hits.size()); i++) {
            if (i > 0) {
                sb.append("、");
            }
            SearchHit h = hits.get(i);
            sb.append(h.refTag()).append("《").append(h.docTitle()).append("》[").append(h.visibilityRole()).append("]");
        }
        return sb.toString();
    }

    private String cleanChunkForDisplay(String content) {
        return content == null ? "" : content.replace("\n", " ").trim();
    }
}
