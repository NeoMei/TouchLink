import { useState } from 'react'
import { ShieldAlert, ShieldCheck, Smartphone, Unplug } from 'lucide-react'
import { api, WeChatManagedDeviceAssignmentStatus } from '../api'
import { fmtTime } from '../formatters'

export function WeChatDeviceAssignmentCard({
  subscriptionId,
  status,
  onUpdated,
  notify,
  compact = false,
}: {
  subscriptionId: string
  status: WeChatManagedDeviceAssignmentStatus | null
  onUpdated: (next: WeChatManagedDeviceAssignmentStatus) => void
  notify: (msg: string) => void
  compact?: boolean
}) {
  const [confirmPrimaryOnly, setConfirmPrimaryOnly] = useState(false)
  const [busy, setBusy] = useState(false)

  const enabled = Boolean(status?.enabled)
  const eligible = Boolean(status?.eligible)
  const missingFields = status?.missing_fields || []
  const assignment = status?.assignment || null
  const notice =
    status?.sync_notice ||
    '仅下发本机已绑定的主微信客服配置（微信号、昵称、实例标识与绑定版本），独立于手机 App 个人登录；绝不续签登录态、不授予账号访问权、不下发任何密钥或 token。设备收到该配置不代表微信身份已核实。'

  const handleEnable = async () => {
    if (!subscriptionId || !confirmPrimaryOnly || !eligible) return
    setBusy(true)
    try {
      const next = await api.enableManagedDeviceAssignment(subscriptionId, true)
      onUpdated(next)
      setConfirmPrimaryOnly(false)
      notify('已授权同步本机主微信客服配置到这台手机')
    } catch (e: any) {
      notify(e.message || '开启受管手机同步失败')
    } finally {
      setBusy(false)
    }
  }

  const handleDisable = async () => {
    if (!subscriptionId) return
    setBusy(true)
    try {
      const next = await api.disableManagedDeviceAssignment(subscriptionId)
      onUpdated(next)
      notify('已停止向受管手机同步主微信客服配置')
    } catch (e: any) {
      notify(e.message || '停止受管手机同步失败')
    } finally {
      setBusy(false)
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
            <span className="text-sm font-bold text-slate-900">受管手机主号配置同步</span>
            <span
              className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${
                enabled
                  ? 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200'
                  : assignment?.disabled_reason && assignment.disabled_reason !== 'admin_disabled'
                  ? 'bg-amber-50 text-amber-700 ring-1 ring-amber-200'
                  : 'bg-slate-100 text-slate-600'
              }`}
            >
              {enabled
                ? '已同步到这台手机'
                : assignment?.disabled_reason && assignment.disabled_reason !== 'admin_disabled'
                ? '已自动失效'
                : '未开启同步'}
            </span>
          </div>
          <p className="text-xs leading-relaxed text-slate-600">{notice}</p>
        </div>

        {enabled && (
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

      {enabled && assignment ? (
        <div className="rounded-2xl border border-emerald-200 bg-emerald-50/70 p-3.5 text-xs text-emerald-950">
          <div className="flex flex-wrap items-center gap-2 font-semibold">
            <ShieldCheck className="h-4 w-4 text-emerald-600" />
            <span>
              当前受管设备 <code className="rounded bg-white px-1.5 py-0.5 font-mono">{assignment.device_id}</code> 已绑定主微信客服配置
            </span>
          </div>
          <div className="mt-2 grid grid-cols-1 gap-2 text-[11px] text-emerald-900 sm:grid-cols-2">
            <div>客服微信号：{assignment.wechat_id}（主微信 / v{assignment.binding_version}）</div>
            <div>客服昵称：{assignment.wechat_account_name || '未填写'}</div>
            <div>授权状态：绑定当前 SuperBots 授权与归属人</div>
            <div>开启时间：{assignment.enabled_at ? fmtTime(assignment.enabled_at) : '—'}</div>
          </div>
          <div className="mt-2 text-[11px] text-emerald-800">
            授权撤销、换号、订阅过期、归属或绑定版本异常时将立即失效；设备收到仅配置不代表微信身份已核实。
          </div>
        </div>
      ) : (
        <div className="space-y-3">
          {!eligible && missingFields.length > 0 && (
            <div className="flex items-start gap-2 rounded-2xl border border-amber-200 bg-amber-50/80 px-3.5 py-2.5 text-xs text-amber-900">
              <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" />
              <div>
                <div className="font-semibold">当前不可开启「同步到这台手机」</div>
                <div className="mt-0.5 text-[11px] leading-relaxed">{missingFields.join('；')}</div>
              </div>
            </div>
          )}

          {eligible && (
            <div className="space-y-3 rounded-2xl border border-slate-200 bg-white p-3.5">
              <label className="flex cursor-pointer items-start gap-2.5 text-xs text-slate-700">
                <input
                  type="checkbox"
                  checked={confirmPrimaryOnly}
                  onChange={(e) => setConfirmPrimaryOnly(e.target.checked)}
                  className="mt-0.5 h-4 w-4 rounded border-slate-300 text-emerald-600 focus:ring-emerald-500"
                />
                <span className="leading-relaxed">
                  我以当前登录服务所有者身份确认：仅向本机绑定手机下发主微信客服配置，独立于 App 个人登录，不续签登录、不授权用户账号访问、不下发任何 token。
                </span>
              </label>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-[11px] text-slate-500">
                  持久开关仅绑定当前 SuperBots 授权、受管手机、绑定版本与当前账号
                </span>
                <button
                  type="button"
                  disabled={busy || !confirmPrimaryOnly}
                  onClick={handleEnable}
                  className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs disabled:opacity-45"
                >
                  <Smartphone className="h-3.5 w-3.5" />
                  {busy ? '同步授权中...' : '同步到这台手机'}
                </button>
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  )
}
