package com.smartdesk.agent.engine.orchestrator;

import com.smartdesk.agent.engine.model.EngineDtos.AgentIntent;
import com.smartdesk.agent.engine.model.EngineDtos.RouteDecision;
import org.springframework.stereotype.Component;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 路由智能体 (RouterAgent)：
 * 负责确定性意图识别与关键业务槽位（orderNo / newAddress）提取，
 * 严格区分“政策咨询”与“实际执行写操作”，避免将政策问答误触发高危工具。
 */
@Component
public class RouterAgent {

    private static final Pattern ORDER_NO_PATTERN = Pattern.compile("(ORD-\\d{8}-\\d{3,6})", Pattern.CASE_INSENSITIVE);
    private static final Pattern NEW_ADDR_PATTERN = Pattern.compile("(?:(?:修改|更改)(?:收货)?地址[为成：:]?|改为|修改为|改成|换到|寄到|送到|新地址[是为：:]?)\\s*([^，。！？\\n]{4,60})");

    public RouteDecision route(String originalMessage) {
        String text = originalMessage == null ? "" : originalMessage.trim();
        String orderNo = extractOrderNo(text);
        String newAddress = extractNewAddress(text);

        boolean askingPolicy = containsAny(text,
                "规则", "政策", "条件", "底线", "上限", "红线", "标准", "保修", "质保", "发票",
                "运费险", "黑名单", "风控", "补偿码", "COMP-72H", "SKU-902", "VIP3", "FRAUD",
                "能不能", "可以吗", "支持吗", "怎么算", "多少元", "几天", "多久", "是什么");

        // 1. 高危写操作：发起退款（需区分不是单纯问退款政策）
        boolean wantsRefundAction = containsAny(text, "申请退款", "帮我退", "我要退", "立即退款", "办理退款", "发起退款", "退掉订单", "给订单退款")
                || (orderNo != null && containsAny(text, "退款", "退货退款") && !askingPolicy);
        if (wantsRefundAction) {
            return new RouteDecision(
                    AgentIntent.APPLY_REFUND,
                    "ActionAgent",
                    orderNo,
                    null,
                    "检测到资金退款写操作意图，路由至 ActionAgent 执行高危风险分级检查",
                    0.96
            );
        }

        // 2. 高危写操作：修改收货地址
        boolean wantsAddressChange = (containsAny(text, "修改地址", "改地址", "修改收货地址", "更改收货地址", "换个收货地址", "地址改为", "地址改成") && !askingPolicy)
                || (orderNo != null && newAddress != null && containsAny(text, "地址", "寄到", "送到"));
        if (wantsAddressChange) {
            return new RouteDecision(
                    AgentIntent.MODIFY_ADDRESS,
                    "ActionAgent",
                    orderNo,
                    newAddress,
                    "检测到订单核心地址变更意图，路由至 ActionAgent 触发高危审批流程",
                    0.95
            );
        }

        // 3. 创建常规工单
        if (containsAny(text, "创建工单", "提交工单", "建一个工单", "新建工单", "投诉登记", "记录工单") && !askingPolicy) {
            return new RouteDecision(
                    AgentIntent.CREATE_TICKET,
                    "ActionAgent",
                    orderNo,
                    null,
                    "检测到售后工单创建意图，路由至 ActionAgent 执行低风险建单工具",
                    0.93
            );
        }

        // 4. 订单/物流只读查询
        if (orderNo != null || containsAny(text, "查订单", "查询订单", "我的订单", "订单状态", "物流单号", "查一下物流", "发货了吗")) {
            if (!askingPolicy) {
                return new RouteDecision(
                        AgentIntent.ORDER_QUERY,
                        "ActionAgent",
                        orderNo,
                        null,
                        "检测到订单与物流只读查询意图，路由至 ActionAgent 执行 READ_ONLY 工具",
                        0.94
                );
            }
        }

        // 5. 默认进入 ACL 混合检索知识库问答
        return new RouteDecision(
                AgentIntent.POLICY_QA,
                "KnowledgeAgent",
                orderNo,
                null,
                "识别为业务政策/规则咨询意图，路由至 KnowledgeAgent 执行 ACL 混合检索 RAG",
                0.90
        );
    }

    private String extractOrderNo(String text) {
        Matcher m = ORDER_NO_PATTERN.matcher(text);
        return m.find() ? m.group(1).toUpperCase() : null;
    }

    private String extractNewAddress(String text) {
        Matcher m = NEW_ADDR_PATTERN.matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private boolean containsAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }
}
