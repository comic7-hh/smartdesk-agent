<script setup>
import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { api, streamChat, subscribeSessionEvents } from './api/smartdesk'
import ChatPanel from './components/ChatPanel.vue'
import OpsPanel from './components/OpsPanel.vue'

const health = ref(null)
const sessionId = ref('')
const sessionState = ref('INIT')
const userRole = ref('CUSTOMER')
const streaming = ref(false)
const messages = ref([])

const activeTab = ref('approvals')
const approvals = ref([])
const orders = ref([])
const tickets = ref([])
const documents = ref([])
const evalReport = ref(null)
const evalLoading = ref(false)

let sessionEventSource = null
const seenResolvedApprovals = new Set()

function ensureEventSubscription(sid) {
  if (!sid) return
  if (sessionEventSource) {
    sessionEventSource.close()
  }
  sessionEventSource = subscribeSessionEvents(sid, (evt) => {
    if (!evt?.approvalId || seenResolvedApprovals.has(evt.approvalId)) return
    seenResolvedApprovals.add(evt.approvalId)
    sessionState.value = 'COMPLETED'
    messages.value.push({
      id: `resume_${evt.approvalId}`,
      role: 'assistant',
      agentName: evt.message?.agentName || 'ActionAgent(Resumed)',
      content: evt.message?.content || `审批单 ${evt.approvalId} 已处理完成，状态：${evt.status}`,
      resumed: true,
      traces: [
        {
          spanType: 'APPROVAL',
          name: 'HumanApprovalAndResume',
          approvalId: evt.approvalId,
          status: evt.status
        }
      ],
      traceOpen: true
    })
    refreshOpsData()
  })
}

async function refreshHealth() {
  try {
    health.value = await api.getHealth()
  } catch {
    health.value = { overallStatus: 'DOWN', components: {} }
  }
}

async function refreshOpsData() {
  try {
    const [aprs, ords, tkts, docs] = await Promise.all([
      api.listApprovals(),
      api.listOrders(),
      api.listTickets(),
      api.listDocuments()
    ])
    approvals.value = aprs || []
    orders.value = ords || []
    tickets.value = tkts || []
    documents.value = docs || []
  } catch (err) {
    console.warn('Refresh ops failed:', err)
  }
}

async function handleSend(text) {
  streaming.value = true
  sessionState.value = 'ROUTING'

  messages.value.push({
    id: `u_${Date.now()}`,
    role: 'user',
    userRole: userRole.value,
    content: text
  })

  const assistantMsg = reactive({
    id: `a_${Date.now()}`,
    role: 'assistant',
    agentName: 'RouterAgent',
    content: '',
    streaming: true,
    piiMaskedCount: 0,
    traces: [],
    traceOpen: true
  })
  messages.value.push(assistantMsg)

  try {
    await streamChat(
      {
        sessionId: sessionId.value || null,
        userId: 'u_1001',
        userRole: userRole.value,
        message: text
      },
      {
        onSession(meta) {
          if (meta?.sessionId && meta.sessionId !== sessionId.value) {
            sessionId.value = meta.sessionId
            ensureEventSubscription(meta.sessionId)
          }
        },
        onTrace(span) {
          assistantMsg.traces.push(span)
          if (span.spanType === 'ROUTER' && span.targetAgent) {
            assistantMsg.agentName = span.targetAgent
            sessionState.value = 'EXECUTING'
          }
          if (span.spanType === 'GUARDRAIL' && span.piiMaskedCount) {
            assistantMsg.piiMaskedCount = span.piiMaskedCount
          }
        },
        onToken(chunk) {
          assistantMsg.content += chunk
        },
        onApprovalRequired() {
          sessionState.value = 'WAITING_APPROVAL'
          activeTab.value = 'approvals'
          refreshOpsData()
        },
        onDone(meta) {
          if (meta?.state) sessionState.value = meta.state
          if (meta?.targetAgent) assistantMsg.agentName = meta.targetAgent
          if (meta?.piiMaskedCount) assistantMsg.piiMaskedCount = meta.piiMaskedCount
          refreshOpsData()
        },
        onError(msg) {
          assistantMsg.content += `\n[执行异常] ${msg}`
          sessionState.value = 'FAILED'
        }
      }
    )
  } catch (err) {
    assistantMsg.content = `请求失败：${err.message}（请确认 Spring Boot 后端已在 8080 端口启动）`
    sessionState.value = 'FAILED'
  } finally {
    assistantMsg.streaming = false
    streaming.value = false
  }
}

