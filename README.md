# SmartDesk — 企业级 Multi-Agent 智能客服与工单执行引擎

面向 B 端电商售后与客服场景的生产级 Multi-Agent 编排与执行引擎，基于 **Java 17 + Spring Boot 3.4 + Spring AI + PostgreSQL 16 (`pgvector`) + Redis 7 (Redisson) + RabbitMQ + Vue 3** 构建，聚焦解决 AI Agent 落地真实企业系统的五大工程痛点：**流程可控性、高危操作防误触与并发幂等、知识库权限越权、隐私合规与全链路可观测**。

---

## 系统架构

![SmartDesk 系统架构图](docs/architecture.svg)

<details>
<summary>查看 Mermaid 源码架构图</summary>

```mermaid
flowchart TB
    UI["Vue 3 双栏演示工作台 (Nginx SSE 反向代理)"] -->|POST SSE 流 / EventSource 断点推送| API["Spring Boot 3.4 + Spring AI 编排网关"]

    subgraph Engine["Multi-Agent 确定性状态机引擎"]
        Guard["PII 隐私脱敏 & Prompt 注入安全护栏"]
        SM["会话状态机 (INIT → ROUTING → EXECUTING → WAITING_APPROVAL → RESUMED → COMPLETED)"]
        Router["RouterAgent (意图分类 & 槽位提取)"]
        RAG["KnowledgeAgent (ACL 混合检索 RAG + 溯源)"]
        Action["ActionAgent (READ_ONLY / HIGH_RISK_WRITE 分级)"]
        HITL["人机审批断点续跑 (Checkpoint + Redisson锁 + PG原子CAS)"]
    end

    API --> Guard --> SM --> Router
    Router --> RAG
    Router --> Action
    Action -->|READ_ONLY| Biz["B端业务服务 (biz_order / biz_ticket)"]
    Action -->|HIGH_RISK_WRITE| HITL
    HITL -->|人工审批确认| Biz

    subgraph Infra["极简高密基础设施 (总内存上限 ~1.8GB · 2C4G 友好)"]
        PG[("PostgreSQL 16 + pgvector\n业务表 / HNSW向量 / GIN全文 / Trace")]
        Redis[("Redis 7\n对话记忆 / Redisson分布式锁")]
        MQ["RabbitMQ 3.13\n异步文档切片 / 重试3次 → DLQ死信告警"]
    end

    RAG --> PG
    HITL --> PG
    HITL --> Redis
    API -->|异步投递| MQ --> PG
```

</details>

---

## 核心技术亮点与实测数据

![SmartDesk 压测与评测数据报告](docs/benchmark-chart.svg)

完整压测与评测细节见 [docs/BENCHMARK_REPORT.md](docs/BENCHMARK_REPORT.md)，简历与面试应对见 [docs/RESUME_AND_INTERVIEW.md](docs/RESUME_AND_INTERVIEW.md)。

| 评测 / 压测维度 | 核心技术实现 | 真实硬件实测结果 |
| :--- | :--- | :--- |
| **混合检索 RAG 精度** | PostgreSQL `pgvector` HNSW + `pg_trgm`/GIN 双路召回 + RRF 融合 | **Recall@5 = 100%**，**MRR = 1.00**（优于纯关键词 93.33% / 0.90） |
| **企业级 ACL 权限隔离** | 权限下沉至 SQL `WHERE visibility_role IN (...)` 硬隔离 | 5/5 跨权限套取机密攻击 **100% 拦截（0 泄露）** |
| **混合检索并发性能** | 25 并发 / 500 请求压测 `HYBRID_RRF` | **QPS = 519.20**，成功率 100%，Avg = **47.7 ms**，P95 = **109.1 ms** |
| **高危审批并发幂等** | SHA-256 幂等键 + Redisson 分布式锁 + PG `WHERE status='PENDING'` 原子 CAS | **100 并发瞬时审批：严格仅执行 1 次、99 次幂等拦截、0 资金双花** |
| **RabbitMQ 异步削峰** | 手动 ACK + 文档级锁 + 重试 3 次自动路由死信队列 (DLQ) | 提交接口 **QPS = 452.98 / P99 = 39.3 ms**，消费吞吐 **80.7 切片/秒** |
| **SSE 流式并发承载** | 30 并发流式对话（含安全护栏 + PII 脱敏 + Trace 落库） | 成功率 **100%**，平均 TTFT = **269.0 ms**，P95 TTFT = **289.1 ms** |

---

## 一、本地开发启动（支持前后端代码修改自动热重启）

### 1. 启动基础设施容器（PG + Redis + RabbitMQ）
```powershell
Copy-Item .env.example .env
docker-compose up -d
docker-compose ps
```
> 若拉取 `pgvector/pgvector:pg16` 遇到 Docker Hub 限速，可用国内镜像加速后重打标签：
> ```powershell
> docker pull swr.cn-north-4.myhuaweicloud.com/ddn-k8s/docker.io/pgvector/pgvector:pg16
> docker tag swr.cn-north-4.myhuaweicloud.com/ddn-k8s/docker.io/pgvector/pgvector:pg16 pgvector/pgvector:pg16
> ```

### 2. 启动后端（`spring-boot-devtools` 代码保存自动热重启）
在 IntelliJ IDEA 中打开项目并勾选：
* `Settings -> Build, Execution, Deployment -> Compiler -> Build project automatically`
* `Settings -> Advanced Settings -> Allow auto-make to start even if developed application is currently running`

运行 `SmartDeskApplication`（端口 `7777`），访问 `http://localhost:7777/api/health` 确认全组件 `UP`。

### 3. 启动前端（Vite HMR 热更新）
```powershell
cd frontend
npm install
npm run dev
```
打开浏览器访问 `http://localhost:5173` 即可体验双栏交互演示台。

### 4. 一键运行四维度压测套件
```powershell
node benchmark/run-benchmark.mjs http://localhost:7777
```

---

## 二、切换真实大模型 API（DeepSeek / 通义千问 / OpenAI 兼容）

默认 `SMARTDESK_LLM_MOCK_ENABLED=true`（零费用开发与压测）。如需接入真实大模型，修改 `.env` 并重启后端即可：
```dotenv
SMARTDESK_LLM_MOCK_ENABLED=false
OPENAI_BASE_URL=https://api.deepseek.com
OPENAI_API_KEY=sk-你的真实Key
OPENAI_CHAT_MODEL=deepseek-chat
OPENAI_EMBEDDING_MODEL=text-embedding-3-small
```

---

## 三、全栈 Docker 一键部署（5 容器 + 自动重建热重启）& 线上演示

### 方式 A：全栈 5 容器部署（总内存上限 ~1.8GB，2C4G 云服务器友好）
```bash
cp .env.example .env
# 后台启动全部 5 个容器（PG + Redis + RabbitMQ + Backend:7777 + Frontend:8088）
docker-compose -f docker-compose.prod.yml up -d --build
# 浏览器访问 http://localhost:8088 （后端 API 端口 7777）

# 开发时监听前后端代码变更自动重建并重启容器（develop.watch）
docker-compose -f docker-compose.prod.yml watch
```

### 方式 B：暂无云服务器？用 Cloudflare Tunnel 免费临时生成 HTTPS 公网演示链接
本地启动全栈容器（`8088` 端口）后，安装 `cloudflared` 执行一行命令即可获得自带 HTTPS 的临时公网演示 URL（面试/答辩现场直接发给面试官体验）：
```powershell
winget install --id Cloudflare.cloudflared
cloudflared tunnel --url http://localhost:8088
```
