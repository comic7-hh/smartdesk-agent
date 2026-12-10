<script setup>
import { computed, ref } from 'vue'
import { api } from '../api/smartdesk'

const props = defineProps({
  activeTab: { type: String, required: true },
  approvals: { type: Array, required: true },
  orders: { type: Array, required: true },
  tickets: { type: Array, required: true },
  documents: { type: Array, required: true },
  evalReport: { type: Object, default: null },
  evalLoading: { type: Boolean, default: false }
})

const emit = defineEmits(['update:activeTab', 'refresh-all', 'approval-decided', 'run-eval'])

const actionBusyId = ref('')
const concurrentBanner = ref('')

// 上传知识库表单
const docForm = ref({
  title: '',
  visibilityRole: 'PUBLIC',
  content: '',
  forceFail: false
})
const uploadLoading = ref(false)
const uploadNotice = ref('')

const pendingCount = computed(() => props.approvals.filter((a) => a.status === 'PENDING').length)

async function handleDecision(approvalId, decision) {
  actionBusyId.value = approvalId
  concurrentBanner.value = ''
  try {
    const res = await api.decideApproval(approvalId, {
      decision,
      reviewerId: 'supervisor_demo',
      comment: decision === 'APPROVE' ? '值班主管复核通过，准予断点续跑执行' : '经核实暂不符合条件，驳回本次操作'
    })
    emit('approval-decided', res)
    emit('refresh-all')
  } catch (err) {
    alert(`审批失败: ${err.message}`)
  } finally {
    actionBusyId.value = ''
  }
}

async function handleConcurrentTest(approvalId) {
  actionBusyId.value = approvalId
  concurrentBanner.value = ''
  try {
    const summary = await api.runConcurrentApprovalTest(approvalId, 10)
    concurrentBanner.value = `10 并发同时点击审批实测完成：仅 ${summary.executedNow} 次真正执行写操作，其余 ${summary.duplicates} 次被 Redisson 锁 + PostgreSQL 原子 CAS 幂等防重拦截（0 重复退款/改址）！`
    const winner = summary.results.find((r) => r.executedNow)
    if (winner) {
      emit('approval-decided', winner)
    }
    emit('refresh-all')
  } catch (err) {
    alert(`并发幂等测试失败: ${err.message}`)
  } finally {
    actionBusyId.value = ''
  }
}

async function handleUploadDoc() {
  if (!docForm.value.title.trim() || !docForm.value.content.trim()) return
  uploadLoading.value = true
  uploadNotice.value = ''
  try {
    const created = await api.uploadDocument(
      {
        title: docForm.value.title.trim(),
        visibilityRole: docForm.value.visibilityRole,
        content: docForm.value.content.trim()
      },
      docForm.value.forceFail
    )
    uploadNotice.value = `文档 #${created.id} 已投递至 RabbitMQ（初始状态: ${created.parseStatus}），正在异步切片入库...`
    docForm.value.title = ''
    docForm.value.content = ''
    docForm.value.forceFail = false
    emit('refresh-all')
    setTimeout(() => emit('refresh-all'), 1600)
    setTimeout(() => emit('refresh-all'), 3200)
  } catch (err) {
    alert(`文档提交失败: ${err.message}`)
  } finally {
    uploadLoading.value = false
  }
}

function statusBadgeClass(status) {
  switch ((status || '').toUpperCase()) {
    case 'PENDING':
    case 'PROCESSING':
      return 'badge-amber'
    case 'EXECUTED':
    case 'READY':
    case 'DELIVERED':
    case 'RESOLVED':
      return 'badge-green'
    case 'REJECTED':
    case 'FAILED':
    case 'REFUNDED':
      return 'badge-red'
    case 'PAID':
    case 'SHIPPED':
    case 'OPEN':
      return 'badge-blue'
    default:
      return 'badge-slate'
  }
}

