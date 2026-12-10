-- ============================================================================
-- SmartDesk: 企业级 Multi-Agent 智能客服与工单执行引擎
-- PostgreSQL 16 + pgvector 初始化脚本
-- ============================================================================

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- ----------------------------------------------------------------------------
-- 1. 模拟 B 端业务底表（订单 & 工单）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS biz_order (
    id               BIGSERIAL PRIMARY KEY,
    order_no         VARCHAR(64)    NOT NULL UNIQUE,
    tenant_id        VARCHAR(32)    NOT NULL DEFAULT 'demo_tenant',
    user_id          VARCHAR(64)    NOT NULL,
    product_name     VARCHAR(255)   NOT NULL,
    amount           NUMERIC(12, 2) NOT NULL,
    status           VARCHAR(32)    NOT NULL, -- PAID, SHIPPED, DELIVERED, REFUNDING, REFUNDED, CANCELLED
    shipping_address VARCHAR(512)   NOT NULL,
    logistics_no     VARCHAR(64),
    created_at       TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ    NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_biz_order_tenant_user ON biz_order (tenant_id, user_id);

CREATE TABLE IF NOT EXISTS biz_ticket (
    id          BIGSERIAL PRIMARY KEY,
    ticket_no   VARCHAR(64)  NOT NULL UNIQUE,
    tenant_id   VARCHAR(32)  NOT NULL DEFAULT 'demo_tenant',
    session_id  VARCHAR(64)  NOT NULL,
    order_no    VARCHAR(64),
    user_id     VARCHAR(64)  NOT NULL,
    ticket_type VARCHAR(32)  NOT NULL, -- REFUND, ADDRESS_CHANGE, LOGISTICS, COMPLAINT, GENERAL
    priority    VARCHAR(16)  NOT NULL DEFAULT 'NORMAL', -- LOW, NORMAL, HIGH, URGENT
    status      VARCHAR(32)  NOT NULL DEFAULT 'OPEN',   -- OPEN, IN_PROGRESS, RESOLVED, CLOSED
    summary     TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_biz_ticket_tenant_status ON biz_ticket (tenant_id, status);

-- ----------------------------------------------------------------------------
-- 2. ACL 权限隔离 RAG 知识库表（文档元信息 + 混合检索切片）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS kb_document (
    id              BIGSERIAL PRIMARY KEY,
    tenant_id       VARCHAR(32)  NOT NULL DEFAULT 'demo_tenant',
    title           VARCHAR(255) NOT NULL,
    source_type     VARCHAR(32)  NOT NULL DEFAULT 'MARKDOWN', -- MARKDOWN, TEXT, PDF
    visibility_role VARCHAR(32)  NOT NULL DEFAULT 'PUBLIC',   -- PUBLIC, CUSTOMER, INTERNAL_AGENT, ADMIN
    raw_content     TEXT,
    parse_status    VARCHAR(32)  NOT NULL DEFAULT 'PENDING',  -- PENDING, PROCESSING, READY, FAILED
    chunk_count     INT          NOT NULL DEFAULT 0,
    error_msg       TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_kb_doc_tenant_role ON kb_document (tenant_id, visibility_role, parse_status);

CREATE TABLE IF NOT EXISTS kb_chunk (
    id              BIGSERIAL PRIMARY KEY,
    doc_id          BIGINT       NOT NULL REFERENCES kb_document (id) ON DELETE CASCADE,
    tenant_id       VARCHAR(32)  NOT NULL DEFAULT 'demo_tenant',
    visibility_role VARCHAR(32)  NOT NULL DEFAULT 'PUBLIC',
    chunk_index     INT          NOT NULL,
    content         TEXT         NOT NULL,
    token_count     INT          NOT NULL DEFAULT 0,
    -- 全文检索向量列（simple 配置适配中英文基础词元，配合 pg_trgm 做混合召回）
    content_tsv     TSVECTOR GENERATED ALWAYS AS (to_tsvector('simple', coalesce(content, ''))) STORED,
    -- 1024 维向量（兼容 BGE-M3 / Qwen text-embedding-v3 等主流模型）
    embedding       VECTOR(1024),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- ACL 权限与文档外键索引
CREATE INDEX IF NOT EXISTS idx_kb_chunk_tenant_role ON kb_chunk (tenant_id, visibility_role);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_doc_id ON kb_chunk (doc_id);
-- 全文检索 GIN 索引 + 三元组 GIN 索引（支持中文子串/关键词高效匹配）
CREATE INDEX IF NOT EXISTS idx_kb_chunk_tsv_gin ON kb_chunk USING GIN (content_tsv);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_trgm_gin ON kb_chunk USING GIN (content gin_trgm_ops);
-- 向量余弦相似度 HNSW 索引
CREATE INDEX IF NOT EXISTS idx_kb_chunk_embedding_hnsw
    ON kb_chunk USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

-- ----------------------------------------------------------------------------
-- 3. Multi-Agent 会话状态机、高危操作断点审批 & 全链路 Trace 表
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_session (
    session_id    VARCHAR(64) PRIMARY KEY,
    tenant_id     VARCHAR(32) NOT NULL DEFAULT 'demo_tenant',
    user_id       VARCHAR(64) NOT NULL,
    user_role     VARCHAR(32) NOT NULL DEFAULT 'CUSTOMER', -- CUSTOMER, INTERNAL_AGENT, ADMIN
    state         VARCHAR(32) NOT NULL DEFAULT 'INIT',     -- INIT, ROUTING, EXECUTING, WAITING_APPROVAL, RESUMED, COMPLETED, FAILED
    current_agent VARCHAR(64),
    turn_count    INT         NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS agent_approval (
    approval_id        VARCHAR(64) PRIMARY KEY,
    session_id         VARCHAR(64) NOT NULL REFERENCES agent_session (session_id) ON DELETE CASCADE,
    tenant_id          VARCHAR(32) NOT NULL DEFAULT 'demo_tenant',
    -- 数据库级唯一幂等键：彻底兜底防止高并发或大模型重试导致重复退款/改址
    idempotency_key    VARCHAR(128) NOT NULL UNIQUE,
    tool_name          VARCHAR(64)  NOT NULL,
    tool_args          JSONB        NOT NULL,
    checkpoint_context JSONB        NOT NULL,
    risk_reason        VARCHAR(255) NOT NULL,
    status             VARCHAR(32)  NOT NULL DEFAULT 'PENDING', -- PENDING, APPROVED, REJECTED, EXECUTED, EXPIRED
    reviewer_id        VARCHAR(64),
    review_comment     TEXT,
    exec_result        JSONB,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_agent_approval_status ON agent_approval (tenant_id, status, created_at DESC);

CREATE TABLE IF NOT EXISTS agent_trace_span (
    span_id           VARCHAR(64) PRIMARY KEY,
    session_id        VARCHAR(64) NOT NULL,
    turn_id           VARCHAR(64) NOT NULL,
    parent_span_id    VARCHAR(64),
    span_type         VARCHAR(32) NOT NULL, -- ROUTER, RAG, LLM, TOOL, APPROVAL
    name              VARCHAR(128) NOT NULL,
    input_payload     JSONB,
    output_payload    JSONB,
    latency_ms        BIGINT      NOT NULL DEFAULT 0,
    ttft_ms           BIGINT,
    prompt_tokens     INT         NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    status            VARCHAR(16) NOT NULL DEFAULT 'OK', -- OK, ERROR, WAITING
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_trace_session_turn ON agent_trace_span (session_id, turn_id, created_at);

-- ----------------------------------------------------------------------------
-- 4. 演示种子数据（开箱即用）
-- ----------------------------------------------------------------------------
INSERT INTO biz_order (order_no, tenant_id, user_id, product_name, amount, status, shipping_address, logistics_no)
VALUES
    ('ORD-20261201-001', 'demo_tenant', 'u_1001', 'SmartDesk Pro 机械键盘', 599.00, 'DELIVERED', '湖南省长沙市岳麓区麓山南路1号', 'SF1029384756'),
    ('ORD-20261205-002', 'demo_tenant', 'u_1001', '4K 护眼便携显示器', 1299.00, 'PAID', '湖南省长沙市岳麓区麓山南路1号', NULL),
    ('ORD-20261208-003', 'demo_tenant', 'u_1002', '人体工学升降桌', 2499.00, 'SHIPPED', '广东省深圳市南山区科技园南区', 'JD8847362514')
ON CONFLICT (order_no) DO NOTHING;

INSERT INTO biz_ticket (ticket_no, tenant_id, session_id, order_no, user_id, ticket_type, priority, status, summary)
VALUES
    ('TKT-20261209-001', 'demo_tenant', 'seed_session_001', 'ORD-20261201-001', 'u_1001', 'LOGISTICS', 'NORMAL', 'RESOLVED', '用户咨询签收后外包装轻微破损，已核实产品完好并结单')
ON CONFLICT (ticket_no) DO NOTHING;
