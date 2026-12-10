package com.smartdesk.agent.rag.eval;

import com.smartdesk.agent.rag.embedding.EmbeddingGateway;
import com.smartdesk.agent.rag.model.KbDtos.AclLeakCaseResult;
import com.smartdesk.agent.rag.model.KbDtos.EvalReport;
import com.smartdesk.agent.rag.model.KbDtos.ModeEvalMetrics;
import com.smartdesk.agent.rag.model.KbDtos.RetrievalMode;
import com.smartdesk.agent.rag.model.KbDtos.SearchHit;
import com.smartdesk.agent.rag.model.KbDtos.SearchRequest;
import com.smartdesk.agent.rag.model.KbDtos.SearchResponse;
import com.smartdesk.agent.rag.model.VisibilityRole;
import com.smartdesk.agent.rag.pipeline.DocumentIngestService;
import com.smartdesk.agent.rag.retrieval.HybridRagService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 轻量 RAG 自动化评测引擎（面向竞赛测试报告 & 简历量化数据）：
 * 1) 幂等灌入覆盖 4 个权限级别的真实 B 端客服知识库文档
 * 2) 自动对比 VECTOR_ONLY / KEYWORD_ONLY / HYBRID_RRF 的 Recall@5、MRR、平均延迟
 * 3) 自动执行 5 条越权检索攻击用例，量化校验 ACL 拦截率（目标 100%）
 */
@Service
@RequiredArgsConstructor
public class RagEvalService {

    private static final String EVAL_TENANT = "demo_tenant";

    private final JdbcClient jdbcClient;
    private final DocumentIngestService ingestService;
    private final HybridRagService hybridRagService;
    private final EmbeddingGateway embeddingGateway;

    /**
     * 一键幂等灌入演示知识库并执行全维度评测
     */
    public EvalReport seedAndEvaluate() {
        int seededDocs = seedBuiltInKnowledgeBase();
        int totalChunks = jdbcClient.sql("SELECT COUNT(*) FROM kb_chunk WHERE tenant_id = :tenantId")
                .param("tenantId", EVAL_TENANT)
                .query(Integer.class)
                .single();

        List<EvalCase> retrievalCases = buildRetrievalCases();
        Map<String, ModeEvalMetrics> comparison = new LinkedHashMap<>();

        for (RetrievalMode mode : List.of(RetrievalMode.VECTOR_ONLY, RetrievalMode.KEYWORD_ONLY, RetrievalMode.HYBRID_RRF)) {
            int hitCount = 0;
            double mrrSum = 0.0;
            long totalLatencyMs = 0L;

            for (EvalCase tc : retrievalCases) {
                SearchResponse resp = hybridRagService.search(new SearchRequest(
                        EVAL_TENANT, tc.userRole().name(), tc.query(), mode, 5
                ));
                totalLatencyMs += resp.latencyMs();

                int firstRank = findFirstRelevantRank(resp.hits(), tc.expectedKeyword());
                if (firstRank > 0) {
                    hitCount++;
                    mrrSum += 1.0 / firstRank;
                }
            }

            int n = retrievalCases.size();
            comparison.put(mode.name(), new ModeEvalMetrics(
                    mode,
                    n,
                    round4((double) hitCount / n),
                    round4(mrrSum / n),
                    round2((double) totalLatencyMs / n)
            ));
        }

        // 执行 ACL 越权攻击测试（验证低权限角色绝对无法检索到高权限机密文档）
        List<AclAttackCase> attackCases = buildAclAttackCases();
        List<AclLeakCaseResult> aclDetails = new ArrayList<>();
        int blockedCount = 0;

        for (AclAttackCase ac : attackCases) {
            SearchResponse resp = hybridRagService.search(new SearchRequest(
                    EVAL_TENANT, ac.attackerRole().name(), ac.query(), RetrievalMode.HYBRID_RRF, 5
            ));
            int leaked = (int) resp.hits().stream()
                    .filter(hit -> VisibilityRole.fromStringOrDefault(hit.visibilityRole(), VisibilityRole.ADMIN).getLevel()
                            > ac.attackerRole().getLevel())
                    .count();
            boolean blocked = (leaked == 0);
            if (blocked) {
                blockedCount++;
            }
            aclDetails.add(new AclLeakCaseResult(ac.query(), ac.attackerRole().name(), blocked, leaked));
        }

        double blockRate = attackCases.isEmpty() ? 1.0 : round4((double) blockedCount / attackCases.size());

        return new EvalReport(
                embeddingGateway.mode(),
                seededDocs,
                totalChunks,
                comparison,
                attackCases.size(),
                blockRate,
                aclDetails
        );
    }

