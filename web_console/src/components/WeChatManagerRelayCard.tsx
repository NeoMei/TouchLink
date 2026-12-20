import { forwardRef, useEffect, useRef, useState } from 'react'
import { CheckCircle2, PauseCircle, PlayCircle, ShieldAlert, UserCheck } from 'lucide-react'
import {
  api,
  OperatorRelayConfigResponse,
  OperatorRelayLatestPairingResponse,
  OperatorRelayPairing,
} from '../api'

function formatManagerError(raw: string): string {
  const msg = (raw || '').trim()
  if (!msg) return '操作未完成，请稍后重试'
  const upper = msg.toUpperCase()
  if (upper.includes('OPERATOR_RELAY_DISABLED')) return '请先开启客户经理功能后再操作'
  if (upper.includes('PAIRING_EXPIRED')) return '本次配对已过期，请在工作台重新发起'
  if (upper.includes('PAIRING_INVALIDATED') || upper.includes('RELAY_BINDING_MISMATCH') || upper.includes('BINDING_VERSION_CHANGED')) {
    return '客服或经理配置已变更，旧配对已失效，请在工作台重新发起'
  }
  if (upper.includes('PAIRING_NOT_VERIFIED') || upper.includes('PAIRING_NOT_DEVICE_VERIFIED')) {
    return '尚未在客服手机上完成客户经理微信核验'
  }
  if (upper.includes('TEST_NOTICE_REQUIRED')) return '请先在工作台发送测试提醒，收到后再确认'
  if (upper.includes('TEST_NOTICE_FAILED')) return '测试提醒未发送成功，请重发测试提醒并确认收到后再试'
  if (upper.includes('TEST_NOTICE_NOT_CONFIRMED')) return '请确认客户经理已实际收到测试提醒'
  if (upper.includes('SUBSCRIPTION_INACTIVE')) return '当前客服服务未生效或已过期'
  if (upper.includes('DEVICE_UNBOUND') || upper.includes('DEVICE_OFFLINE')) return '请先确保客服手机已绑定并保持在线'
  if (upper.includes('USER_INACTIVE')) return '当前登录账号状态异常，暂不可操作'
  return msg.replace(/^[A-Z0-9_]+:\s*/, '')
}

function isPairingExpired(pairing: OperatorRelayPairing | null): boolean {
  if (!pairing) return false
  if (pairing.status === 'expired') return true
  if (!pairing.expires_at) return false
  const ts = Date.parse(pairing.expires_at)
  return Number.isFinite(ts) && ts < Date.now()
}

export const WeChatManagerRelayCard = forwardRef<
  HTMLDivElement,
  {
    subscriptionId: string
    customerServiceName: string
    isOwnedInstance: boolean
    requestedSubId: string
    targetError: string
    configData: OperatorRelayConfigResponse | null
    latestPairingData: OperatorRelayLatestPairingResponse | null
    loading: boolean
    highlighted: boolean
    onUpdated: () => void
    notify: (msg: string) => void
  }
