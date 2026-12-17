import { useEffect, useState } from 'react'
import { X, Play, Square, CheckCircle2, AlertTriangle, ShieldCheck, ExternalLink, Clock, Layers, RefreshCw } from 'lucide-react'
import { api, ExecutionDetail } from '../api'
import { STATUS_META, fmtTime } from '../formatters'

export function StatusBadge({ status }: { status: string }) {
  const m = STATUS_META[status] || {
    label: status,
    dot: 'bg-slate-400',
    pill: 'bg-slate-100 text-slate-600 border-slate-200',
  }
  return (
    <span className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${m.pill}`}>
      <span className={`h-1.5 w-1.5 rounded-full ${m.dot}`} />
      {m.label}
    </span>
  )
}

export function ReplayModal({
  taskId,
  onClose,
  onRefresh,
}: {
  taskId: string
  onClose: () => void
  onRefresh: () => void
}) {
  const [detail, setDetail] = useState<ExecutionDetail | null>(null)
  const [selectedStep, setSelectedStep] = useState<number>(0)
  const [inspectTab, setInspectTab] = useState<'obs' | 'decision'>('decision')
  const [loading, setLoading] = useState(true)
  const [err, setErr] = useState('')

  const load = async () => {
    setLoading(true)
    setErr('')
    try {
      const d = await api.getExecution(taskId)
      setDetail(d)
    } catch (e: any) {
      setErr(e.message || '加载失败')
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => {
    load()
  }, [taskId])

  const step = detail?.steps?.[selectedStep]
  const archivedItems = Array.isArray(detail?.output_result?.items) ? detail.output_result.items : null

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/45 p-5 backdrop-blur-sm">
      <div className="flex h-[88vh] w-full max-w-6xl flex-col overflow-hidden rounded-3xl border border-slate-200 bg-white shadow-2xl">
        {/* Header */}
        <div className="flex items-center justify-between border-b border-slate-100 bg-slate-50/70 px-6 py-4">
          <div className="flex items-center gap-3.5">
            <div className="flex h-10 w-10 items-center justify-center rounded-2xl bg-emerald-50 text-emerald-600 ring-1 ring-emerald-200/80">
              <Layers className="h-5 w-5" />
            </div>
            <div>
              <div className="flex items-center gap-2.5">
                <h3 className="text-base font-semibold text-slate-900">
                  {detail?.bounty_title || '执行步骤回放'}
                </h3>
                {detail && <StatusBadge status={detail.status} />}
              </div>
              <p className="mt-0.5 text-xs text-slate-500">
                任务号 <span className="font-mono text-slate-700">{taskId}</span> · 节点{' '}
                <span className="font-medium text-cyan-700">{detail?.assigned_device_id || '待分配'}</span> · 步数{' '}
                <span className="tabular-nums font-medium text-slate-700">
                  {detail?.step_count ?? 0}/{detail?.max_steps ?? 0}
                </span>{' '}
                · {fmtTime(detail?.created_at)}
              </p>
            </div>
          </div>

          <div className="flex items-center gap-2">
            {detail?.status === 'human_intervention' && (
              <button
                onClick={async () => {
                  await api.resumeExecution(taskId)
                  await load()
                  onRefresh()
                }}
                className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs"
              >
                <Play className="h-3.5 w-3.5" /> 人工介入完成 · 继续执行
              </button>
            )}
            {detail && ['queued', 'running', 'claimed'].includes(detail.status) && (
              <button
                onClick={async () => {
                  await api.cancelExecution(taskId)
                  await load()
                  onRefresh()
                }}
                className="flex items-center gap-1.5 rounded-xl bg-rose-500 px-3.5 py-2 text-xs font-semibold text-white hover:bg-rose-600"
              >
                <Square className="h-3.5 w-3.5" /> 远程急停
              </button>
            )}
            <button
              onClick={load}
              className="flex items-center gap-1.5 rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs font-medium text-slate-600 hover:bg-slate-50"
            >
              <RefreshCw className="h-3.5 w-3.5" /> 刷新
            </button>
            <button onClick={onClose} className="rounded-xl p-2 text-slate-400 hover:bg-slate-100 hover:text-slate-700">
              <X className="h-5 w-5" />
            </button>
          </div>
        </div>

        {loading && !detail ? (
          <div className="flex flex-1 items-center justify-center text-sm text-slate-400">正在加载执行时间轴...</div>
        ) : err ? (
          <div className="flex flex-1 items-center justify-center text-sm text-rose-500">{err}</div>
        ) : detail ? (
          <div className="grid flex-1 grid-cols-12 overflow-hidden bg-[#F8FAFC]">
            {/* Left: Step Timeline */}
            <div className="col-span-4 overflow-y-auto border-r border-slate-200/80 bg-white p-4">
              <div className="mb-3 flex items-center justify-between px-1">
                <span className="text-xs font-semibold text-slate-500">
                  执行步骤时间轴 ({detail.steps.length})
                </span>
              </div>
              {detail.steps.length === 0 ? (
                <div className="rounded-2xl border border-dashed border-slate-200 bg-slate-50/70 p-8 text-center text-xs text-slate-400">
                  尚未回传执行步骤，手机开始执行后将实时呈现在此处。
                </div>
              ) : (
                <div className="space-y-2">
                  {detail.steps.map((s, idx) => {
                    const active = idx === selectedStep
                    return (
                      <button
                        key={s.id}
                        onClick={() => setSelectedStep(idx)}
                        className={`w-full rounded-2xl border p-3.5 text-left transition ${
                          active
                            ? 'border-emerald-300 bg-emerald-50/60 shadow-sm'
                            : 'border-slate-100 bg-slate-50/60 hover:border-slate-200 hover:bg-white'
                        }`}
                      >
                        <div className="flex items-center justify-between">
                          <span className="text-xs font-semibold text-slate-900">
                            第 {s.step_no} 步 · {s.rpc_method}
                          </span>
                          <span className="flex items-center gap-1 font-mono text-[11px] text-slate-400 tabular-nums">
                            <Clock className="h-3 w-3" /> {s.latency_ms}ms
                          </span>
                        </div>
                        <div className="mt-2 flex flex-wrap items-center gap-1.5 text-[11px]">
                          <span className="rounded-md bg-cyan-50 px-2 py-0.5 font-medium text-cyan-700 ring-1 ring-cyan-200/70">
                            {s.executor_actual || s.executor_requested || 'auto'}
                          </span>
                          {s.fallback_reason && (
                            <span className="rounded-md bg-amber-50 px-2 py-0.5 font-medium text-amber-800 ring-1 ring-amber-200">
                              降级: {s.fallback_reason}
                            </span>
                          )}
                          {s.screenshot_ref && (
                            <span className="rounded-md bg-emerald-50 px-2 py-0.5 font-medium text-emerald-700 ring-1 ring-emerald-200/70">
                              含现场截图
                            </span>
                          )}
                        </div>
                        {s.analysis_decision?.reason && (
                          <p className="mt-2 line-clamp-2 text-xs leading-relaxed text-slate-600">
                            {s.analysis_decision.reason}
                          </p>
                        )}
                      </button>
                    )
                  })}
                </div>
              )}
            </div>

            {/* Center: Phone Bezel Visual Preview + Step Inspector */}
            <div className="col-span-4 overflow-y-auto border-r border-slate-200/80 p-5">
              <div className="mb-3 text-xs font-semibold text-slate-500">现场画面与决策细节</div>
              {step ? (
                <div className="space-y-4">
                  {step.screenshot_ref ? (
                    <div className="mx-auto w-fit rounded-[28px] border-[6px] border-slate-900 bg-slate-900 p-1 shadow-xl">
                      <img
                        src={step.screenshot_ref}
                        alt={`Step ${step.step_no}`}
                        className="max-h-[360px] rounded-[20px] object-contain"
                      />
                    </div>
                  ) : (
                    <div className="rounded-2xl border border-dashed border-slate-200 bg-white p-10 text-center text-xs text-slate-400">
                      该步骤走 L1/L2 语义直执行，无须截屏
                    </div>
                  )}

                  <div className="overflow-hidden rounded-2xl border border-slate-200 bg-white">
                    <div className="flex border-b border-slate-100 bg-slate-50/70 px-2 pt-2">
                      <button
                        onClick={() => setInspectTab('decision')}
                        className={`rounded-t-xl px-3.5 py-2 text-xs font-medium ${
                          inspectTab === 'decision'
                            ? 'bg-white text-emerald-700 shadow-sm'
                            : 'text-slate-500 hover:text-slate-700'
                        }`}
                      >
                        决策推理
                      </button>
                      <button
                        onClick={() => setInspectTab('obs')}
                        className={`rounded-t-xl px-3.5 py-2 text-xs font-medium ${
                          inspectTab === 'obs'
                            ? 'bg-white text-emerald-700 shadow-sm'
                            : 'text-slate-500 hover:text-slate-700'
                        }`}
                      >
                        UI 观测摘要
                      </button>
                    </div>
                    <pre className="max-h-60 overflow-auto p-3.5 font-mono text-[11px] leading-relaxed text-slate-700">
                      {JSON.stringify(
                        inspectTab === 'decision' ? step.analysis_decision : step.observation_summary,
                        null,
                        2,
                      )}
                    </pre>
                  </div>
                </div>
              ) : (
                <div className="rounded-2xl border border-dashed border-slate-200 bg-white p-8 text-center text-xs text-slate-400">
                  点击左侧任意步骤查看现场截图与动作决策
                </div>
              )}
            </div>

            {/* Right: Output Result & Attestation */}
            <div className="col-span-4 space-y-4 overflow-y-auto p-5">
              <div className="text-xs font-semibold text-slate-500">结构化成果与执行证明</div>

              {detail.error_message && (
                <div className="flex items-start gap-2.5 rounded-2xl border border-rose-200 bg-rose-50 p-3.5 text-xs text-rose-700">
                  <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-rose-500" />
                  <div>
                    <div className="font-semibold">{detail.error_code || '执行异常'}</div>
                    <div className="mt-0.5 leading-relaxed">{detail.error_message}</div>
                  </div>
                </div>
              )}

              {archivedItems && archivedItems.length > 0 && (
                <div className="space-y-2.5">
                  <div className="text-xs font-semibold text-emerald-700">
                    微信视频号归档卡片（{archivedItems.length} 条）
                  </div>
                  {archivedItems.map((it: any, i: number) => (
                    <div key={i} className="rounded-2xl border border-slate-200 bg-white p-3.5 text-xs shadow-xs">
                      <div className="flex items-start justify-between gap-2">
                        <div className="font-semibold text-slate-900">{it.title || '未命名视频号内容'}</div>
                        {it.agentwiki_ok ? (
                          <span className="shrink-0 rounded-full bg-emerald-50 px-2 py-0.5 text-[10px] font-medium text-emerald-700 ring-1 ring-emerald-200">
                            已入 AgentWiki
                          </span>
                        ) : (
                          <span className="shrink-0 rounded-full bg-amber-50 px-2 py-0.5 text-[10px] font-medium text-amber-800 ring-1 ring-amber-200">
                            {it.skipped_reason || it.error || '待处理'}
                          </span>
                        )}
                      </div>
                      {it.author && <div className="mt-1 text-slate-500">视频号作者：{it.author}</div>}
                      {it.video_url && (
                        <a
                          href={it.video_url}
                          target="_blank"
                          rel="noreferrer"
                          className="mt-2 inline-flex items-center gap-1 font-medium text-cyan-700 hover:underline"
                        >
                          打开原视频链接 <ExternalLink className="h-3 w-3" />
                        </a>
                      )}
                    </div>
                  ))}
                </div>
              )}

              <div className="overflow-hidden rounded-2xl border border-slate-200 bg-white">
                <div className="border-b border-slate-100 bg-slate-50/70 px-3.5 py-2 text-xs font-medium text-slate-600">
                  完整结构化结果 JSON
                </div>
                <pre className="max-h-60 overflow-auto p-3.5 font-mono text-[11px] leading-relaxed text-slate-700">
                  {JSON.stringify(detail.output_result || {}, null, 2)}
                </pre>
              </div>

              {detail.attestation_hash && (
                <div className="rounded-2xl border border-emerald-200/80 bg-emerald-50/50 p-3.5 text-xs">
                  <div className="flex items-center gap-1.5 font-semibold text-emerald-800">
                    <ShieldCheck className="h-4 w-4 text-emerald-600" /> 执行证明指纹 (Attestation)
                  </div>
                  <div className="mt-1 break-all font-mono text-[11px] text-emerald-700/80">{detail.attestation_hash}</div>
                </div>
              )}

              {detail.submission && (
                <div className="space-y-1.5 rounded-2xl border border-cyan-200/80 bg-cyan-50/60 p-3.5 text-xs text-slate-700">
                  <div className="flex items-center gap-1.5 font-semibold text-cyan-900">
                    <CheckCircle2 className="h-4 w-4 text-cyan-600" /> 用户反馈与验真记录
                  </div>
                  <div>自动验真评分：<strong className="tabular-nums">{detail.submission.auto_verify_score}</strong> / 100</div>
                  <div>审核结论：{STATUS_META[detail.submission.review_status]?.label || detail.submission.review_status}</div>
                  {detail.submission.worker_note && <div>备注：{detail.submission.worker_note}</div>}
                </div>
              )}
            </div>
          </div>
        ) : null}
      </div>
    </div>
  )
}