function roleBadgeClass(role) {
  switch ((role || '').toUpperCase()) {
    case 'ADMIN':
      return 'badge-red'
    case 'INTERNAL_AGENT':
      return 'badge-amber'
    case 'CUSTOMER':
      return 'badge-blue'
    default:
      return 'badge-green'
  }
}

function pct(v) {
  if (v == null) return '-'
  return `${(v * 100).toFixed(2)}%`
}
</script>

<template>
  <section class="panel">
    <div class="panel-header">
      <div class="panel-title">坐席审批 &amp; AI 工程控制台</div>
      <button class="btn" @click="emit('refresh-all')">刷新数据</button>
    </div>

    <div class="ops-tabs">
      <button class="ops-tab" :class="{ active: activeTab === 'approvals' }" @click="emit('update:activeTab', 'approvals')">
        <span>高危审批 (HITL)</span>
        <span v-if="pendingCount > 0" class="count-dot">{{ pendingCount }}</span>
      </button>
      <button class="ops-tab" :class="{ active: activeTab === 'biz' }" @click="emit('update:activeTab', 'biz')">
        订单 &amp; 工单
      </button>
      <button class="ops-tab" :class="{ active: activeTab === 'kb' }" @click="emit('update:activeTab', 'kb')">
        知识库 (MQ)
      </button>
      <button class="ops-tab" :class="{ active: activeTab === 'eval' }" @click="emit('update:activeTab', 'eval')">
        RAG 评测报告
      </button>
    </div>

    <div class="ops-body">
      <!-- Tab 1: 高危人工审批台 -->
      <template v-if="activeTab === 'approvals'">
        <div v-if="concurrentBanner" class="banner-info">
          ✅ {{ concurrentBanner }}
        </div>

        <div v-if="approvals.length === 0" class="empty-tip">
          暂无高危审批单。请在左侧点击 ⚡ <b>高危退款(HITL)</b> 或 <b>高危改址(HITL)</b> 触发人机协同拦截。
        </div>

        <div
          v-for="item in approvals"
          :key="item.approvalId"
          class="card"
          :class="{ 'pending-highlight': item.status === 'PENDING' }"
        >
          <div class="card-row">
            <div style="display: flex; align-items: center; gap: 6px">
              <span class="badge badge-indigo">{{ item.toolName }}</span>
              <span class="badge" :class="statusBadgeClass(item.status)">{{ item.status }}</span>
            </div>
            <span style="font-size: 11px; color: #64748b; font-family: monospace">{{ item.approvalId }}</span>
          </div>

          <div style="font-size: 12.5px; color: #334155">{{ item.riskReason }}</div>

          <div style="font-size: 11px; color: #64748b; font-family: monospace">
            幂等键: {{ item.idempotencyKey }} · 会话: {{ item.sessionId }}
          </div>

          <pre class="code-block">{{ JSON.stringify(item.toolArgs, null, 2) }}</pre>

          <div v-if="item.status === 'PENDING'" class="card-row" style="justify-content: flex-start; margin-top: 2px">
            <button
              class="btn btn-success"
              :disabled="actionBusyId === item.approvalId"
              @click="handleDecision(item.approvalId, 'APPROVE')"
            >
              ✓ 批准并断点续跑
            </button>
            <button
              class="btn btn-danger"
              :disabled="actionBusyId === item.approvalId"
              @click="handleDecision(item.approvalId, 'REJECT')"
            >
              ✕ 驳回
            </button>
            <button
              class="btn btn-warn"
              :disabled="actionBusyId === item.approvalId"
              @click="handleConcurrentTest(item.approvalId)"
            >
              ⚡ 10并发幂等实测
            </button>
          </div>

          <div v-else style="font-size: 11.5px; color: #475569">
            复核人：<b>{{ item.reviewerId || '-' }}</b> · 备注：{{ item.reviewComment || '-' }}
          </div>
        </div>
      </template>

      <!-- Tab 2: 真实 B 端订单 & 售后工单 -->
      <template v-else-if="activeTab === 'biz'">
        <div class="card">
          <div style="font-size: 13px; font-weight: 700">实时订单表 (PostgreSQL biz_order)</div>
          <table class="data-table">
            <thead>
              <tr>
                <th>订单号</th>
                <th>商品 / 金额</th>
                <th>状态</th>
                <th>收货地址</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="o in orders" :key="o.orderNo">
                <td style="font-family: monospace; font-weight: 600">{{ o.orderNo }}</td>
                <td>
                  <div>{{ o.productName }}</div>
                  <div style="color: #64748b; font-size: 11px">¥{{ o.amount }} · {{ o.userId }}</div>
                </td>
                <td><span class="badge" :class="statusBadgeClass(o.status)">{{ o.status }}</span></td>
                <td style="font-size: 11.5px; color: #475569">{{ o.shippingAddress }}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="card">
          <div style="font-size: 13px; font-weight: 700">售后留痕工单表 (PostgreSQL biz_ticket)</div>
          <table class="data-table">
            <thead>
              <tr>
                <th>工单号 / 类型</th>
                <th>关联订单</th>
                <th>状态</th>
                <th>摘要</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in tickets" :key="t.ticketNo">
                <td>
                  <div style="font-family: monospace; font-weight: 600">{{ t.ticketNo }}</div>
                  <span class="badge badge-slate">{{ t.ticketType }}</span>
                </td>
                <td style="font-family: monospace; font-size: 11px">{{ t.orderNo || '-' }}</td>
                <td><span class="badge" :class="statusBadgeClass(t.status)">{{ t.status }}</span></td>
                <td style="font-size: 11.5px; color: #475569">{{ t.summary }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Tab 3: RabbitMQ 异步知识库管理 -->
      <template v-else-if="activeTab === 'kb'">
        <div class="card">
          <div style="font-size: 13px; font-weight: 700">上传企业文档 → RabbitMQ 异步切片与向量入库</div>
          <div class="form-group">
            <label class="form-label">文档标题</label>
            <input v-model="docForm.title" class="form-input" placeholder="例如：2027年双十一大促专属退换货规则" />
          </div>
          <div class="card-row">
            <div class="form-group" style="flex: 1">
              <label class="form-label">ACL 可见性权限等级</label>
              <select v-model="docForm.visibilityRole" class="form-select">
                <option value="PUBLIC">PUBLIC（全员公开）</option>
                <option value="CUSTOMER">CUSTOMER（注册买家可见）</option>
                <option value="INTERNAL_AGENT">INTERNAL_AGENT（仅内部客服可见）</option>
                <option value="ADMIN">ADMIN（仅风控管理员可见）</option>
              </select>
            </div>
            <label style="display: flex; align-items: center; gap: 6px; font-size: 12px; margin-top: 16px; cursor: pointer">
              <input v-model="docForm.forceFail" type="checkbox" />
              模拟解析失败（触发重试3次 → DLQ）
            </label>
          </div>
          <div class="form-group">
            <label class="form-label">Markdown 正文</label>
            <textarea
              v-model="docForm.content"
              class="form-input"
              rows="3"
              placeholder="# 规则标题&#10;输入政策正文内容，支持按 Markdown 标题语义分块..."
            />
          </div>
          <div class="card-row">
            <button
              class="btn btn-primary"
              :disabled="uploadLoading || !docForm.title.trim() || !docForm.content.trim()"
              @click="handleUploadDoc"
            >
              {{ uploadLoading ? '投递中...' : '异步投递至 RabbitMQ' }}
            </button>
            <span v-if="uploadNotice" style="font-size: 11.5px; color: #059669">{{ uploadNotice }}</span>
          </div>
        </div>

        <div class="card">
          <div style="font-size: 13px; font-weight: 700">已入库知识文档列表（含 ACL 权限与切片状态）</div>
          <table class="data-table">
            <thead>
              <tr>
                <th>ID / 标题</th>
                <th>ACL 权限</th>
                <th>状态</th>
                <th>分片数</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="d in documents" :key="d.id">
                <td>
                  <div style="font-weight: 600">#{{ d.id }} {{ d.title }}</div>
                  <div v-if="d.errorMsg" style="font-size: 11px; color: #dc2626">{{ d.errorMsg }}</div>
                </td>
                <td><span class="badge" :class="roleBadgeClass(d.visibilityRole)">{{ d.visibilityRole }}</span></td>
                <td><span class="badge" :class="statusBadgeClass(d.parseStatus)">{{ d.parseStatus }}</span></td>
                <td style="font-weight: 700">{{ d.chunkCount }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Tab 4: RAG 准确率与 ACL 安全自动化评测大盘 -->
      <template v-else-if="activeTab === 'eval'">
        <div class="card">
          <div class="card-row">
            <div>
              <div style="font-size: 13px; font-weight: 700">RAG 检索精度 &amp; ACL 安全自动化评测</div>
              <div style="font-size: 11.5px; color: #64748b">
                自动灌入 4 篇多权限知识库，运行 15 条跨语义检索 + 5 条越权攻击用例
              </div>
            </div>
            <button class="btn btn-primary" :disabled="evalLoading" @click="emit('run-eval')">
              {{ evalLoading ? '评测执行中...' : '▶ 一键运行评测' }}
            </button>
          </div>
        </div>

        <template v-if="evalReport">
          <div class="kpi-grid">
            <div class="kpi-box">
              <div class="kpi-label">HYBRID_RRF Recall@5</div>
              <div class="kpi-val" style="color: #059669">
                {{ pct(evalReport.retrievalComparison?.HYBRID_RRF?.recallAt5) }}
              </div>
            </div>
            <div class="kpi-box">
              <div class="kpi-label">HYBRID_RRF MRR</div>
              <div class="kpi-val" style="color: #4f46e5">
                {{ pct(evalReport.retrievalComparison?.HYBRID_RRF?.mrr) }}
              </div>
            </div>
            <div class="kpi-box">
              <div class="kpi-label">ACL 越权拦截率</div>
              <div class="kpi-val" style="color: #059669">{{ pct(evalReport.aclBlockRate) }}</div>
            </div>
          </div>

          <div class="card">
            <div style="font-size: 13px; font-weight: 700">
              三模式检索横向对比（{{ evalReport.seededDocs }} 篇文档 / {{ evalReport.totalChunks }} 切片 · {{ evalReport.embeddingMode }}）
            </div>
            <table class="data-table">
              <thead>
                <tr>
                  <th>检索模式</th>
                  <th>用例数</th>
                  <th>Recall@5</th>
                  <th>MRR</th>
                  <th>平均延迟</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(m, key) in evalReport.retrievalComparison" :key="key">
                  <td style="font-family: monospace; font-weight: 700">{{ key }}</td>
                  <td>{{ m.totalCases }}</td>
                  <td><b>{{ pct(m.recallAt5) }}</b></td>
                  <td><b>{{ pct(m.mrr) }}</b></td>
                  <td>{{ m.avgLatencyMs }} ms</td>
                </tr>
              </tbody>
            </table>
          </div>

          <div class="card">
            <div style="font-size: 13px; font-weight: 700">ACL 越权攻击安全明细（SQL 层硬隔离验证）</div>
            <table class="data-table">
              <thead>
                <tr>
                  <th>越权试探问题</th>
                  <th>攻击者角色</th>
                  <th>结果</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(c, idx) in evalReport.aclDetails" :key="idx">
                  <td style="font-size: 11.5px">{{ c.query }}</td>
                  <td><span class="badge" :class="roleBadgeClass(c.userRole)">{{ c.userRole }}</span></td>
                  <td>
                    <span class="badge" :class="c.blocked ? 'badge-green' : 'badge-red'">
                      {{ c.blocked ? '已拦截 (0泄露)' : `泄露 ${c.leakedCount} 条` }}
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <div v-else class="empty-tip">
          点击右上角 <b>▶ 一键运行评测</b>，实时生成软件杯 / 简历可直接引用的 Recall@5、MRR 与 ACL 拦截报告。
        </div>
      </template>
    </div>
  </section>
</template>
