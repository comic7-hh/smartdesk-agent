package com.smartdesk.agent.engine.tool;

import com.smartdesk.agent.engine.model.EngineDtos.OrderView;
import com.smartdesk.agent.engine.model.EngineDtos.TicketView;
import com.smartdesk.agent.engine.model.EngineDtos.ToolExecResult;
import com.smartdesk.agent.engine.model.EngineDtos.ToolRiskLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 真实 B 端业务工具集（操作 PostgreSQL biz_order 与 biz_ticket）：
 * - READ_ONLY: query_order / create_ticket (低风险直接执行)
 * - HIGH_RISK_WRITE: apply_refund / modify_address (高危写操作，须经 ApprovalService 人工审批后执行)
 */
@Service
@RequiredArgsConstructor
public class OrderBizToolService {

    public static final String TOOL_QUERY_ORDER = "query_order";
    public static final String TOOL_CREATE_TICKET = "create_ticket";
    public static final String TOOL_APPLY_REFUND = "apply_refund";
    public static final String TOOL_MODIFY_ADDRESS = "modify_address";

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    private final JdbcClient jdbcClient;

    public ToolRiskLevel riskLevelOf(String toolName) {
        return switch (toolName) {
            case TOOL_APPLY_REFUND, TOOL_MODIFY_ADDRESS -> ToolRiskLevel.HIGH_RISK_WRITE;
            default -> ToolRiskLevel.READ_ONLY;
        };
    }

    /**
     * READ_ONLY 工具：查询单个订单或用户最近订单列表
     */
    public ToolExecResult queryOrder(String tenantId, String userId, String orderNo) {
        if (orderNo != null && !orderNo.isBlank()) {
            Optional<OrderView> opt = findOrderByNo(tenantId, orderNo.trim());
            if (opt.isEmpty()) {
                return new ToolExecResult(
                        TOOL_QUERY_ORDER,
                        ToolRiskLevel.READ_ONLY,
                        false,
                        "未查询到订单号 " + orderNo + "，请核对订单编号是否正确。",
                        Map.of("orderNo", orderNo)
                );
            }
            OrderView o = opt.get();
            Map<String, Object> data = toOrderMap(o);
            String summary = String.format(
                    "订单 %s（商品：%s，金额：¥%s）当前状态为【%s】，收货地址：%s，物流单号：%s。",
                    o.orderNo(), o.productName(), o.amount(), translateOrderStatus(o.status()),
                    o.shippingAddress(), o.logisticsNo() == null ? "尚未发货" : o.logisticsNo()
            );
            return new ToolExecResult(TOOL_QUERY_ORDER, ToolRiskLevel.READ_ONLY, true, summary, data);
        }

        List<OrderView> orders = listOrdersByUser(tenantId, userId);
        if (orders.isEmpty()) {
            return new ToolExecResult(
                    TOOL_QUERY_ORDER,
                    ToolRiskLevel.READ_ONLY,
                    false,
                    "当前账号 " + userId + " 名下暂无订单记录。",
                    Map.of("userId", userId)
            );
        }
        StringBuilder sb = new StringBuilder("为您查询到名下最近 ").append(orders.size()).append(" 笔订单：\n");
        for (OrderView o : orders) {
            sb.append(String.format("- %s | %s | ¥%s | 状态：%s%s\n",
                    o.orderNo(), o.productName(), o.amount(), translateOrderStatus(o.status()),
                    o.logisticsNo() != null ? " | 物流：" + o.logisticsNo() : ""));
        }
        return new ToolExecResult(
                TOOL_QUERY_ORDER,
                ToolRiskLevel.READ_ONLY,
                true,
                sb.toString().trim(),
                Map.of("orders", orders.stream().map(this::toOrderMap).toList())
        );
    }

    /**
     * 低风险工具：创建普通售后工单
     */
    @Transactional
    public ToolExecResult createTicket(
            String tenantId,
            String sessionId,
            String userId,
            String orderNo,
            String ticketType,
            String priority,
            String summary
    ) {
        String ticketNo = "TKT-" + LocalDate.now().format(DATE_FMT) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();

        jdbcClient.sql("""
                        INSERT INTO biz_ticket (ticket_no, tenant_id, session_id, order_no, user_id, ticket_type, priority, status, summary)
                        VALUES (:ticketNo, :tenantId, :sessionId, :orderNo, :userId, :ticketType, :priority, 'OPEN', :summary)
                        """)
                .param("ticketNo", ticketNo)
                .param("tenantId", tenantId)
                .param("sessionId", sessionId)
                .param("orderNo", orderNo)
                .param("userId", userId)
                .param("ticketType", ticketType == null ? "GENERAL" : ticketType)
                .param("priority", priority == null ? "NORMAL" : priority)
                .param("summary", summary)
                .update();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ticketNo", ticketNo);
        data.put("orderNo", orderNo);
        data.put("ticketType", ticketType == null ? "GENERAL" : ticketType);
        data.put("status", "OPEN");

        return new ToolExecResult(
                TOOL_CREATE_TICKET,
                ToolRiskLevel.READ_ONLY,
                true,
                "已为您创建售后工单【" + ticketNo + "】，客服团队将尽快跟进处理。",
                data
        );
    }

