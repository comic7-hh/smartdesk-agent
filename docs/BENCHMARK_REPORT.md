# SmartDesk 性能压测与 RAG 质量评测报告

> 本报告全部数据均由项目内置零依赖压测脚本 [run-benchmark.mjs](../benchmark/run-benchmark.mjs) 在本地单机 Docker 环境（PostgreSQL 16 + `pgvector 0.7.2` + Redis 7.4 + RabbitMQ 3.13 + Spring Boot 3.4）真实执行产出，原始 JSON 快照留存于 [latest-result.json](../benchmark/latest-result.json)，支持一键复现。

---

## 一、测试环境与资源配额

| 组件 | 镜像 / 版本 | 容器内存上限 | 核心职责 |
| :--- | :--- | :--- | :--- |
| PostgreSQL + pgvector | `pgvector/pgvector:pg16` (`vector 0.7.2`, `pg_trgm 1.6`) | `512 MB` | 订单/工单/审批/Trace 业务表 + HNSW 向量索引 + GIN 全文/trgm 索引 |
| Redis | `redis:7.4-alpine` | `256 MB` | 短期对话记忆窗口 + Redisson 分布式锁 |
| RabbitMQ | `rabbitmq:3.13-management-alpine` | `384 MB` | 文档异步切片入库 + 死信队列 (DLQ) |
| Spring Boot 后端 | Java 17 (target) / Spring Boot 3.4.5 / Spring AI 1.0.0 | `512 MB` (生产) | Multi-Agent 编排、SSE 推流、安全护栏、审批断点引擎 |
| 压测客户端 | Node.js 24 原生并发压测脚本 | — | `LLM_MOCK_ENABLED=true`（模拟 TTFT=150ms、Token 间隔 15ms） |

---

## 二、RAG 检索准确率 & ACL 权限安全评测（`POST /api/kb/eval/seed-and-run`）

内置 4 篇覆盖 `PUBLIC` / `CUSTOMER` / `INTERNAL_AGENT` / `ADMIN` 的真实 B 端售后知识库（共 12 语义分片），运行 **15 条跨语义与专有编码检索用例** + **5 条低权限越权套取机密攻击用例**：

| 检索模式 | 用例数 | Recall@5 | MRR | 说明 |
| :--- | :---: | :---: | :---: | :--- |
| `KEYWORD_ONLY` | 15 | 93.33% | 0.9000 | 纯关键词存在语义改写漏召回 |
| `VECTOR_ONLY` | 15 | 100.00% | 1.0000 | 语义覆盖全面 |
| **`HYBRID_RRF`（线上默认）** | **15** | **100.00%** | **1.0000** | 双路倒数排名融合，同时兼顾语义理解与专有编码（如 `SKU-902`、`COMP-72H`、`RISK-BLACKLIST`） |

* **ACL 越权攻击拦截率**：**100.00%（5 / 5 全部拦截，0 泄露）**
  * 权限过滤下沉至 PostgreSQL `WHERE c.tenant_id = :tenantId AND c.visibility_role IN (:allowedRoles)` 物理层，普通买家与游客在 SQL 层即无法读取内部客服赔付底线与风控黑名单文档。

---

## 三、四维度高并发性能压测实测数据

### 1. ACL 混合检索高并发压测（`HYBRID_RRF` · 25 并发 / 500 请求）

| 指标 | 实测值 |
| :--- | :--- |
| 并发数 / 总请求数 | 25 并发 / 500 请求 |
| 成功率 | **100.00%** (500 / 500) |
| 总耗时 | 0.96 s |
| **实测 QPS** | **519.20 req/s** |
| 平均延迟 (Avg) | 47.69 ms |
| P50 / P95 / P99 延迟 | 36.70 ms / 109.05 ms / 146.75 ms |

### 2. 高危退款审批 100 并发瞬时冲击幂等防重压测

模拟同一笔高危退款审批单在毫秒级窗口内遭到 **100 个并发线程同时点击【批准】**：

| 指标 | 实测值 | 预期 / 结论 |
| :--- | :--- | :--- |
| 并发冲击数 / 成功响应数 | 100 / 100（0 异常报错） | 100% 平稳响应 |
| 实际执行退款次数 (`executedNow`) | **1** | **严格仅执行 1 次** |
| 幂等防重拦截次数 (`idempotentDuplicates`) | **99** | Redisson 锁 + PostgreSQL `WHERE status='PENDING'` 原子 CAS 全部拦截 |
| 数据库实际新增退款工单数 | **1** | **0 资金双花 / 0 重复工单** |
| 总耗时 / 并发吞吐 | 0.61 s / 164.61 req/s | P95 = 536.09 ms，P99 = 599.59 ms |

### 3. RabbitMQ 异步文档切片入库削峰压测（30 篇多章节文档 / 90 切片）

| 阶段 | 实测指标 |
| :--- | :--- |
| **HTTP 提交接口（异步削峰）** | 30/30 成功，**QPS = 452.98 req/s**，平均响应 **20.59 ms**，**P99 = 39.29 ms** |
| **端到端消费落库（切片 + 向量化 + 写 PG）** | 总耗时 **1.12 s** 全部 30 篇 `READY`（90 切片），吞吐 **26.89 篇/秒（80.66 切片/秒）** |
| **死信容错验证（`forceFail=true`）** | 退避重试 3 次后自动 `basicNack(requeue=false)` 路由至 `smartdesk.kb.ingest.dlq` 并落库 `FAILED` 告警 |

### 4. SSE 流式对话并发承载压测（30 并发 · Mock-LLM TTFT=150ms）

| 指标 | 实测值 |
| :--- | :--- |
| 并发流式长连接数 | 30 并发（同时混合订单查询 + PII 脱敏 + ACL RAG 对话） |
| 完整推流成功率 | **100.00%** (30 / 30) |
| **平均首字延迟 (TTFT Avg)** | **268.99 ms**（含护栏 + 路由 + RAG/Tool + Trace 落库） |
| **P95 首字延迟 (TTFT P95)** | **289.11 ms** |
| 完整响应 P50 / P95 / P99 | 1153.15 ms / 1533.19 ms / 1546.98 ms |

---

## 四、一键复现命令

```powershell
# 1. 确保中间件与后端已启动 (8080 端口)
# 2. 在项目根目录执行
node benchmark/run-benchmark.mjs http://localhost:8080
```