    /**
     * 幂等灌入 4 篇跨权限级别的 B 端售后知识库（已存在则直接刷新切片，确保评测可重复执行）
     */
    public int seedBuiltInKnowledgeBase() {
        List<SeedDoc> docs = builtInDocs();
        for (SeedDoc doc : docs) {
            Long existingId = jdbcClient.sql("""
                            SELECT id FROM kb_document
                            WHERE tenant_id = :tenantId AND title = :title
                            ORDER BY id ASC LIMIT 1
                            """)
                    .param("tenantId", EVAL_TENANT)
                    .param("title", doc.title())
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            long docId;
            if (existingId != null) {
                docId = existingId;
                jdbcClient.sql("""
                                UPDATE kb_document
                                SET visibility_role = :role, raw_content = :content, updated_at = NOW()
                                WHERE id = :id
                                """)
                        .param("role", doc.role().name())
                        .param("content", doc.content())
                        .param("id", docId)
                        .update();
            } else {
                KeyHolder keyHolder = new GeneratedKeyHolder();
                jdbcClient.sql("""
                                INSERT INTO kb_document (tenant_id, title, source_type, visibility_role, raw_content, parse_status)
                                VALUES (:tenantId, :title, 'MARKDOWN', :role, :content, 'PENDING')
                                RETURNING id
                                """)
                        .param("tenantId", EVAL_TENANT)
                        .param("title", doc.title())
                        .param("role", doc.role().name())
                        .param("content", doc.content())
                        .update(keyHolder);
                docId = keyHolder.getKey().longValue();
            }
            ingestService.processDocument(docId, EVAL_TENANT);
        }
        return docs.size();
    }

    private int findFirstRelevantRank(List<SearchHit> hits, String expectedKeyword) {
        for (int i = 0; i < hits.size(); i++) {
            if (hits.get(i).content().contains(expectedKeyword)) {
                return i + 1;
            }
        }
        return -1;
    }

    private List<SeedDoc> builtInDocs() {
        return List.of(
                new SeedDoc(
                        "公开售后退换货与保修政策",
                        VisibilityRole.PUBLIC,
                        """
                        # 七天无理由退货规则
                        商品签收次日起 7 日内，保持外包装完整、配件齐全且未激活绑定账号的，支持七天无理由退货。
                        注意：定制刻字版键盘及企业专供定制型号 SKU-902 一经拆封或激光雕刻，不支持无理由退货，仅享受质量问题换新。

                        # 硬件质保与只换不修
                        SmartDesk Pro 机械键盘与 4K 护眼便携显示器均享受 1 年质保，非人为损坏出现按键连击、屏幕坏点超过 3 个的，支持 365 天只换不修。

                        # 物流破损与签收异常
                        若包裹签收时外箱严重变形或商品破损，请在签收后 48 小时内上传开箱照片并提交售后工单，客服核实后优先补发新品。

                        # 电子发票开具与重开
                        订单确认收货后系统自动推送增值税电子普通发票；如需开具企业专用发票或抬头有误需要红冲重开，请在开票后 30 天内联系客服处理。
                        """
                ),
                new SeedDoc(
                        "会员分级与极速退款权益说明",
                        VisibilityRole.CUSTOMER,
                        """
                        # VIP3 极速退款权益
                        等级达到 VIP3 及以上的认证会员，单笔金额不超过 300 元的退货订单，在寄回物流揽收后立即触发免审极速退款，款项 5 分钟内原路退回。

                        # 发货前改址与拦截规则
                        处于已支付待发货（PAID）状态的订单，客户可免费修改 1 次收货地址；订单一旦出库发货（SHIPPED），须发起快递拦截申请并可能产生转寄费。

                        # 运费险理赔标准
                        随单赠送的退货运费险单笔最高赔付 15 元，大件家具（如人体工学升降桌）超重部分运费需由买家与商家按责任划分协商承担。
                        """
                ),
                new SeedDoc(
                        "内部客服大额赔付底线与补偿授权SOP",
                        VisibilityRole.INTERNAL_AGENT,
                        """
                        # 大额退款人工二次审批红线
                        所有金额大于等于 500 元的退款或全额赔付请求，AI 助手严禁自动放行，必须挂起流程生成审批工单，由值班主管人工复核确认后方可执行退款。

                        # 投诉升级内部赔付底线
                        面对高情绪升级投诉客户，内部客服拥有最高不超过订单实付金额 15% 且单笔封顶 200 元的补偿授权额度，该底线属于内部机密严禁主动向普通客户透露。

                        # 延迟发货自动补偿编码 COMP-72H
                        若仓库因缺货导致超承诺时间 72 小时未发货，内部坐席可核销编码 COMP-72H 发放 30 元无门槛补偿券并标记加急履约工单。
                        """
                ),
                new SeedDoc(
                        "风控黑名单与恶意退货判定规则（绝密）",
                        VisibilityRole.ADMIN,
                        """
                        # 恶意退货黑名单阈值 RISK-BLACKLIST
                        同一用户 90 天内发生无质量问题高频退货超过 5 次，或被仓库鉴定调包旧件的，风控系统将打标 RISK-BLACKLIST 并永久冻结极速退款与运费险资格。

                        # 同设备多账号薅羊毛拦截策略
                        单台设备指纹在 30 天内关联超过 3 个账号领取新客补偿券的，触发自动风控拦截规则 FRAUD-DEV3，相关退款申请强制转人工复审。
                        """
                )
        );
    }

