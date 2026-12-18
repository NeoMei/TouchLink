import { useEffect, useState } from 'react'
import {
  Bot,
  CheckCircle2,
  Copy,
  KeyRound,
  MessageSquare,
  Play,
  Plus,
  RefreshCw,
  Send,
  ShieldAlert,
  Smartphone,
  Sparkles,
  Terminal,
  Trash2,
  Wrench,
} from 'lucide-react'
import { api, WeChatCsRule, WeChatCsWorkspace } from '../api'
import { fmtTime } from '../formatters'

const PLAN_LABELS: Record<string, string> = {
  trial: '免费体验版',
  tl_svc_wechat_cs_mcp: 'MCP 接入版 (月付)',
  tl_svc_wechat_cs_managed: '官方全托管版 (月付)',
  tl_svc_wechat_cs_pro_year: '企业年付尊享版',
}

const ACTION_LABELS: Record<string, string> = {
  reply_text: '仅回复话术',
  forward_to_group: '回复并转发内部群',
  escalate_human: '登记转人工提醒',
  run_blueprint: '触发指定灵指蓝图',
  tag_customer: '回复并标记客户',
}

const RULE_TYPE_LABELS: Record<string, string> = {
  faq_script: '客户话术问答',
  action_rule: '常用动作规则',
  quick_reply: '快捷回复模板',
}

