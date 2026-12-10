# SmartDesk 简历 STAR 精修与大厂面试/竞赛答辩指南

---

## 一、简历项目排版建议（替换《餐厅智能点餐系统》）

结合你的 2028 届大三简历现状，强烈建议将项目经历按 **含金量与时间倒序** 排列：
1. **第一顺位（核心王牌）**：**SmartDesk — 企业级 Multi-Agent 智能客服与工单执行引擎**（展示 Java 高并发中间件 + AI Agent 生产级工程闭环 + 量化压测）
2. **第二顺位（AI 全栈应用）**：**OfferPilot（AI 智能求职领航平台）**（展示多模态文档解析 + Prompt 编排）
3. **第三顺位（精简弱化）**：**轻舟外卖**（压缩至 2~3 行，仅保留基础业务研发背景，切勿放在首位）

> **同时务必修复你当前 PDF 简历的 3 处排版截断**：顶部“基本信息”与“技能证书”标题重叠、住址/学历被裁切、OfferPilot 与自我评价末行截断。

---

## 二、可直接粘贴进简历的 STAR 项目描述（推荐精炼版）

**2026.12 - 至今 | SmartDesk（企业级 Multi-Agent 智能客服与工单执行引擎） | 独立开发**
* **项目背景**：面向 B 端电商售后与客服场景，基于 **Java 17 + Spring Boot 3.4 + Spring AI + PostgreSQL (`pgvector`) + Redis (Redisson) + RabbitMQ + Vue 3** 打造生产级多智能体编排与工单执行平台，解决大模型在真实业务落地中的流程失控、高危操作防误触、知识库越权泄密与可观测缺失痛点。
* **核心工作与量化成果**：
  * **确定性状态机编排与安全护栏**：设计显式会话状态机（`INIT → ROUTING → EXECUTING → WAITING_APPROVAL → RESUMED → COMPLETED`）协同 `Router / Knowledge / Action` 三类智能体，前置 **Prompt 注入检测与可逆 PII 隐私脱敏护栏**（手机号/身份证/地址脱敏入模、业务执行时还原），结合 SSE 实现流式推流与全链路 `Trace Span` 耗时追踪，30 并发流式对话成功率 **100%**，P95 首字延迟 **289 ms**。
  * **高危写操作人机审批（HITL）与高并发幂等防重**：对业务工具实行风险分级（`READ_ONLY` 直接放行、`HIGH_RISK_WRITE` 拦截挂起），触发退款/改址时持久化 Checkpoint 快照并经人工审批断点续跑；采用 **SHA-256 业务幂等键 + Redisson 分布式锁 + PostgreSQL `WHERE status='PENDING'` 原子 CAS** 三重兜底，经 **100 并发瞬时审批压测**实现 **1 次执行 / 99 次幂等拦截（0 资金双花）**。
  * **ACL 权限隔离混合检索 RAG 与异步入库流水线**：利用 **RabbitMQ + Redisson 文档级锁 + 死信队列（DLQ）** 异步解耦 Markdown 语义分块与向量化，提交接口 P99 **39.3 ms**（QPS **453**）；基于 **PostgreSQL `pgvector` HNSW + `pg_trgm`/全文 GIN 双路召回与 RRF 融合**，在 SQL 层强制实施角色级 ACL 权限隔离，混合检索 **Recall@5 达 100%**（较纯关键词提升 6.7%）、**25 并发压测 QPS 达 519**、跨权限越权拦截率 **100%**。

---

## 三、面试官 & 中国软件杯评委高频 10 问（高分回答要点）

### 1. 为什么用 PostgreSQL + `pgvector` 做混合检索，而不用 MySQL + Elasticsearch + Milvus？
* **核心观点（架构权衡与第一性原理）**：
  1. **强一致 ACL 权限隔离与消除双写同步**：业务权限变更、文档状态更新与切片检索在同一事务库内完成，不需要额外维护 CDC/双写一致性，也不存在“业务删了权限但向量库还能搜出来”的安全漏洞；
  2. **极简高密成本优势**：单机/2C4G 云服务器下，PG+pgvector 内存仅 ~300MB，就能同时利用 HNSW 向量索引与 `pg_trgm`/GIN 倒排索引完成 RRF 融合，25 并发 QPS 超过 500；只有当向量规模突破千万级以上时，才需要演进为独立向量库（如 Milvus）分片集群。

### 2. PostgreSQL 内置 `to_tsvector('simple')` 对中文分词不好，你们怎么解决中文关键词召回的？
* 实测发现 `simple` 配置只按空格/标点切词，因此我们在 `kb_chunk.content` 上启用了 **`pg_trgm` 三元组扩展并建了 GIN 索引**，关键词路融合了 `word_similarity`（中文短语模糊匹配）+ `ts_rank_cd`（英文词元）+ 正则提取业务编码（如 `SKU-902`、`COMP-72H`）精准加权，再与向量路做 RRF 融合。

