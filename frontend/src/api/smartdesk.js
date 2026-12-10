const API_BASE = '/api'

async function requestJson(path, options = {}) {
  const res = await fetch(`${API_BASE}${path}`, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options
  })
  const data = await res.json().catch(() => null)
  if (!res.ok || !data || data.code !== 0) {
    throw new Error(data?.message || `HTTP ${res.status}`)
  }
  return data.data
}

export const api = {
  getHealth: () => requestJson('/health'),
  getSession: (sessionId) => requestJson(`/chat/sessions/${encodeURIComponent(sessionId)}`),
  getSessionTraces: (sessionId) => requestJson(`/chat/sessions/${encodeURIComponent(sessionId)}/traces`),

  listApprovals: (status = '') =>
    requestJson(`/approvals${status ? `?status=${encodeURIComponent(status)}` : ''}`),
  decideApproval: (approvalId, payload) =>
    requestJson(`/approvals/${encodeURIComponent(approvalId)}/decide`, {
      method: 'POST',
      body: JSON.stringify(payload)
    }),

  listOrders: () => requestJson('/biz/orders'),
  listTickets: () => requestJson('/biz/tickets'),

  listDocuments: () => requestJson('/kb/documents'),
  uploadDocument: (payload, forceFail = false) =>
    requestJson(`/kb/documents?forceFail=${forceFail}`, {
      method: 'POST',
      body: JSON.stringify(payload)
    }),
  runRagEval: () => requestJson('/kb/eval/seed-and-run', { method: 'POST' }),

  /**
   * 并发幂等一键演示：浏览器同时发起 N 个相同审批请求，实时展示 Redisson + PG 原子 CAS 防重结果
   */
  async runConcurrentApprovalTest(approvalId, concurrency = 10) {
    const tasks = Array.from({ length: concurrency }, (_, idx) =>
      this.decideApproval(approvalId, {
        decision: 'APPROVE',
        reviewerId: `supervisor_concurrent_${idx + 1}`,
        comment: `演示台 ${concurrency} 并发幂等防重测试`
      })
    )
    const results = await Promise.all(tasks)
    const executedNow = results.filter((r) => r.executedNow).length
    const duplicates = results.filter((r) => r.idempotentDuplicate).length
    return { concurrency, executedNow, duplicates, results }
  }
}

/**
 * 标准 POST SSE 流式对话解析器（完整处理分片粘包/拆包）
 */
export async function streamChat(payload, handlers = {}) {
  const res = await fetch(`${API_BASE}/chat/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
  if (!res.ok || !res.body) {
    throw new Error(`流式对话请求失败: HTTP ${res.status}`)
  }

  const reader = res.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  const dispatchFrame = (rawFrame) => {
    const lines = rawFrame.split(/\r?\n/)
    let eventName = 'message'
    const dataLines = []
    for (const line of lines) {
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim()
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trim())
      }
    }
    if (!dataLines.length) return
    const rawData = dataLines.join('\n')
    let parsed = rawData
    try {
      parsed = JSON.parse(rawData)
    } catch {
      // keep raw string
    }

    if (eventName === 'session') handlers.onSession?.(parsed)
    else if (eventName === 'trace') handlers.onTrace?.(parsed)
    else if (eventName === 'token') handlers.onToken?.(parsed?.content ?? '')
    else if (eventName === 'approval_required') handlers.onApprovalRequired?.(parsed)
    else if (eventName === 'done') handlers.onDone?.(parsed)
    else if (eventName === 'error') handlers.onError?.(parsed?.message || 'Unknown error')
  }

  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    const frames = buffer.split(/\r?\n\r?\n/)
    buffer = frames.pop() || ''
    for (const frame of frames) {
      if (frame.trim()) dispatchFrame(frame)
    }
  }
  if (buffer.trim()) {
    dispatchFrame(buffer)
  }
}

/**
 * 订阅会话级断点续跑推送（右侧人工审批后，左侧自动收到 approval_resolved 事件）
 */
export function subscribeSessionEvents(sessionId, onApprovalResolved) {
  const es = new EventSource(`${API_BASE}/chat/sessions/${encodeURIComponent(sessionId)}/events`)
  es.addEventListener('approval_resolved', (evt) => {
    try {
      const data = JSON.parse(evt.data)
      onApprovalResolved?.(data)
    } catch {
      // ignore malformed
    }
  })
  return es
}
