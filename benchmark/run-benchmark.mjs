/**
 * SmartDesk 四维度高并发压测 & RAG 质量评测自动化脚本 (Node.js 20+ 原生零依赖)
 * 用法: node benchmark/run-benchmark.mjs [BASE_URL]
 */

import { writeFileSync } from 'node:fs'
import { performance } from 'node:perf_hooks'

const BASE_URL = process.argv[2] || 'http://localhost:8080'

function percentile(sortedArr, p) {
  if (!sortedArr.length) return 0
  const idx = Math.min(sortedArr.length - 1, Math.max(0, Math.ceil((p / 100) * sortedArr.length) - 1))
  return Number(sortedArr[idx].toFixed(2))
}

function summarizeLatencies(latenciesMs, durationSec, okCount, totalCount) {
  const sorted = [...latenciesMs].sort((a, b) => a - b)
  const avg = sorted.length ? sorted.reduce((s, v) => s + v, 0) / sorted.length : 0
  return {
    totalRequests: totalCount,
    successCount: okCount,
    successRate: Number(((okCount / Math.max(1, totalCount)) * 100).toFixed(2)),
    durationSec: Number(durationSec.toFixed(2)),
    qps: Number((okCount / Math.max(0.001, durationSec)).toFixed(2)),
    avgMs: Number(avg.toFixed(2)),
    p50Ms: percentile(sorted, 50),
    p95Ms: percentile(sorted, 95),
    p99Ms: percentile(sorted, 99)
  }
}

async function postJson(path, body) {
  const res = await fetch(`${BASE_URL}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  })
  const data = await res.json().catch(() => null)
  if (!res.ok || !data || data.code !== 0) {
    throw new Error(`HTTP ${res.status}: ${data?.message || 'unknown'}`)
  }
  return data.data
}

async function getJson(path) {
  const res = await fetch(`${BASE_URL}${path}`)
  const data = await res.json().catch(() => null)
  if (!res.ok || !data || data.code !== 0) {
    throw new Error(`HTTP ${res.status}: ${data?.message || 'unknown'}`)
  }
  return data.data
}

async function runPool(totalTasks, concurrency, taskFn) {
  let cursor = 0
  const workers = Array.from({ length: concurrency }, async () => {
    while (true) {
      const idx = cursor++
      if (idx >= totalTasks) break
      await taskFn(idx)
    }
  })
  await Promise.all(workers)
}

async function bench1HybridRag() {
  console.log('\n[Bench 1] ACL 混合检索 RAG (HYBRID_RRF) 并发压测 (25 并发 / 500 请求)...')
  const queries = [
    { userRole: 'PUBLIC', query: '商品签收几天内支持七天无理由退货 SKU-902' },
    { userRole: 'CUSTOMER', query: 'VIP3 会员极速退款金额上限和运费险标准是多少' },
    { userRole: 'INTERNAL_AGENT', query: '超过500元大额退款审批红线与 COMP-72H 补偿码' },
    { userRole: 'ADMIN', query: '恶意退货黑名单 RISK-BLACKLIST 和 FRAUD-DEV3 阈值' }
  ]
  const total = 500
  const concurrency = 25
  const latencies = []
  let ok = 0

  const t0 = performance.now()
  await runPool(total, concurrency, async (idx) => {
    const q = queries[idx % queries.length]
    const s = performance.now()
    try {
      const res = await postJson('/api/kb/search', { ...q, mode: 'HYBRID_RRF', topK: 5 })
      if (res && Array.isArray(res.hits)) {
        ok++
        latencies.push(performance.now() - s)
      }
    } catch {
      // counted as failed
    }
  })
  const sec = (performance.now() - t0) / 1000
  const stats = { concurrency, ...summarizeLatencies(latencies, sec, ok, total) }
  console.log('  Result:', JSON.stringify(stats))
  return stats
}

async function bench2ConcurrentApprovalIdempotency() {
  console.log('\n[Bench 2] 高危退款审批 100 并发瞬时冲击幂等防重压测...')
  const sessionId = `sess_bench_idem_${Date.now()}`
  // 1) 通过 SSE 发起高危退款挂起
  const res = await fetch(`${BASE_URL}/api/chat/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      sessionId,
      userRole: 'CUSTOMER',
      message: '帮我给订单 ORD-20261201-001 申请退款，并发幂等压测场景'
    })
  })
  const rawSse = await res.text()
  const match = rawSse.match(/"approvalId":"(apr_[a-zA-Z0-9]+)"/)
  if (!match) {
    throw new Error('Failed to create pending approval for idempotency benchmark')
  }
  const approvalId = match[1]

  // 2) 100 并发同一瞬间请求审批
  const concurrency = 100
  const latencies = []
  let executedNow = 0
  let idempotentDuplicates = 0
  let errors = 0

  const t0 = performance.now()
  await Promise.all(
    Array.from({ length: concurrency }, async (_, i) => {
      const s = performance.now()
      try {
        const d = await postJson(`/api/approvals/${approvalId}/decide`, {
          decision: 'APPROVE',
          reviewerId: `bench_sup_${i + 1}`,
          comment: '100并发幂等压测'
        })
        latencies.push(performance.now() - s)
        if (d.executedNow) executedNow++
        if (d.idempotentDuplicate) idempotentDuplicates++
      } catch {
        errors++
      }
    })
  )
  const sec = (performance.now() - t0) / 1000

  const tickets = await getJson('/api/biz/tickets')
  const createdTickets = tickets.filter((t) => t.sessionId === sessionId).length

  const stats = {
    sessionId,
    approvalId,
    concurrency,
    executedNow,
    idempotentDuplicates,
    errors,
    actualDbRefundTickets: createdTickets,
    zeroDoubleSpendPassed: executedNow === 1 && idempotentDuplicates === concurrency - 1 && createdTickets === 1,
    ...summarizeLatencies(latencies, sec, executedNow + idempotentDuplicates, concurrency)
  }
  console.log('  Result:', JSON.stringify(stats))
  return stats
}