### 3. 你们高危审批的“100 并发防重”具体怎么保证绝对不会重复退款？
* 三道防线层层兜底：
  1. **挂起防重**：`idempotency_key = sha256(tenant|session|tool|sortedArgs)` + `agent_approval` 表 `UNIQUE(idempotency_key)` 唯一约束，防止大模型重试或用户连点生成多张待审单；
  2. **审批入口互斥**：Redisson 分布式锁 `smartdesk:lock:approval:decide:{approvalId}` 串行化同一审批单的并发回调；
  3. **数据库终极兜底（防锁超时/脑裂）**：事务内执行原子 CAS 更新 `UPDATE agent_approval SET status = 'APPROVED' WHERE approval_id = ? AND status = 'PENDING'`，受影响行数为 0 立即短路返回幂等响应，绝不调用下游退款接口。

### 4. 如果 RabbitMQ 消费文档切片时中途异常或宕机了怎么办？
* 消费端采用 **手动 ACK（`acknowledge-mode: manual`）** + 文档级 Redisson 锁防并发重入 + 事务内先删旧切片再插新切片的幂等重建；单条异常退避重试 3 次后显式 `basicNack(requeue=false)` 路由至死信交换机 `smartdesk.kb.dlx.exchange` 和死信队列 `smartdesk.kb.ingest.dlq`，由 DLQ 消费者自动标记文档 `FAILED` 并记录异常原因告警，避免毒消息无限循环打满 CPU。

### 5. 把订单、手机号发给外部大模型 API，怎么解决企业隐私合规问题？
* 在编排器入口前置 `PiiGuardrailService`：调用外部 LLM 前，正则识别手机号、18 位身份证号和详细收货地址，替换为会话级映射占位符（`[PHONE_1]`、`[ADDR_1]`），外部大模型全程只看到脱敏文本；落库日志/Redis 记忆采用不可逆星号遮罩；只有在本机安全执行业务工具或回传用户本人时才按映射表还原。

### 6. 为什么不直接用 Dify / LangChain 全权托管，而是自己用 Java 写状态机编排？
* B 端售后场景需要**确定性业务边界**（如金额/状态校验、数据库事务、强权限校验、高危写操作断点挂起与分布式锁）。低代码平台适合做 POC 原型，但在企业 Java 微服务体系里，自己掌控状态机（`SessionState`）和工具风险分级，才能真正把稳定性、幂等和 Trace 观测纳入统一工程治理。

### 7. 真实大模型 API 有限流又烧钱，你们的 SSE 并发压测是怎么做的？
* 我们把模型层抽象为 `LlmGateway` 和 `EmbeddingGateway` 接口，配置项 `smartdesk.llm.mock-enabled=true` 可无缝切换为内置的**可控延迟流式仿真器**（模拟真实首字延迟 TTFT=150ms、逐片输出间隔 15ms）以及**确定性中文 N-gram Feature Hashing 1024 维归一化向量器**，从而在不花 API 费用、不受外部限流干扰的前提下，精准压测出我们后端编排引擎、数据库索引、RabbitMQ 和 SSE 网关自身的真实瓶颈与额外延迟。

### 8. 前端生产环境用 Nginx 代理 SSE 时，需要注意什么坑？
* Nginx 默认开启 `proxy_buffering on`，会把后端逐字推送的 SSE Chunk 攒满缓冲区才一次性发给前端，导致“打字机效果卡死变成白屏最后一下全蹦出来”。因此在 `frontend/nginx.conf` 中必须针对 `/api/` 显式设置 `proxy_buffering off;`、`proxy_cache off;`、`proxy_http_version 1.1;`、`proxy_set_header Connection "";` 以及较长的 `proxy_read_timeout 3600s;`。

### 9. pgvector 查询时如何确保命中 HNSW 索引？
* 索引创建使用 `USING hnsw (embedding vector_cosine_ops)` 时，SQL 排序必须直接按距离运算符升序 `ORDER BY embedding <=> CAST(:qVec AS vector) ASC LIMIT N`，而不能写成 `ORDER BY (1 - (embedding <=> ...)) DESC`（否则表达式包装会导致优化器退化为全表顺序扫描）。

### 10. 如果后续业务量增长 100 倍，这个系统你会怎么演进？
* 1) `kb_chunk` 按 `tenant_id` 分区或将超千万级向量迁出至 Milvus/Qdrant 独立集群；2) 引入多模型路由网关（主备 LLM 熔断降级 + Redis Lua TPM/RPM 限流 + 语义缓存）；3) 将 `agent_trace_span` 切换为异步写入 ClickHouse / OpenTelemetry，降低主库写压力。
