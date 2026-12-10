package com.smartdesk.agent.engine.controller;

import com.smartdesk.agent.common.ApiResponse;
import com.smartdesk.agent.engine.approval.ApprovalService;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalDecisionRequest;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalDecisionResponse;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalSummary;
import com.smartdesk.agent.engine.model.EngineDtos.OrderView;
import com.smartdesk.agent.engine.model.EngineDtos.TicketView;
import com.smartdesk.agent.engine.tool.OrderBizToolService;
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
 * 右侧人工坐席审批台 & B 端业务订单/工单实时状态接口
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ApprovalController {

    private final ApprovalService approvalService;
    private final OrderBizToolService orderBizToolService;

    @GetMapping("/approvals")
    public ApiResponse<List<ApprovalSummary>> listApprovals(
            @RequestParam(name = "tenantId", defaultValue = "demo_tenant") String tenantId,
            @RequestParam(name = "status", required = false) String status
    ) {
        return ApiResponse.ok(approvalService.listApprovals(tenantId, status));
    }

    @GetMapping("/approvals/{approvalId}")
    public ApiResponse<ApprovalSummary> getApproval(@PathVariable String approvalId) {
        ApprovalSummary summary = approvalService.getApproval(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("Approval not found: " + approvalId));
        return ApiResponse.ok(summary);
    }

    /**
     * 人工审批决策接口（APPROVE / REJECT），内置 Redisson 锁 + PostgreSQL 原子 CAS 幂等防重与断点续跑
     */
    @PostMapping("/approvals/{approvalId}/decide")
    public ApiResponse<ApprovalDecisionResponse> decide(
            @PathVariable String approvalId,
            @Valid @RequestBody ApprovalDecisionRequest request
    ) {
        return ApiResponse.ok(approvalService.decide(approvalId, request));
    }

    @GetMapping("/biz/orders")
    public ApiResponse<List<OrderView>> listOrders(
            @RequestParam(name = "tenantId", defaultValue = "demo_tenant") String tenantId
    ) {
        return ApiResponse.ok(orderBizToolService.listAllOrders(tenantId));
    }

    @GetMapping("/biz/tickets")
    public ApiResponse<List<TicketView>> listTickets(
            @RequestParam(name = "tenantId", defaultValue = "demo_tenant") String tenantId
    ) {
        return ApiResponse.ok(orderBizToolService.listAllTickets(tenantId));
    }
}
