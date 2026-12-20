import { useEffect, useRef, useState } from 'react'
import { ShieldAlert, ShieldCheck, Smartphone, Unplug } from 'lucide-react'
import { api, WeChatManagedDeviceAssignmentStatus } from '../api'

export function WeChatDeviceAssignmentCard({
  subscriptionId,
  status,
  configKey = '',
  hasUnsavedConfig = false,
  savedTargetSummary = '',
  onUpdated,
  notify,
  compact = false,
}: {
  subscriptionId: string
  status: WeChatManagedDeviceAssignmentStatus | null
  configKey?: string
  hasUnsavedConfig?: boolean
  savedTargetSummary?: string
  onUpdated: (next: WeChatManagedDeviceAssignmentStatus) => void
  notify: (msg: string) => void
  compact?: boolean
}) {
  const [confirmPrimaryOnly, setConfirmPrimaryOnly] = useState(false)
  const [busy, setBusy] = useState(false)

  const scopedStatus = status && status.subscription_id === subscriptionId ? status : null
  const enabled = Boolean(scopedStatus?.enabled)
  const eligible = Boolean(scopedStatus?.eligible)
  const missingFields = scopedStatus?.missing_fields || []
  const assignment = scopedStatus?.assignment || null
  const notice =
    scopedStatus?.sync_notice ||
    '只把当前客服微信的资料同步给绑定手机，不共享个人账号或登录凭据。'

  const latestSubIdRef = useRef(subscriptionId)
  const latestConfigKeyRef = useRef(configKey)
  const latestHasUnsavedRef = useRef(hasUnsavedConfig)
  const actionSeqRef = useRef(0)
  const mountedRef = useRef(true)
  latestSubIdRef.current = subscriptionId
  latestConfigKeyRef.current = configKey
  latestHasUnsavedRef.current = hasUnsavedConfig

  const confirmationResetKey = [
    subscriptionId,
    configKey,
    hasUnsavedConfig ? '1' : '0',
    scopedStatus ? '1' : '0',
    enabled ? '1' : '0',
    eligible ? '1' : '0',
    assignment?.device_id || '',
    assignment?.wechat_id || '',
    assignment?.wechat_account_name || '',
    String(assignment?.binding_version || 0),
  ].join('|')

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      actionSeqRef.current += 1
    }
  }, [])

  useEffect(() => {
    actionSeqRef.current += 1
    setConfirmPrimaryOnly(false)
    setBusy(false)
  }, [subscriptionId])

  useEffect(() => {
    setConfirmPrimaryOnly(false)
  }, [confirmationResetKey])

  const handleEnable = async () => {
    if (!subscriptionId || !scopedStatus || !confirmPrimaryOnly || !eligible || hasUnsavedConfig) return
    const reqSeq = ++actionSeqRef.current
    const reqSubId = subscriptionId
    const reqConfigKey = configKey
    setBusy(true)
    try {
      const next = await api.enableManagedDeviceAssignment(reqSubId, true)
      if (!mountedRef.current || actionSeqRef.current !== reqSeq || latestSubIdRef.current !== reqSubId) {
        return
      }
      if (next.subscription_id !== reqSubId) {
        return
      }
      setConfirmPrimaryOnly(false)
      onUpdated(next)
      if (latestConfigKeyRef.current !== reqConfigKey || latestHasUnsavedRef.current) {
        notify('账号或配置已变化，请核对后重新确认')
        return
      }
      notify('已允许同步到这台手机，请在灵指 App 查看是否已收到')
    } catch (e: any) {
      if (!mountedRef.current || actionSeqRef.current !== reqSeq || latestSubIdRef.current !== reqSubId) {
        return
      }
      setConfirmPrimaryOnly(false)
      notify(e.message || '开启同步失败')
    } finally {
      if (mountedRef.current && actionSeqRef.current === reqSeq && latestSubIdRef.current === reqSubId) {
        setBusy(false)
      }
    }
  }

  const handleDisable = async () => {
    if (!subscriptionId || !scopedStatus) return
    const reqSeq = ++actionSeqRef.current
    const reqSubId = subscriptionId
    setBusy(true)
    try {
      const next = await api.disableManagedDeviceAssignment(reqSubId)
      if (!mountedRef.current || actionSeqRef.current !== reqSeq || latestSubIdRef.current !== reqSubId) {
        return
      }
      if (next.subscription_id !== reqSubId) {
        return
      }
      setConfirmPrimaryOnly(false)
      onUpdated(next)
      notify('已停止同步到这台手机')
    } catch (e: any) {
      if (!mountedRef.current || actionSeqRef.current !== reqSeq || latestSubIdRef.current !== reqSubId) {
        return
      }
      notify(e.message || '停止同步失败')
    } finally {
      if (mountedRef.current && actionSeqRef.current === reqSeq && latestSubIdRef.current === reqSubId) {
        setBusy(false)
      }
    }
  }

  return (
    <div
      className={
        compact
          ? 'space-y-3 rounded-2xl border border-slate-200/90 bg-slate-50/70 p-4'
          : 'tl-card space-y-3.5 rounded-3xl p-5'
      }
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <Smartphone className="h-4 w-4 text-emerald-600" />
            <span className="text-sm font-bold text-slate-900">手机主微信同步</span>
            <span
              className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${
                !scopedStatus
                  ? 'bg-slate-100 text-slate-500'
                  : enabled
                  ? 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200'
                  : assignment?.disabled_reason && assignment.disabled_reason !== 'admin_disabled'
                  ? 'bg-amber-50 text-amber-700 ring-1 ring-amber-200'
                  : 'bg-slate-100 text-slate-600'
              }`}
            >
              {!scopedStatus
                ? '读取中...'
                : enabled
                ? '已允许同步'
                : assignment?.disabled_reason && assignment.disabled_reason !== 'admin_disabled'
                ? '已自动失效'
                : '未开启'}
            </span>
          </div>
          <p className="text-xs leading-relaxed text-slate-600">{notice}</p>
        </div>

        {scopedStatus && enabled && (
          <button
            type="button"
            disabled={busy}
            onClick={handleDisable}
            className="tl-btn-danger flex shrink-0 items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs disabled:opacity-50"
          >
            <Unplug className="h-3.5 w-3.5" />
            {busy ? '停止中...' : '停止同步'}
          </button>
        )}
      </div>

      {!scopedStatus ? (
        <div className="rounded-2xl border border-slate-200 bg-white px-3.5 py-2.5 text-xs text-slate-500">
          正在核对当前实例同步状态...
        </div>
      ) : (
        <>
          {hasUnsavedConfig && (
            <div className="flex items-start gap-2 rounded-2xl border border-amber-200 bg-amber-50/80 px-3.5 py-2.5 text-xs text-amber-900">
              <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" />
              <div>
                <div className="font-semibold">请先保存客服配置</div>
                {savedTargetSummary && (
                  <div className="mt-0.5 text-[11px] leading-relaxed">{savedTargetSummary}</div>
                )}
              </div>
            </div>
          )}

          {enabled ? (
            <div className="flex items-center gap-2 rounded-2xl border border-emerald-200 bg-emerald-50/70 px-3.5 py-2.5 text-xs font-medium text-emerald-950">
              <ShieldCheck className="h-4 w-4 shrink-0 text-emerald-600" />
              <span>请在灵指 App 查看是否已收到，并核实主微信。</span>
            </div>
          ) : (
            <div className="space-y-3">
              {!eligible && missingFields.length > 0 && (
                <div className="flex items-start gap-2 rounded-2xl border border-amber-200 bg-amber-50/80 px-3.5 py-2.5 text-xs text-amber-900">
                  <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" />
                  <div>
                    <div className="font-semibold">当前不可同步到这台手机</div>
                    <div className="mt-0.5 text-[11px] leading-relaxed">{missingFields.join('；')}</div>
                  </div>
                </div>
              )}

              {eligible && (
                <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-slate-200 bg-white p-3.5">
                  <label
                    className={`flex items-center gap-2.5 text-xs ${
                      hasUnsavedConfig ? 'cursor-not-allowed text-slate-400' : 'cursor-pointer text-slate-700'
                    }`}
                  >
                    <input
                      type="checkbox"
                      checked={hasUnsavedConfig ? false : confirmPrimaryOnly}
                      disabled={busy || hasUnsavedConfig}
                      onChange={(e) => setConfirmPrimaryOnly(e.target.checked)}
                      className="h-4 w-4 rounded border-slate-300 text-emerald-600 focus:ring-emerald-500 disabled:opacity-50"
                    />
                    <span>我确认这是接待客户的主微信</span>
                  </label>
                  <button
                    type="button"
                    disabled={busy || hasUnsavedConfig || !confirmPrimaryOnly}
                    onClick={handleEnable}
                    className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs disabled:opacity-45"
                  >
                    <Smartphone className="h-3.5 w-3.5" />
                    {busy ? '同步中...' : '同步到这台手机'}
                  </button>
                </div>
              )}
            </div>
          )}
        </>
      )}
    </div>
  )
}