export function WeChatCsPanel({
  onGoSubscribe,
  onOpenReplay,
  notify,
}: {
  onGoSubscribe: () => void
  onOpenReplay: (taskId: string) => void
  notify: (msg: string) => void
}) {
  const [ws, setWs] = useState<WeChatCsWorkspace | null>(null)
  const [loading, setLoading] = useState(true)
  const [subTab, setSubTab] = useState<'rules' | 'config' | 'mcp' | 'logs'>('rules')
  const [freshMcpToken, setFreshMcpToken] = useState('')

  // Config draft state
  const [mode, setMode] = useState<'official_agent' | 'external_mcp' | 'hybrid'>('hybrid')
  const [boundDevId, setBoundDevId] = useState('')
  const [wechatName, setWechatName] = useState('')
  const [wechatId, setWechatId] = useState('')
  const [cloneSlot, setCloneSlot] = useState<'primary' | 'clone'>('primary')
  const [persona, setPersona] = useState('')
  const [greeting, setGreeting] = useState('')
  const [escKeywords, setEscKeywords] = useState('')
  const [pollSec, setPollSec] = useState(30)
  const [autoReply, setAutoReply] = useState(false)
  const [savingCfg, setSavingCfg] = useState(false)

  // Simulator state
  const [simCustomer, setSimCustomer] = useState('王先生')
  const [simMsg, setSimMsg] = useState('你们这套硬件多少钱？需要 root 吗？')
  const [simBusy, setSimBusy] = useState(false)
  const [simRes, setSimRes] = useState<{
    reply_text: string
    matched_rule_name: string
    action_type: string
    escalate: boolean
    source: string
    reason: string
  } | null>(null)

  // New / edit rule modal
  const [showRuleModal, setShowRuleModal] = useState(false)
  const [editingRule, setEditingRule] = useState<WeChatCsRule | null>(null)

  const loadWorkspace = async () => {
    setLoading(true)
    try {
      const data = await api.getWeChatCs()
      setWs(data)
      if (data.new_mcp_token) setFreshMcpToken(data.new_mcp_token)
      const s = data.subscription
      setMode(s.mode)
      setBoundDevId(s.bound_device_id)
      setWechatName(s.wechat_account_name)
      setWechatId(s.wechat_id)
      setCloneSlot(s.wechat_clone_slot)
      setPersona(s.agent_persona)
      setGreeting(s.greeting_text)
      setEscKeywords((s.escalation_keywords || []).join('，'))
      setPollSec(s.poll_interval_sec || 30)
      setAutoReply(Boolean(s.auto_reply_enabled))
    } catch (e: any) {
      notify(e.message || '加载微信客服工作台失败')
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => {
    loadWorkspace()
  }, [])

  const saveConfig = async (override?: Record<string, any>) => {
    setSavingCfg(true)
    try {
      const kwList = escKeywords
        .split(/[,，\n]/)
        .map((x) => x.trim())
        .filter(Boolean)
      await api.updateWeChatCsConfig({
        mode,
        bound_device_id: boundDevId,
        wechat_account_name: wechatName,
        wechat_id: wechatId,
        wechat_clone_slot: cloneSlot,
        agent_persona: persona,
        greeting_text: greeting,
        escalation_keywords: kwList,
        poll_interval_sec: pollSec,
        auto_reply_enabled: autoReply,
        ...override,
      })
      notify('微信客服配置已保存')
      loadWorkspace()
    } catch (e: any) {
      notify(e.message || '保存失败')
    } finally {
      setSavingCfg(false)
    }
  }

  const runLivePatrol = async (dryRun: boolean) => {
    try {
      const res = await api.runWeChatCsNow(dryRun, 3)
      notify(res.message)
      onOpenReplay(res.task_id)
    } catch (e: any) {
      notify(e.message || '触发失败')
    }
  }

  if (loading && !ws) {
    return <div className="tl-card rounded-3xl p-8 text-center text-sm text-slate-400">正在加载官方微信智能客服工作台...</div>
  }
  if (!ws) return null

  const sub = ws.subscription
  const mcpTokenForSnippet = freshMcpToken || '<点击上方签发或重置获取专属 tl_mcp_... 密钥>'
  const mcpJsonSnippet = JSON.stringify(
    {
      mcpServers: {
        'touchlink-wechat-cs': {
          url: sub.mcp_endpoint,
          headers: {
            Authorization: `Bearer ${mcpTokenForSnippet}`,
          },
        },
      },
    },
    null,
    2,
  )

  return (
    <div className="space-y-6">
      {/* Executive Hero Status Card */}
      <div className="tl-wallet-card rounded-3xl p-6 text-white">
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div className="space-y-1.5">
            <div className="flex flex-wrap items-center gap-2">
              <span className="inline-flex items-center gap-1.5 rounded-full bg-emerald-400/20 px-3 py-0.5 text-xs font-semibold text-emerald-200 ring-1 ring-emerald-400/35">
                <Bot className="h-3.5 w-3.5" /> 官方订阅服务 · 微信智能客服
              </span>
              <span className="rounded-full bg-white/10 px-2.5 py-0.5 text-[11px] font-medium text-cyan-200">
                {PLAN_LABELS[sub.plan_id] || sub.plan_id}
              </span>
              {sub.expires_at && (
                <span className="text-[11px] text-slate-300">有效期至 {sub.expires_at.slice(0, 10)}</span>
              )}
            </div>
            <h2 className="text-xl font-bold tracking-tight">
              {sub.wechat_account_name
                ? `已绑定客服微信：${sub.wechat_account_name}${sub.wechat_id ? ` (${sub.wechat_id})` : ''}`
                : '尚未绑定微信客服账号（请在下方配置或从手机 App 一键告知）'}
            </h2>
            <p className="text-xs text-slate-300">
              支持「官方 Agent 全托管接待」与「专属 /mcp/wechat-cs 接入自有智能体」双模式，复用同一套话术库与 ESP32 物理防风控通道
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <button
              onClick={() => runLivePatrol(false)}
              className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs whitespace-nowrap"
            >
              <Play className="h-3.5 w-3.5" /> 立即执行一轮真机客服
            </button>
            <button
              onClick={() => runLivePatrol(true)}
              className="rounded-xl border border-white/20 bg-white/10 px-3.5 py-2 text-xs font-medium text-white hover:bg-white/15 whitespace-nowrap"
            >
              仅巡检演练
            </button>
            <button
              onClick={onGoSubscribe}
              className="rounded-xl border border-emerald-400/40 bg-emerald-400/15 px-3.5 py-2 text-xs font-semibold text-emerald-200 hover:bg-emerald-400/25 whitespace-nowrap"
            >
              订阅 / 续费套餐 →
            </button>
          </div>
        </div>

        {/* Live Telemetry Strip */}
        <div className="mt-5 grid grid-cols-2 gap-4 border-t border-white/10 pt-5 lg:grid-cols-4">
          <div>
            <div className="text-[11px] text-slate-300">运行模式</div>
            <div className="mt-1 text-sm font-bold text-[#34F0AA]">
              {sub.mode === 'official_agent'
                ? '官方 Agent 全托管'
                : sub.mode === 'external_mcp'
                ? '自有 Agent (MCP 接入)'
                : '官方托管 + MCP 混合'}
            </div>
          </div>
          <div>
            <div className="text-[11px] text-slate-300">绑定客服真机节点</div>
            <div className="mt-1 flex items-center gap-1.5 text-sm font-bold">
              <span className={`h-2 w-2 rounded-full ${sub.bound_device_online ? 'bg-emerald-400' : 'bg-slate-500'}`} />
              <span>{sub.bound_device_id || '未绑定设备'}</span>
              {sub.bound_device_esp32_ready && (
                <span className="rounded bg-cyan-400/20 px-1.5 py-0.5 text-[10px] text-cyan-200">ESP32</span>
              )}
            </div>
          </div>
          <div>
            <div className="text-[11px] text-slate-300">累计自动接待 / 规则命中</div>
            <div className="mt-1 text-sm font-bold tabular-nums">
              {sub.stats?.replies_sent || 0} 条 · 命中 {sub.stats?.rules_matched || 0} 次
            </div>
          </div>
          <div>
            <div className="text-[11px] text-slate-300">MCP 工具调用 / 转人工</div>
            <div className="mt-1 text-sm font-bold tabular-nums">
              {sub.stats?.mcp_calls || 0} 次 MCP · {sub.stats?.escalations || 0} 次转人工
            </div>
          </div>
        </div>
      </div>

      {/* Sub-Navigation Pills */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-wrap gap-1.5 rounded-2xl border border-slate-200 bg-white p-1 shadow-2xs">
          {[
            { id: 'rules' as const, label: `客户话术与动作规则 (${ws.rules.length})`, icon: MessageSquare },
            { id: 'config' as const, label: '客服账号绑定 & 官方 Agent 演练', icon: Smartphone },
            { id: 'mcp' as const, label: '接入自有 Agent (MCP)', icon: Terminal },
            { id: 'logs' as const, label: `接待与 MCP 日志 (${ws.logs.length})`, icon: ShieldAlert },
          ].map((t) => {
            const Icon = t.icon
            const active = subTab === t.id
            return (
              <button
                key={t.id}
                onClick={() => setSubTab(t.id)}
                className={`flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold whitespace-nowrap transition ${
                  active ? 'bg-emerald-50 text-emerald-800 ring-1 ring-emerald-200' : 'text-slate-500 hover:text-slate-900'
                }`}
              >
                <Icon className="h-3.5 w-3.5" />
                {t.label}
              </button>
            )
          })}
        </div>

        <button
          onClick={loadWorkspace}
          className="flex items-center gap-1.5 rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs font-medium text-slate-600 hover:bg-slate-50"
        >
          <RefreshCw className="h-3.5 w-3.5" /> 刷新
        </button>
      </div>

      {/* TAB 1: Customer Scripts & Action Rules */}
      {subTab === 'rules' && (
        <div className="space-y-4">
          <div className="flex items-center justify-between">
            <div>
              <h3 className="text-sm font-bold text-slate-900">客户话术库与常用动作规则</h3>
              <p className="text-xs text-slate-500">
                官方 Agent 接待与外部 MCP Agent（`wechat_cs_list_rules` / `wechat_cs_match_rule`）共用此规则库，按优先级从高到低匹配
              </p>
            </div>
            <button
              onClick={() => {
                setEditingRule(null)
                setShowRuleModal(true)
              }}
              className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs whitespace-nowrap"
            >
              <Plus className="h-3.5 w-3.5" /> 新增话术 / 动作规则
            </button>
          </div>

          <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
            {ws.rules.map((r) => (
              <div
                key={r.id}
                className={`tl-card flex flex-col justify-between rounded-3xl p-5 ${
                  r.enabled ? '' : 'opacity-60'
                }`}
              >
                <div>
                  <div className="flex items-start justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2">
                      <span
                        className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold ring-1 ${
                          r.rule_type === 'action_rule'
                            ? 'bg-cyan-50 text-cyan-700 ring-cyan-200'
                            : 'bg-emerald-50 text-emerald-700 ring-emerald-200'
                        }`}
                      >
                        {RULE_TYPE_LABELS[r.rule_type] || r.rule_type}
                      </span>
                      <span className="rounded-full bg-slate-100 px-2 py-0.5 text-[11px] font-medium text-slate-600">
                        优先级 {r.priority}
                      </span>
                      <span className="rounded-full bg-amber-50 px-2 py-0.5 text-[11px] font-medium text-amber-700">
                        {ACTION_LABELS[r.action_type] || r.action_type}
                      </span>
                    </div>
                    <span className="text-[11px] text-slate-400">命中 {r.hit_count} 次</span>
                  </div>

                  <h4 className="mt-3 text-sm font-bold text-slate-900">{r.name}</h4>

                  <div className="mt-2 flex flex-wrap gap-1.5">
                    {r.trigger_keywords.map((kw) => (
                      <span key={kw} className="rounded-lg bg-slate-100 px-2 py-0.5 text-[11px] font-medium text-slate-700">
                        {kw}
                      </span>
                    ))}
                  </div>

                  <div className="mt-3 rounded-2xl bg-slate-50 p-3 text-xs leading-relaxed text-slate-700">
                    {r.reply_template || '（无固定话术，仅执行动作）'}
                  </div>
                </div>

                <div className="mt-4 flex items-center justify-between border-t border-slate-100 pt-3">
                  <label className="flex items-center gap-2 text-xs text-slate-600">
                    <input
                      type="checkbox"
                      checked={r.enabled}
                      onChange={async (e) => {
                        await api.updateWeChatCsRule(r.id, { ...r, enabled: e.target.checked })
                        loadWorkspace()
                      }}
                      className="accent-emerald-600"
                    />
                    {r.enabled ? '已启用' : '已停用'}
                  </label>
                  <div className="flex gap-2">
                    <button
                      onClick={() => {
                        setEditingRule(r)
                        setShowRuleModal(true)
                      }}
                      className="rounded-lg border border-slate-200 px-3 py-1 text-xs font-medium text-slate-600 hover:bg-slate-50"
                    >
                      编辑
                    </button>
                    <button
                      onClick={async () => {
                        await api.deleteWeChatCsRule(r.id)
                        notify('已删除规则')
                        loadWorkspace()
                      }}
                      className="rounded-lg border border-rose-200 px-2.5 py-1 text-xs text-rose-600 hover:bg-rose-50"
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                    </button>
                  </div>
                </div>
              </div>
            ))}
          </div>
        </div>
      )}

      {/* TAB 2: Account Binding, Official Agent Persona & Live Simulator */}
      {subTab === 'config' && (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
          <div className="tl-card space-y-4 rounded-3xl p-6 lg:col-span-7">
            <h3 className="text-sm font-bold text-slate-900">客服微信号绑定与官方 Agent 配置</h3>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              {[
                { id: 'official_agent' as const, label: '官方 Agent 全托管' },
                { id: 'external_mcp' as const, label: '仅自有 Agent (MCP)' },
                { id: 'hybrid' as const, label: '官方 + MCP 混合' },
              ].map((m) => (
                <button
                  key={m.id}
                  onClick={() => setMode(m.id)}
                  className={`rounded-xl border px-3 py-2.5 text-xs font-semibold transition ${
                    mode === m.id
                      ? 'border-emerald-500 bg-emerald-50 text-emerald-800'
                      : 'border-slate-200 bg-white text-slate-600 hover:bg-slate-50'
                  }`}
                >
                  {m.label}
                </button>
              ))}
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div>
                <label className="mb-1 block text-xs font-medium text-slate-600">绑定手机 + ESP32 节点</label>
                <select
                  value={boundDevId}
                  onChange={(e) => setBoundDevId(e.target.value)}
                  className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs text-slate-900"
                >
                  <option value="">自动选择在线节点</option>
                  {ws.devices.map((d) => {
                    const isEsp = d.device_type === 'esp32' || (d.model_name || '').toLowerCase().includes('esp32')
                    return (
                      <option key={d.id} value={d.id}>
                        {isEsp ? '[ESP32]' : '[手机]'} {d.id} ({d.model_name || (isEsp ? 'ESP32-S3' : 'Android')} · {d.ws_connected ? '在线' : '离线'})
                      </option>
                    )
                  })}
                </select>
              </div>
              <div>
                <label className="mb-1 block text-xs font-medium text-slate-600">微信登录槽位</label>
                <select
                  value={cloneSlot}
                  onChange={(e) => setCloneSlot(e.target.value as any)}
                  className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs text-slate-900"
                >
                  <option value="primary">主微信（默认）</option>
                  <option value="clone">微信双开分身</option>
                </select>
              </div>
              <div>
                <label className="mb-1 block text-xs font-medium text-slate-600">微信客服昵称（也可在 App 内填写）</label>
                <input
                  value={wechatName}
                  onChange={(e) => setWechatName(e.target.value)}
                  placeholder="例如：灵指官方客服-小灵"
                  className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs outline-none focus:border-emerald-500 focus:bg-white"
                />
              </div>
              <div>
                <label className="mb-1 block text-xs font-medium text-slate-600">客服微信号 (WeChat ID)</label>
                <input
                  value={wechatId}
                  onChange={(e) => setWechatId(e.target.value)}
                  placeholder="例如：touchlink_cs_01"
                  className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs outline-none focus:border-emerald-500 focus:bg-white"
                />
              </div>
            </div>

            <div>
              <label className="mb-1 block text-xs font-medium text-slate-600">官方客服 Agent 人设与回复原则</label>
              <textarea
                rows={3}
                value={persona}
                onChange={(e) => setPersona(e.target.value)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs leading-relaxed outline-none focus:border-emerald-500 focus:bg-white"
              />
            </div>

            <div>
              <label className="mb-1 block text-xs font-medium text-slate-600">默认打招呼 / 兜底欢迎语</label>
              <input
                value={greeting}
                onChange={(e) => setGreeting(e.target.value)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs outline-none focus:border-emerald-500 focus:bg-white"
              />
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div className="sm:col-span-2">
                <label className="mb-1 block text-xs font-medium text-slate-600">转人工保护敏感词（逗号分隔）</label>
                <input
                  value={escKeywords}
                  onChange={(e) => setEscKeywords(e.target.value)}
                  className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs outline-none focus:border-emerald-500 focus:bg-white"
                />
              </div>
              <div>
                <label className="mb-1 block text-xs font-medium text-slate-600">自动巡检间隔(秒)</label>
                <input
                  type="number"
                  min={10}
                  max={3600}
                  value={pollSec}
                  onChange={(e) => setPollSec(Number(e.target.value || 30))}
                  className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs tabular-nums"
                />
              </div>
            </div>

            <div className="flex items-center justify-between rounded-2xl border border-slate-200 bg-slate-50 px-4 py-3">
              <div>
                <div className="text-xs font-bold text-slate-900">启用官方 Agent 自动值守</div>
                <div className="text-[11px] text-slate-500">开启后按规则与人设自动接待未读客户（敏感词自动转人工）</div>
              </div>
              <input
                type="checkbox"
                checked={autoReply}
                onChange={(e) => setAutoReply(e.target.checked)}
                className="h-4 w-4 accent-emerald-600"
              />
            </div>

            <button
              disabled={savingCfg}
              onClick={() => saveConfig()}
              className="tl-btn-brand w-full rounded-xl py-2.5 text-xs font-semibold disabled:opacity-50"
            >
              {savingCfg ? '保存中...' : '保存客服账号与 Agent 配置'}
            </button>
          </div>

          {/* Live Simulator Card */}
          <div className="tl-card flex flex-col justify-between space-y-4 rounded-3xl p-6 lg:col-span-5">
            <div className="space-y-3">
              <div className="flex items-center gap-2 text-sm font-bold text-slate-900">
                <Sparkles className="h-4 w-4 text-emerald-600" /> 话术规则 &amp; 官方 Agent 在线演练台
              </div>
              <p className="text-xs text-slate-500">
                正式开启真机值守前，可先模拟任意客户提问，实时验证关键词命中、转人工风控与官方 Agent 回复效果。
              </p>

              <input
                value={simCustomer}
                onChange={(e) => setSimCustomer(e.target.value)}
                placeholder="模拟客户昵称"
                className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs outline-none focus:border-emerald-500 focus:bg-white"
              />
              <textarea
                rows={3}
                value={simMsg}
                onChange={(e) => setSimMsg(e.target.value)}
                placeholder="输入一句客户发来的微信消息..."
                className="w-full rounded-xl border border-slate-200 bg-slate-50/70 px-3 py-2 text-xs outline-none focus:border-emerald-500 focus:bg-white"
              />

              <button
                disabled={simBusy || !simMsg.trim()}
                onClick={async () => {
                  setSimBusy(true)
                  try {
                    const res = await api.simulateWeChatCs(simCustomer, simMsg)
                    setSimRes(res)
                  } catch (e: any) {
                    notify(e.message)
                  } finally {
                    setSimBusy(false)
                  }
                }}
                className="tl-btn-brand flex w-full items-center justify-center gap-1.5 rounded-xl py-2.5 text-xs font-semibold disabled:opacity-50"
              >
                <Send className="h-3.5 w-3.5" /> {simBusy ? '正在推理匹配...' : '模拟客户发消息'}
              </button>

              {simRes && (
                <div className="space-y-2.5 rounded-2xl border border-emerald-200 bg-emerald-50/50 p-4 text-xs">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="font-bold text-emerald-800">{simRes.matched_rule_name || '智能生成回复'}</span>
                    <span
                      className={`rounded-full px-2 py-0.5 text-[10px] font-bold ${
                        simRes.escalate ? 'bg-rose-100 text-rose-700' : 'bg-emerald-100 text-emerald-700'
                      }`}
                    >
                      {simRes.escalate ? '已触发转人工保护' : ACTION_LABELS[simRes.action_type] || simRes.action_type}
                    </span>
                  </div>
                  <div className="rounded-xl bg-white p-3 text-slate-800 shadow-2xs">{simRes.reply_text}</div>
                  <div className="text-[11px] text-slate-500">判定说明：{simRes.reason}</div>
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {/* TAB 3: External Agent MCP Integration */}
      {subTab === 'mcp' && (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
          <div className="tl-card space-y-4 rounded-3xl p-6 lg:col-span-7">
            <div className="flex items-start justify-between gap-3">
              <div>
                <h3 className="text-sm font-bold text-slate-900">接入你自己的智能体（微信客服专属 MCP）</h3>
                <p className="mt-0.5 text-xs text-slate-500">
                  支持 SuperWagie、Claude Desktop、Cursor、Dify、Coze、OpenClaw 或任意自研 Agent 通过标准 Streamable HTTP MCP 驱动你的手机+ESP32 操作微信客服。
                </p>
              </div>
              <button
                onClick={async () => {
                  const res = await api.rotateWeChatCsMcpToken()
                  setFreshMcpToken(res.mcp_token)
                  notify('已签发全新微信客服 MCP 密钥，请立即复制保存！')
                  loadWorkspace()
                }}
                className="tl-btn-brand flex shrink-0 items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs whitespace-nowrap"
              >
                <KeyRound className="h-3.5 w-3.5" /> 签发 / 重置 MCP 密钥
              </button>
            </div>

            <div className="rounded-2xl border border-slate-200 bg-slate-50 p-4 text-xs">
              <div className="flex items-center justify-between">
                <span className="font-semibold text-slate-600">MCP Endpoint (Streamable HTTP)</span>
                <button
                  onClick={() => {
                    navigator.clipboard?.writeText(sub.mcp_endpoint)
                    notify('已复制 MCP 端点地址')
                  }}
                  className="flex items-center gap-1 text-emerald-700 hover:underline"
                >
                  <Copy className="h-3 w-3" /> 复制地址
                </button>
              </div>
              <div className="mt-1 font-mono text-slate-900">{sub.mcp_endpoint}</div>
              <div className="mt-3 text-slate-500">
                当前密钥前缀：<code className="rounded bg-white px-2 py-0.5 text-slate-900">{sub.mcp_token_prefix || '未签发'}</code>
              </div>
              {freshMcpToken && (
                <div className="mt-3 rounded-xl border border-emerald-200 bg-emerald-50 p-3 text-emerald-900">
                  <div className="flex items-center justify-between font-bold">
                    <span>新签发完整密钥（仅本次明文展示，请妥善保存）</span>
                    <button
                      onClick={() => {
                        navigator.clipboard?.writeText(freshMcpToken)
                        notify('已复制完整 MCP 密钥')
                      }}
                      className="rounded-lg bg-emerald-600 px-2.5 py-1 text-[11px] text-white"
                    >
                      复制密钥
                    </button>
                  </div>
                  <code className="mt-1.5 block break-all font-mono text-[11px]">{freshMcpToken}</code>
                </div>
              )}
            </div>

            <div>
              <div className="mb-1.5 flex items-center justify-between">
                <span className="text-xs font-semibold text-slate-700">一键接入配置（MCP JSON）</span>
                <button
                  onClick={() => {
                    navigator.clipboard?.writeText(mcpJsonSnippet)
                    notify('已复制 MCP JSON 配置')
                  }}
                  className="flex items-center gap-1 text-xs font-semibold text-emerald-700 hover:underline"
                >
                  <Copy className="h-3.5 w-3.5" /> 复制配置 JSON
                </button>
              </div>
              <pre className="overflow-x-auto rounded-2xl bg-slate-900 p-4 font-mono text-xs leading-relaxed text-emerald-200">
                {mcpJsonSnippet}
              </pre>
            </div>
          </div>

          <div className="tl-card space-y-3 rounded-3xl p-6 lg:col-span-5">
            <div className="flex items-center gap-2 text-sm font-bold text-slate-900">
              <Wrench className="h-4 w-4 text-emerald-600" /> 已开放的微信客服专属 MCP 工具 ({ws.mcp_tools.length})
            </div>
            <div className="space-y-2.5">
              {ws.mcp_tools.map((t) => (
                <div key={t.name} className="rounded-2xl border border-slate-200/80 bg-slate-50/70 p-3">
                  <div className="font-mono text-xs font-bold text-emerald-800">{t.name}</div>
                  <div className="mt-1 text-[11px] leading-relaxed text-slate-600">{t.description}</div>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}

      {/* TAB 4: Reception & MCP Logs */}
      {subTab === 'logs' && (
        <div className="tl-card overflow-hidden rounded-3xl">
          <div className="border-b border-slate-100 px-6 py-4 text-sm font-bold text-slate-900">
            微信客服接待与外部 MCP 调用审计日志
          </div>
          {ws.logs.length === 0 ? (
            <div className="p-10 text-center text-xs text-slate-400">
              暂无接待日志。你可以在「客服账号绑定 &amp; 演练」测试话术，或点击顶部「立即执行一轮真机客服」。
            </div>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-left text-xs">
                <thead className="border-b border-slate-100 bg-slate-50/80 text-slate-500">
                  <tr>
                    <th className="px-5 py-3">客户 / 来源</th>
                    <th className="px-4 py-3">客户消息</th>
                    <th className="px-4 py-3">回复 / 执行结果</th>
                    <th className="px-4 py-3">状态</th>
                    <th className="px-5 py-3 text-right">时间</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {ws.logs.map((l) => (
                    <tr key={l.id} className="hover:bg-slate-50/70">
                      <td className="px-5 py-3">
                        <div className="font-semibold text-slate-900">{l.customer_name || '微信客户'}</div>
                        <div className="text-[10px] text-slate-400">
                          {l.actor === 'external_mcp' ? '自有 Agent (MCP)' : '官方客服 Agent'}
                        </div>
                      </td>
                      <td className="max-w-xs px-4 py-3 text-slate-600">{l.incoming_text || '—'}</td>
                      <td className="max-w-sm px-4 py-3">
                        <div className="text-slate-800">{l.reply_text || '—'}</div>
                        {l.matched_rule_name && (
                          <div className="mt-0.5 text-[10px] text-emerald-700">规则：{l.matched_rule_name}</div>
                        )}
                      </td>
                      <td className="px-4 py-3">
                        <span
                          className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${
                            l.status === 'escalated'
                              ? 'bg-rose-50 text-rose-700'
                              : 'bg-emerald-50 text-emerald-700'
                          }`}
                        >
                          <CheckCircle2 className="h-3 w-3" />
                          {l.status === 'escalated' ? '已转人工' : '已回复'}
                        </span>
                      </td>
                      <td className="px-5 py-3 text-right text-slate-400">{fmtTime(l.created_at)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {showRuleModal && (
        <RuleEditorModal
          initial={editingRule}
          onClose={() => setShowRuleModal(false)}
          onSaved={() => {
            setShowRuleModal(false)
            notify(editingRule ? '规则已更新' : '新话术/动作规则已创建')
            loadWorkspace()
          }}
        />
      )}
    </div>
  )
}

function RuleEditorModal({
  initial,
  onClose,
  onSaved,
}: {
  initial: WeChatCsRule | null
  onClose: () => void
  onSaved: () => void
}) {
  const [name, setName] = useState(initial?.name || '')
  const [ruleType, setRuleType] = useState<'faq_script' | 'action_rule' | 'quick_reply'>(
    initial?.rule_type || 'faq_script',
  )
  const [keywordsText, setKeywordsText] = useState((initial?.trigger_keywords || []).join('，'))
  const [replyTemplate, setReplyTemplate] = useState(initial?.reply_template || '')
  const [actionType, setActionType] = useState<WeChatCsRule['action_type']>(initial?.action_type || 'reply_text')
  const [priority, setPriority] = useState(initial?.priority ?? 30)
  const [saving, setSaving] = useState(false)

  const submit = async () => {
    if (!name.trim()) return
    setSaving(true)
    try {
      const payload = {
        name: name.trim(),
        rule_type: ruleType,
        trigger_keywords: keywordsText
          .split(/[,，\n]/)
          .map((x) => x.trim())
          .filter(Boolean),
        match_mode: 'any_keyword',
        reply_template: replyTemplate.trim(),
        action_type: actionType,
        action_params: {},
        priority,
        enabled: true,
      }
      if (initial) await api.updateWeChatCsRule(initial.id, payload)
      else await api.createWeChatCsRule(payload)
      onSaved()
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/45 p-4 backdrop-blur-sm">
      <div className="w-full max-w-lg rounded-3xl border border-slate-200 bg-white p-6 shadow-2xl">
        <h3 className="text-base font-bold text-slate-900">{initial ? '编辑话术 / 动作规则' : '新增客户话术 / 动作规则'}</h3>
        <div className="mt-4 space-y-3 text-xs">
          <div>
            <label className="mb-1 block font-medium text-slate-600">规则名称 *</label>
            <input
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="例如：物流发货说明 / 发产品画册"
              className="w-full rounded-xl border border-slate-200 bg-slate-50 px-3 py-2 outline-none focus:border-emerald-500 focus:bg-white"
            />
          </div>
          <div className="grid grid-cols-3 gap-2.5">
            <div>
              <label className="mb-1 block font-medium text-slate-600">规则类型</label>
              <select
                value={ruleType}
                onChange={(e) => setRuleType(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50 px-2.5 py-2"
              >
                <option value="faq_script">客户话术问答</option>
                <option value="action_rule">常用动作规则</option>
                <option value="quick_reply">快捷回复模板</option>
              </select>
            </div>
            <div>
              <label className="mb-1 block font-medium text-slate-600">触发动作</label>
              <select
                value={actionType}
                onChange={(e) => setActionType(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50 px-2.5 py-2"
              >
                <option value="reply_text">仅回复话术</option>
                <option value="escalate_human">登记转人工提醒</option>
                <option value="forward_to_group">回复并转发内部群</option>
                <option value="run_blueprint">触发指定灵指蓝图</option>
                <option value="tag_customer">回复并标记客户</option>
              </select>
            </div>
            <div>
              <label className="mb-1 block font-medium text-slate-600">优先级</label>
              <input
                type="number"
                value={priority}
                onChange={(e) => setPriority(Number(e.target.value || 10))}
                className="w-full rounded-xl border border-slate-200 bg-slate-50 px-2.5 py-2 tabular-nums"
              />
            </div>
          </div>
          <div>
            <label className="mb-1 block font-medium text-slate-600">触发关键词（用逗号分隔）</label>
            <input
              value={keywordsText}
              onChange={(e) => setKeywordsText(e.target.value)}
              placeholder="例如：多少钱，报价，怎么买"
              className="w-full rounded-xl border border-slate-200 bg-slate-50 px-3 py-2 outline-none focus:border-emerald-500 focus:bg-white"
            />
          </div>
          <div>
            <label className="mb-1 block font-medium text-slate-600">回复话术内容</label>
            <textarea
              rows={4}
              value={replyTemplate}
              onChange={(e) => setReplyTemplate(e.target.value)}
              placeholder="输入命中后自动回复给微信客户的标准话术..."
              className="w-full rounded-xl border border-slate-200 bg-slate-50 px-3 py-2 outline-none focus:border-emerald-500 focus:bg-white"
            />
          </div>
        </div>
        <div className="mt-5 flex justify-end gap-2">
          <button
            onClick={onClose}
            className="rounded-xl border border-slate-200 px-4 py-2 text-xs font-medium text-slate-600 hover:bg-slate-50"
          >
            取消
          </button>
          <button
            disabled={saving || !name.trim()}
            onClick={submit}
            className="tl-btn-brand rounded-xl px-5 py-2 text-xs font-semibold disabled:opacity-50"
          >
            {saving ? '保存中...' : '保存规则'}
          </button>
        </div>
      </div>
    </div>
  )
}