function handleApprovalDecided(decisionRes) {
  if (!decisionRes?.approvalId) return
  // 兜底：若事件流未命中同一会话或网络延迟，确保当前会话立即展示续跑消息
  if (decisionRes.sessionId === sessionId.value && !seenResolvedApprovals.has(decisionRes.approvalId)) {
    seenResolvedApprovals.add(decisionRes.approvalId)
    sessionState.value = 'COMPLETED'
    messages.value.push({
      id: `resume_${decisionRes.approvalId}`,
      role: 'assistant',
      agentName: 'ActionAgent(Resumed)',
      content: decisionRes.resumedReply,
      resumed: true,
      traces: [
        {
          spanType: 'APPROVAL',
          name: 'HumanApprovalAndResume',
          approvalId: decisionRes.approvalId,
          status: decisionRes.status
        }
      ],
      traceOpen: true
    })
  }
}

async function handleRunEval() {
  evalLoading.value = true
  try {
    evalReport.value = await api.runRagEval()
    await refreshOpsData()
  } catch (err) {
    alert(`评测失败: ${err.message}`)
  } finally {
    evalLoading.value = false
  }
}

function handleResetSession() {
  if (sessionEventSource) {
    sessionEventSource.close()
    sessionEventSource = null
  }
  sessionId.value = ''
  sessionState.value = 'INIT'
  messages.value = []
  seenResolvedApprovals.clear()
}

onMounted(async () => {
  await Promise.all([refreshHealth(), refreshOpsData()])
})

onUnmounted(() => {
  if (sessionEventSource) sessionEventSource.close()
})
</script>

<template>
  <div class="app-shell">
    <header class="topbar">
      <div class="brand">
        <div class="brand-logo">SD</div>
        <div>
          <span class="brand-title">SmartDesk</span>
          <span class="brand-sub">Multi-Agent 智能客服与工单执行引擎</span>
        </div>
      </div>

      <div class="topbar-right">
        <span class="infra-pill">
          <span class="dot" :class="health?.components?.postgres?.status === 'UP' ? 'up' : 'down'" />
          PG+pgvector {{ health?.components?.postgres?.pgvectorVersion || '' }}
        </span>
        <span class="infra-pill">
          <span class="dot" :class="health?.components?.redis?.status === 'UP' ? 'up' : 'down'" />
          Redis
        </span>
        <span class="infra-pill">
          <span class="dot" :class="health?.components?.rabbitmq?.status === 'UP' ? 'up' : 'down'" />
          RabbitMQ
        </span>
        <span class="infra-pill">LLM: {{ health?.llmMode || 'OFFLINE' }}</span>
        <span class="state-chip" :class="sessionState">STATE: {{ sessionState }}</span>
        <button class="btn btn-ghost-dark" @click="refreshHealth">健康检查</button>
      </div>
    </header>

    <main class="workspace">
      <ChatPanel
        v-model:user-role="userRole"
        :messages="messages"
        :streaming="streaming"
        :session-id="sessionId"
        @send="handleSend"
        @reset="handleResetSession"
      />

      <OpsPanel
        v-model:active-tab="activeTab"
        :approvals="approvals"
        :orders="orders"
        :tickets="tickets"
        :documents="documents"
        :eval-report="evalReport"
        :eval-loading="evalLoading"
        @refresh-all="refreshOpsData"
        @approval-decided="handleApprovalDecided"
        @run-eval="handleRunEval"
      />
    </main>
  </div>
</template>