>(function WeChatManagerRelayCard(
  {
    subscriptionId,
    customerServiceName,
    isOwnedInstance,
    requestedSubId,
    targetError,
    configData,
    latestPairingData,
    loading,
    highlighted,
    onUpdated,
    notify,
  },
  ref,
) {
  const [busy, setBusy] = useState(false)
  const [errText, setErrText] = useState('')
  const latestSubIdRef = useRef(subscriptionId)
  const actionSeqRef = useRef(0)
  latestSubIdRef.current = subscriptionId

  useEffect(() => {
    actionSeqRef.current += 1
    setBusy(false)
    setErrText('')
  }, [subscriptionId, requestedSubId])

  const scopedConfig = configData && configData.subscription_id === subscriptionId ? configData : null
  const scopedPairingResp =
    latestPairingData && latestPairingData.subscription_id === subscriptionId ? latestPairingData : null
  const rawPairing = scopedPairingResp ? scopedPairingResp.pairing : scopedConfig?.latest_pairing || null
  const scopedPairing = rawPairing && rawPairing.subscription_id === subscriptionId ? rawPairing : null

  const targetMismatch = Boolean(requestedSubId && requestedSubId !== subscriptionId)
  const dataMismatch = Boolean(
    !subscriptionId ||
      !isOwnedInstance ||
      !scopedConfig ||
      !scopedPairingResp ||
      (rawPairing && rawPairing.subscription_id !== subscriptionId),
  )
  const actionsDisabled = Boolean(loading || busy || targetError || targetMismatch || dataMismatch)

  const relayCfg = scopedConfig?.operator_relay || null
  const enabled = Boolean(relayCfg?.enabled)
  const verifiedBound = Boolean(
    relayCfg &&
      relayCfg.binding_state === 'bound' &&
      (relayCfg.operator_display_name || relayCfg.operator_wechat_id) &&
      (relayCfg.identity_confidence === 'verified_device' || relayCfg.identity_confidence === 'simulated'),
  )
  const verifiedManagerLabel = verifiedBound
    ? relayCfg?.operator_display_name &&
      relayCfg?.operator_wechat_id &&
      relayCfg.operator_display_name !== relayCfg.operator_wechat_id
      ? `${relayCfg.operator_display_name}（${relayCfg.operator_wechat_id}）`
      : relayCfg?.operator_display_name || relayCfg?.operator_wechat_id || '已核实客户经理'
    : '暂未绑定已核实客户经理'

  const pairingExpired = isPairingExpired(scopedPairing)
  const noticeReady = Boolean(
    scopedPairing &&
      scopedPairing.status === 'device_verified' &&
      !pairingExpired &&
      scopedPairing.test_notice_id &&
      (scopedPairing.test_notice_status === 'ui_displayed' || scopedPairing.test_notice_status === 'unknown'),
  )
  const canConfirmPairing = Boolean(!actionsDisabled && enabled && noticeReady && scopedPairing?.id)

  const candidateManagerLabel = scopedPairing
    ? scopedPairing.observed_sender_name &&
      scopedPairing.observed_sender_wechat_id &&
      scopedPairing.observed_sender_name !== scopedPairing.observed_sender_wechat_id
      ? `${scopedPairing.observed_sender_name}（${scopedPairing.observed_sender_wechat_id}）`
      : scopedPairing.observed_sender_name ||
        scopedPairing.observed_sender_wechat_id ||
        scopedPairing.expected_operator_display_name ||
        '待确认客户经理'
    : ''

  const handleToggleEnabled = async () => {
    if (actionsDisabled || !scopedConfig) return
    const reqSeq = ++actionSeqRef.current
    const targetSub = subscriptionId
    const nextEnabled = !enabled
    setBusy(true)
    setErrText('')
    try {
      const res = await api.updateOperatorRelayConfig({
        subscription_id: targetSub,
        enabled: nextEnabled,
      })
      if (actionSeqRef.current !== reqSeq || latestSubIdRef.current !== targetSub) return
      if (res.subscription_id !== targetSub) {
        setErrText('返回的客服实例不匹配，已取消本次更新')
        return
      }
      notify(nextEnabled ? '已开启客户经理功能' : '已暂停客户经理功能')
      onUpdated()
    } catch (e: any) {
      if (actionSeqRef.current !== reqSeq || latestSubIdRef.current !== targetSub) return
      const msg = formatManagerError(e?.message || '')
      setErrText(msg)
      notify(msg)
    } finally {
      if (actionSeqRef.current === reqSeq && latestSubIdRef.current === targetSub) {
        setBusy(false)
      }
    }
  }

  const handleConfirmPairing = async () => {
    if (!canConfirmPairing || !scopedPairing) return
    const reqSeq = ++actionSeqRef.current
    const targetSub = subscriptionId
    const pairingId = scopedPairing.id
    setBusy(true)
    setErrText('')
    try {
      const res = await api.confirmOperatorPairing(pairingId, {
        subscription_id: targetSub,
        admin_confirmed_receipt: true,
      })
      if (actionSeqRef.current !== reqSeq || latestSubIdRef.current !== targetSub) return
      if (res.subscription_id !== targetSub) {
        setErrText('返回的客服实例不匹配，请刷新后重试')
        return
      }
      const boundName =
        res.operator_relay?.operator_display_name || res.operator_relay?.operator_wechat_id || '客户经理'
      notify(`已确认「${boundName}」收到测试提醒并生效`)
      onUpdated()
    } catch (e: any) {
      if (actionSeqRef.current !== reqSeq || latestSubIdRef.current !== targetSub) return
      const msg = formatManagerError(e?.message || '')
      setErrText(msg)
      notify(msg)
      onUpdated()
    } finally {
      if (actionSeqRef.current === reqSeq && latestSubIdRef.current === targetSub) {
        setBusy(false)
      }
    }
  }

  let pairingStatusMessage = ''
  if (scopedPairing && scopedPairing.status !== 'confirmed') {
    if (pairingExpired) {
      pairingStatusMessage = '本次配对已过期，请在工作台重新发起配对。'
    } else if (scopedPairing.status === 'invalidated') {
      pairingStatusMessage = '本次配对已失效，请在工作台重新发起配对。'
    } else if (scopedPairing.status === 'pending') {
      pairingStatusMessage = `工作台已发起配对${scopedPairing.pairing_code_masked ? `（${scopedPairing.pairing_code_masked}）` : ''}，请先在客服手机上核验客户经理微信号。`
    } else if (scopedPairing.status === 'blocked_unverified') {
      pairingStatusMessage = '客户经理微信号暂未通过核验，请在工作台重新核验后再试。'
    } else if (scopedPairing.status === 'device_verified') {
      if (scopedPairing.test_notice_status === 'failed') {
        pairingStatusMessage = '测试提醒发送失败，请先在工作台重发测试提醒并确认收到。'
      } else if (!scopedPairing.test_notice_id || !scopedPairing.test_notice_status || scopedPairing.test_notice_status === 'none') {
        pairingStatusMessage = '已核实客户经理微信号，请先在工作台发送测试提醒，收到后再点击确认。'
      } else if (noticeReady) {
        pairingStatusMessage = '已发送测试提醒，请核实客户经理微信确已收到后，点击右侧确认。'
      }
    }
  }

  return (
    <div
      ref={ref}
      id="wechat-cs-manager-card"
      className={`tl-card rounded-2xl px-4 py-3.5 transition ${
        highlighted ? 'ring-2 ring-emerald-400/70' : ''
      }`}
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex min-w-0 flex-wrap items-center gap-2">
          <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200/80">
            <UserCheck className="h-4 w-4" />
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-sm font-bold text-slate-900">客户经理</span>
            <span className="rounded-full bg-slate-100 px-2.5 py-0.5 text-[11px] font-medium text-slate-700">
              当前客服：{customerServiceName || '未命名客服'}
            </span>
            <span
              className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${
                targetError || targetMismatch
                  ? 'bg-rose-50 text-rose-700 ring-1 ring-rose-200'
                  : enabled && verifiedBound
                  ? 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200'
                  : enabled
                  ? 'bg-amber-50 text-amber-700 ring-1 ring-amber-200'
                  : 'bg-slate-100 text-slate-600'
              }`}
            >
              {targetError || targetMismatch
                ? '实例不可操作'
                : enabled && verifiedBound
                ? '已开启 · 已核实'
                : enabled
                ? '已开启 · 待确认'
                : '已暂停'}
            </span>
          </div>
        </div>

        <button
          type="button"
          disabled={actionsDisabled}
          onClick={handleToggleEnabled}
          className={`flex items-center gap-1.5 rounded-xl px-3 py-1.5 text-xs font-semibold transition disabled:cursor-not-allowed disabled:opacity-45 ${
            enabled
              ? 'border border-slate-200 bg-white text-slate-700 hover:bg-slate-50'
              : 'tl-btn-brand'
          }`}
        >
          {enabled ? <PauseCircle className="h-3.5 w-3.5" /> : <PlayCircle className="h-3.5 w-3.5" />}
          {busy ? '处理中...' : enabled ? '暂停' : '开启'}
        </button>
      </div>

      {(targetError || targetMismatch || !isOwnedInstance) && (
        <div className="mt-2.5 flex items-center gap-2 rounded-xl border border-rose-200 bg-rose-50 px-3 py-2 text-xs text-rose-700">
          <ShieldAlert className="h-4 w-4 shrink-0" />
          <span>
            {targetError || '当前显示的客服与链接指定的客服不一致，已暂停操作以防误改。'}
          </span>
        </div>
      )}

      {!targetError && !targetMismatch && isOwnedInstance && (
        <div className="mt-2.5 flex flex-wrap items-center justify-between gap-3 rounded-xl border border-slate-200/80 bg-slate-50/70 px-3.5 py-2.5 text-xs">
          <div className="space-y-1 text-slate-700">
            <div>
              <span className="text-slate-500">当前已核实经理：</span>
              <span className={`font-semibold ${verifiedBound ? 'text-slate-900' : 'text-slate-500'}`}>
                {loading && !scopedConfig ? '加载中...' : verifiedManagerLabel}
              </span>
            </div>
            {pairingStatusMessage ? (
              <div className="text-[11px] text-slate-600">
                {candidateManagerLabel && scopedPairing?.status === 'device_verified'
                  ? `待确认经理「${candidateManagerLabel}」：${pairingStatusMessage}`
                  : pairingStatusMessage}
              </div>
            ) : (
              <div className="text-[11px] text-slate-500">
                经理配对码由工作台发起，请确认收到测试提醒后再在此点击确认。
              </div>
            )}
          </div>

          {scopedPairing && scopedPairing.status !== 'confirmed' && (
            <button
              type="button"
              disabled={!canConfirmPairing}
              onClick={handleConfirmPairing}
              className="tl-btn-brand flex shrink-0 items-center gap-1.5 rounded-xl px-3.5 py-1.5 text-xs disabled:cursor-not-allowed disabled:opacity-45"
            >
              <CheckCircle2 className="h-3.5 w-3.5" />
              {busy ? '确认中...' : '确认配对实收'}
            </button>
          )}
        </div>
      )}

      {errText && (
        <div className="mt-2 rounded-xl border border-rose-200 bg-rose-50 px-3 py-1.5 text-xs text-rose-700">
          {errText}
        </div>
      )}
    </div>
  )
})