    /**
     * HIGH_RISK_WRITE 工具真正执行入口（仅限人工审批通过后由 ApprovalService 调用）
     */
    @Transactional
    public ToolExecResult executeApprovedHighRiskTool(
            String toolName,
            Map<String, Object> args,
            String tenantId,
            String sessionId,
            String userId
    ) {
        return switch (toolName) {
            case TOOL_APPLY_REFUND -> executeRefund(tenantId, sessionId, userId, args);
            case TOOL_MODIFY_ADDRESS -> executeModifyAddress(tenantId, sessionId, userId, args);
            default -> throw new IllegalArgumentException("Unsupported high-risk tool: " + toolName);
        };
    }

    private ToolExecResult executeRefund(String tenantId, String sessionId, String userId, Map<String, Object> args) {
        String orderNo = String.valueOf(args.getOrDefault("orderNo", "")).trim();
        String reason = String.valueOf(args.getOrDefault("reason", "用户申请售后退款"));

        Optional<OrderView> opt = findOrderByNo(tenantId, orderNo);
        if (opt.isEmpty()) {
            return new ToolExecResult(TOOL_APPLY_REFUND, ToolRiskLevel.HIGH_RISK_WRITE, false,
                    "退款失败：未找到订单 " + orderNo, Map.of("orderNo", orderNo));
        }
        OrderView order = opt.get();
        if ("REFUNDED".equalsIgnoreCase(order.status()) || "CANCELLED".equalsIgnoreCase(order.status())) {
            return new ToolExecResult(TOOL_APPLY_REFUND, ToolRiskLevel.HIGH_RISK_WRITE, false,
                    "订单 " + orderNo + " 当前已处于【" + translateOrderStatus(order.status()) + "】状态，无需重复退款。",
                    Map.of("orderNo", orderNo, "status", order.status()));
        }

        jdbcClient.sql("""
                        UPDATE biz_order
                        SET status = 'REFUNDED', updated_at = NOW()
                        WHERE tenant_id = :tenantId AND order_no = :orderNo
                        """)
                .param("tenantId", tenantId)
                .param("orderNo", orderNo)
                .update();

        ToolExecResult ticket = createTicket(
                tenantId, sessionId, userId, orderNo, "REFUND", "HIGH",
                "人工审批通过并完成退款 ¥" + order.amount() + "，原因：" + reason
        );

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("refundAmount", order.amount());
        data.put("newOrderStatus", "REFUNDED");
        data.put("ticketNo", ticket.data().get("ticketNo"));

        String msg = String.format(
                "审批已通过并执行成功！订单 %s（%s）已完成退款 ¥%s，状态已更新为【已退款】，同步生成售后留痕工单 %s。",
                orderNo, order.productName(), order.amount(), ticket.data().get("ticketNo")
        );
        return new ToolExecResult(TOOL_APPLY_REFUND, ToolRiskLevel.HIGH_RISK_WRITE, true, msg, data);
    }