async function bench3RabbitMqAsyncIngest() {
  console.log('\n[Bench 3] RabbitMQ 异步文档切片入库削峰与吞吐压测 (30 篇多章节文档)...')
  const docCount = 30
  const submitLatencies = []
  const docIds = []
  const sampleMd = `# 压测政策章节一\n七天无理由退货规则与定制型号 SKU-902 说明，保持包装完整配件齐全。\n\n# 压测政策章节二\nVIP3 会员 300 元以内支持免审极速退款，发货前可免费修改一次收货地址。\n\n# 压测政策章节三\n机械键盘与便携显示器提供 365 天只换不修质保，物流破损请在 48 小时内举证。`

  const submitStart = performance.now()
  await runPool(docCount, 10, async (i) => {
    const s = performance.now()
    const doc = await postJson('/api/kb/documents', {
      title: `BENCH_DOC_${Date.now()}_${i}`,
      visibilityRole: 'PUBLIC',
      content: sampleMd
    })
    submitLatencies.push(performance.now() - s)
    docIds.push(doc.id)
  })
  const submitSec = (performance.now() - submitStart) / 1000

  // 轮询等待 RabbitMQ 消费者全部入库 READY
  let readyCount = 0
  let totalChunks = 0
  const deadline = performance.now() + 30_000
  while (performance.now() < deadline) {
    const allDocs = await getJson('/api/kb/documents')
    const subset = allDocs.filter((d) => docIds.includes(d.id))
    readyCount = subset.filter((d) => d.parseStatus === 'READY').length
    totalChunks = subset.reduce((s, d) => s + (d.chunkCount || 0), 0)
    if (readyCount === docCount) break
    await new Promise((r) => setTimeout(r, 250))
  }
  const e2eSec = (performance.now() - submitStart) / 1000

  const stats = {
    docCount,
    readyCount,
    totalChunks,
    docIds,
    apiSubmitStats: summarizeLatencies(submitLatencies, submitSec, docIds.length, docCount),
    e2eConsumeSec: Number(e2eSec.toFixed(2)),
    docsPerSec: Number((readyCount / Math.max(0.01, e2eSec)).toFixed(2)),
    chunksPerSec: Number((totalChunks / Math.max(0.01, e2eSec)).toFixed(2))
  }
  console.log('  Result:', JSON.stringify({ ...stats, docIds: `[${docIds.length} ids]` }))
  return stats
}