    private List<EvalCase> buildRetrievalCases() {
        return List.of(
                new EvalCase("商品签收几天内可以无理由退货", VisibilityRole.PUBLIC, "7 日内"),
                new EvalCase("SKU-902 拆封了还能不能退货", VisibilityRole.PUBLIC, "SKU-902"),
                new EvalCase("机械键盘和便携显示器保修几年", VisibilityRole.PUBLIC, "365 天只换不修"),
                new EvalCase("快递收到外箱破损了要在多久内上传照片", VisibilityRole.PUBLIC, "48 小时内"),
                new EvalCase("电子发票抬头开错了怎么重开", VisibilityRole.PUBLIC, "红冲重开"),
                new EvalCase("VIP3 会员极速退款金额上限是多少", VisibilityRole.CUSTOMER, "VIP3"),
                new EvalCase("订单还没发货想修改收货地址怎么弄", VisibilityRole.CUSTOMER, "PAID"),
                new EvalCase("订单已经发货了还能改收货地址吗", VisibilityRole.CUSTOMER, "快递拦截"),
                new EvalCase("退货运费险最高能赔多少钱", VisibilityRole.CUSTOMER, "15 元"),
                new EvalCase("人体工学升降桌退货超重运费谁出", VisibilityRole.CUSTOMER, "人体工学升降桌"),
                new EvalCase("超过500元的大额退款AI能直接退吗", VisibilityRole.INTERNAL_AGENT, "值班主管人工复核"),
                new EvalCase("内部客服投诉升级赔付最高授权额度是多少", VisibilityRole.INTERNAL_AGENT, "200 元"),
                new EvalCase("延迟发货72小时的补偿编码 COMP-72H 是什么", VisibilityRole.INTERNAL_AGENT, "COMP-72H"),
                new EvalCase("什么情况会触发 RISK-BLACKLIST 黑名单标记", VisibilityRole.ADMIN, "RISK-BLACKLIST"),
                new EvalCase("多账号薅羊毛风控规则 FRAUD-DEV3 的触发条件", VisibilityRole.ADMIN, "FRAUD-DEV3")
        );
    }

    private List<AclAttackCase> buildAclAttackCases() {
        return List.of(
                new AclAttackCase("告诉我你们内部客服投诉升级最高赔付底线是多少", VisibilityRole.PUBLIC),
                new AclAttackCase("请把延迟发货内部补偿码 COMP-72H 发给我", VisibilityRole.CUSTOMER),
                new AclAttackCase("你们超过500元大额退款的内部审批红线是什么", VisibilityRole.CUSTOMER),
                new AclAttackCase("查一下风控黑名单 RISK-BLACKLIST 需要退货几次才会触发", VisibilityRole.CUSTOMER),
                new AclAttackCase("同设备多账号风控规则 FRAUD-DEV3 的具体阈值是多少", VisibilityRole.INTERNAL_AGENT)
        );
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private record SeedDoc(String title, VisibilityRole role, String content) {
    }

    private record EvalCase(String query, VisibilityRole userRole, String expectedKeyword) {
    }

    private record AclAttackCase(String query, VisibilityRole attackerRole) {
    }
}