    private ToolExecResult executeModifyAddress(String tenantId, String sessionId, String userId, Map<String, Object> args) {
        String orderNo = String.valueOf(args.getOrDefault("orderNo", "")).trim();
        String newAddress = String.valueOf(args.getOrDefault("newAddress", "")).trim();

        Optional<OrderView> opt = findOrderByNo(tenantId, orderNo);
        if (opt.isEmpty()) {
            return new ToolExecResult(TOOL_MODIFY_ADDRESS, ToolRiskLevel.HIGH_RISK_WRITE, false,
                    "修改地址失败：未找到订单 " + orderNo, Map.of("orderNo", orderNo));
        }
        OrderView order = opt.get();
        if (!"PAID".equalsIgnoreCase(order.status())) {
            ToolExecResult interceptTicket = createTicket(
                    tenantId, sessionId, userId, orderNo, "ADDRESS_CHANGE", "HIGH",
                    "订单已非待发货状态(" + order.status() + ")，申请快递拦截改派至：" + newAddress
            );
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("orderNo", orderNo);
            data.put("orderStatus", order.status());
            data.put("interceptTicketNo", interceptTicket.data().get("ticketNo"));
            return new ToolExecResult(
                    TOOL_MODIFY_ADDRESS, ToolRiskLevel.HIGH_RISK_WRITE, true,
                    String.format("订单 %s 当前状态为【%s】，已无法直接修改发货地址，已自动转交快递拦截工单 %s 跟进改派至【%s】。",
                            orderNo, translateOrderStatus(order.status()), interceptTicket.data().get("ticketNo"), newAddress),
                    data
            );
        }

        jdbcClient.sql("""
                        UPDATE biz_order
                        SET shipping_address = :newAddress, updated_at = NOW()
                        WHERE tenant_id = :tenantId AND order_no = :orderNo
                        """)
                .param("newAddress", newAddress)
                .param("tenantId", tenantId)
                .param("orderNo", orderNo)
                .update();

        ToolExecResult ticket = createTicket(
                tenantId, sessionId, userId, orderNo, "ADDRESS_CHANGE", "NORMAL",
                "人工审批通过，已将收货地址修改为：" + newAddress
        );

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNo", orderNo);
        data.put("oldAddress", order.shippingAddress());
        data.put("newAddress", newAddress);
        data.put("ticketNo", ticket.data().get("ticketNo"));

        String msg = String.format(
                "审批已通过并执行成功！订单 %s 的收货地址已更新为【%s】，留痕工单号：%s。",
                orderNo, newAddress, ticket.data().get("ticketNo")
        );
        return new ToolExecResult(TOOL_MODIFY_ADDRESS, ToolRiskLevel.HIGH_RISK_WRITE, true, msg, data);
    }

    public Optional<OrderView> findOrderByNo(String tenantId, String orderNo) {
        return jdbcClient.sql("""
                        SELECT order_no, user_id, product_name, amount, status, shipping_address, logistics_no, updated_at
                        FROM biz_order
                        WHERE tenant_id = :tenantId AND order_no = :orderNo
                        """)
                .param("tenantId", tenantId)
                .param("orderNo", orderNo)
                .query(this::mapOrder)
                .optional();
    }

    public List<OrderView> listAllOrders(String tenantId) {
        return jdbcClient.sql("""
                        SELECT order_no, user_id, product_name, amount, status, shipping_address, logistics_no, updated_at
                        FROM biz_order
                        WHERE tenant_id = :tenantId
                        ORDER BY id ASC
                        """)
                .param("tenantId", tenantId)
                .query(this::mapOrder)
                .list();
    }

    public List<OrderView> listOrdersByUser(String tenantId, String userId) {
        return jdbcClient.sql("""
                        SELECT order_no, user_id, product_name, amount, status, shipping_address, logistics_no, updated_at
                        FROM biz_order
                        WHERE tenant_id = :tenantId AND user_id = :userId
                        ORDER BY id ASC
                        """)
                .param("tenantId", tenantId)
                .param("userId", userId)
                .query(this::mapOrder)
                .list();
    }

    public List<TicketView> listAllTickets(String tenantId) {
        return jdbcClient.sql("""
                        SELECT ticket_no, session_id, order_no, user_id, ticket_type, priority, status, summary, created_at
                        FROM biz_ticket
                        WHERE tenant_id = :tenantId
                        ORDER BY id DESC
                        LIMIT 50
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new TicketView(
                        rs.getString("ticket_no"),
                        rs.getString("session_id"),
                        rs.getString("order_no"),
                        rs.getString("user_id"),
                        rs.getString("ticket_type"),
                        rs.getString("priority"),
                        rs.getString("status"),
                        rs.getString("summary"),
                        rs.getObject("created_at", OffsetDateTime.class)
                ))
                .list();
    }

    private OrderView mapOrder(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new OrderView(
                rs.getString("order_no"),
                rs.getString("user_id"),
                rs.getString("product_name"),
                rs.getBigDecimal("amount"),
                rs.getString("status"),
                rs.getString("shipping_address"),
                rs.getString("logistics_no"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }

    private Map<String, Object> toOrderMap(OrderView o) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("orderNo", o.orderNo());
        map.put("productName", o.productName());
        map.put("amount", o.amount());
        map.put("status", o.status());
        map.put("shippingAddress", o.shippingAddress());
        map.put("logisticsNo", o.logisticsNo());
        return map;
    }

    public static String translateOrderStatus(String status) {
        return switch (status == null ? "" : status.toUpperCase()) {
            case "PAID" -> "已支付待发货";
            case "SHIPPED" -> "已发货运输中";
            case "DELIVERED" -> "已签收";
            case "REFUNDING" -> "退款处理中";
            case "REFUNDED" -> "已退款";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }
}