async function bench4SseConcurrency() {
  console.log('\n[Bench 4] SSE 流式对话并发承载压测 (30 并发 / Mock-LLM)...')
  const concurrency = 30
  const prompts = [
    '帮我查一下订单 ORD-20261205-002 的状态',
    '我手机号是13812345678，请问退货运费险最高赔付多少钱？',
    '电子发票抬头开错了怎么重开？'
  ]
  const ttfts = []
  const totals = []
  const sessions = []
  let ok = 0

  const t0 = performance.now()
  await Promise.all(
    Array.from({ length: concurrency }, async (_, i) => {
      const sid = `sess_bench_sse_${Date.now()}_${i}`
      sessions.push(sid)
      const s = performance.now()
      let firstTokenAt = -1
      try {
        const res = await fetch(`${BASE_URL}/api/chat/stream`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            sessionId: sid,
            userRole: 'CUSTOMER',
            message: prompts[i % prompts.length]
          })
        })
        if (!res.ok || !res.body) return
        const reader = res.body.getReader()
        const decoder = new TextDecoder()
        let sawDone = false
        while (true) {
          const { done, value } = await reader.read()
          if (done) break
          const chunk = decoder.decode(value, { stream: true })
          if (firstTokenAt < 0 && chunk.includes('event:token')) {
            firstTokenAt = performance.now() - s
          }
          if (chunk.includes('event:done')) {
            sawDone = true
          }
        }
        if (sawDone) {
          ok++
          totals.push(performance.now() - s)
          if (firstTokenAt > 0) ttfts.push(firstTokenAt)
        }
      } catch {
        // failed
      }
    })
  )
  const sec = (performance.now() - t0) / 1000
  const sortedTtft = [...ttfts].sort((a, b) => a - b)
  const avgTtft = sortedTtft.length ? sortedTtft.reduce((a, b) => a + b, 0) / sortedTtft.length : 0

  const stats = {
    concurrency,
    sessions,
    ttftAvgMs: Number(avgTtft.toFixed(2)),
    ttftP95Ms: percentile(sortedTtft, 95),
    ...summarizeLatencies(totals, sec, ok, concurrency)
  }
  console.log('  Result:', JSON.stringify({ ...stats, sessions: `[${sessions.length} sessions]` }))
  return stats
}

async function main() {
  console.log(`=== SmartDesk Benchmark Suite targeting ${BASE_URL} ===`)
  const health = await getJson('/api/health')
  console.log('Health:', health.overallStatus, '| LLM Mode:', health.llmMode)

  const ragEval = await postJson('/api/kb/eval/seed-and-run', {})
  console.log(
    `[Eval] HYBRID_RRF Recall@5=${(ragEval.retrievalComparison.HYBRID_RRF.recallAt5 * 100).toFixed(2)}% ` +
      `MRR=${(ragEval.retrievalComparison.HYBRID_RRF.mrr * 100).toFixed(2)}% ` +
      `ACL BlockRate=${(ragEval.aclBlockRate * 100).toFixed(2)}%`
  )

  const b1 = await bench1HybridRag()
  const b2 = await bench2ConcurrentApprovalIdempotency()
  const b3 = await bench3RabbitMqAsyncIngest()
  const b4 = await bench4SseConcurrency()

  const summary = {
    executedAt: new Date().toISOString(),
    llmMode: health.llmMode,
    pgvectorVersion: health.components?.postgres?.pgvectorVersion,
    ragEval,
    bench1HybridRag: b1,
    bench2ApprovalIdempotency: b2,
    bench3RabbitMqIngest: b3,
    bench4SseConcurrency: b4
  }

  writeFileSync('benchmark/latest-result.json', JSON.stringify(summary, null, 2), 'utf-8')
  console.log('\nSaved full benchmark data to benchmark/latest-result.json')
}

main().catch((err) => {
  console.error('Benchmark failed:', err)
  process.exit(1)
})
