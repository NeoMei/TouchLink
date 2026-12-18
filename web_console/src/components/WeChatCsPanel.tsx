import { useEffect, useState } from 'react'
import {
  Activity,
  Bot,
  CheckCircle2,
  Clock,
  Copy,
  KeyRound,
  MessageSquare,
  Play,
  Plus,
  Radio,
  RefreshCw,
  Send,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  Smartphone,
  Sparkles,
  Terminal,
  Trash2,
  Unplug,
  Wrench,
} from 'lucide-react'
import { api, WeChatCsAgentRuntime, WeChatCsRule, WeChatCsWorkspace } from '../api'
import { fmtTime } from '../formatters'
import { TlModal, TlSegmentedTabs, TlSelect, TlSelectOption, TlSwitch } from './UiPrimitives'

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

const CLONE_SLOT_OPTIONS: TlSelectOption<'primary' | 'clone'>[] = [
  { value: 'primary', label: '主微信（默认）', description: '使用手机系统默认安装的微信客户端' },
  { value: 'clone', label: '微信双开分身', description: '使用系统应用分身登录的独立客服微信号' },
]

const RULE_TYPE_OPTIONS: TlSelectOption<'faq_script' | 'action_rule' | 'quick_reply'>[] = [
  { value: 'faq_script', label: '客户话术问答', description: '命中关键词后回复预设标准话术' },
  { value: 'action_rule', label: '常用动作规则', description: '命中后触发转人工、转群或执行蓝图动作' },
  { value: 'quick_reply', label: '快捷回复模板', description: '高频咨询一键复用回复内容' },
]

const ACTION_TYPE_OPTIONS: TlSelectOption<WeChatCsRule['action_type']>[] = [
  { value: 'reply_text', label: '仅回复话术', description: '直接发送预设回复给当前微信客户' },
  { value: 'escalate_human', label: '登记转人工提醒', description: '标记待人工介入，避免 AI 误答敏感问题' },
  { value: 'forward_to_group', label: '回复并转发内部群', description: '回复客户并同步线索至内部协作群' },
  { value: 'run_blueprint', label: '触发指定灵指蓝图', description: '自动启动关联的灵指任务蓝图' },
  { value: 'tag_customer', label: '回复并标记客户', description: '发送话术并记录客户意向标签' },
]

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
  const [loadErr, setLoadErr] = useState('')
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
  const [disconnectingAgent, setDisconnectingAgent] = useState(false)

  const loadWorkspace = async (silent = false) => {
    if (!silent) {
      setLoading(true)
      setLoadErr('')
    }
    try {
      const data = await api.getWeChatCs()
      setWs(data)
      if (data.new_mcp_token) setFreshMcpToken(data.new_mcp_token)
      if (!silent) {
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
      }
    } catch (e: any) {
      if (!silent) {
        const msg = e.message || '加载微信客服工作台失败'
        setLoadErr(msg)
        notify(msg)
      }
    } finally {
      if (!silent) setLoading(false)
    }
  }

  useEffect(() => {
    loadWorkspace()
  }, [])

  // Auto-poll live Agent connection & runtime telemetry every 4s while viewing MCP tab
  useEffect(() => {
    if (subTab !== 'mcp') return
    const timer = setInterval(() => {
      loadWorkspace(true)
    }, 4000)
    return () => clearInterval(timer)
  }, [subTab])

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
  if (!ws) {
    return (
      <div className="tl-card flex flex-col items-center justify-center gap-3 rounded-3xl p-10 text-center">
        <div className="text-sm font-semibold text-slate-800">微信客服工作台加载失败</div>
        <div className="text-xs text-slate-500">{loadErr || '请检查后端服务状态后重试'}</div>
        <button onClick={() => loadWorkspace()} className="tl-btn-brand mt-1 rounded-xl px-4 py-2 text-xs">
          重新加载
        </button>
      </div>
    )
  }

  const sub = ws.subscription
  const agentRt: WeChatCsAgentRuntime = sub.agent_runtime || {
    slot_limit: 1,
    slot_used: 0,
    bound: false,
    connection_state: 'unconnected',
    session_id: '',
    agent_name: '',
    agent_version: '',
    client_ip: '',
    connected_at: null,
    last_seen_at: null,
    seconds_since_last_seen: null,
    in_flight: 0,
    current_tool: '',
    current_started_at: null,
    last_method: '',
    last_tool: '',
    last_status: 'idle',
    last_error: '',
    last_duration_ms: 0,
    session_call_count: 0,
    rejected_attempts: 0,
    recent_events: [],
  }

  const fmtAgo = (sec: number | null) => {
    if (sec === null || sec === undefined) return '—'
    if (sec < 5) return '刚刚'
    if (sec < 60) return `${sec} 秒前`
    if (sec < 3600) return `${Math.floor(sec / 60)} 分钟前`
    return `${Math.floor(sec / 3600)} 小时前`
  }

  const handleDisconnectAgent = async () => {
    setDisconnectingAgent(true)
    try {
      const res = await api.disconnectWeChatCsAgent()
      notify(res.message)
      loadWorkspace()
    } catch (e: any) {
      notify(e.message || '断开 Agent 失败')
    } finally {
      setDisconnectingAgent(false)
    }
  }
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

  const deviceOptions: TlSelectOption<string>[] = [
    {
      value: '',
      label: '自动选择在线节点',
      description: '优先调度当前在线且已配对 ESP32 的手机节点',
      badge: '推荐',
      badgeTone: 'emerald',
    },
    ...ws.devices.map((d) => {
      const isEsp = d.device_type === 'esp32' || (d.model_name || '').toLowerCase().includes('esp32')
      return {
        value: d.id,
        label: d.model_name || d.id,
        description: `${d.id} · ${d.ws_connected ? '当前在线' : '当前离线'}`,
        badge: isEsp ? 'ESP32' : '手机',
        badgeTone: (isEsp ? 'cyan' : 'emerald') as 'cyan' | 'emerald',
        dot: (d.ws_connected ? 'online' : 'offline') as 'online' | 'offline',
      }
    }),
  ]

  return (
    <div className="space-y-6">
      {/* Executive Hero Status Card (unified tl-wallet-hero) */}
      <div className="tl-wallet-hero rounded-3xl p-6 text-white">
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
            <h2 className="text-xl font-bold tracking-tight text-white">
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
              className="tl-btn-hero-ghost rounded-xl px-3.5 py-2 text-xs whitespace-nowrap"
            >
              仅巡检演练
            </button>
            <button
              onClick={onGoSubscribe}
              className="rounded-xl border border-emerald-400/40 bg-emerald-400/15 px-3.5 py-2 text-xs font-semibold text-emerald-200 transition hover:bg-emerald-400/25 whitespace-nowrap"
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
              <span>{sub.bound_device_id || '自动调度在线节点'}</span>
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
            <div className="text-[11px] text-slate-300">外部 Agent 接入状态 (限 1 个)</div>
            <div className="mt-1 flex items-center gap-1.5 text-sm font-bold">
              <span
                className={`h-2 w-2 rounded-full ${
                  agentRt.connection_state === 'running'
                    ? 'animate-pulse bg-cyan-300'
                    : agentRt.connection_state === 'online'
                    ? 'bg-emerald-400'
                    : agentRt.connection_state === 'idle'
                    ? 'bg-amber-300'
                    : 'bg-slate-500'
                }`}
              />
              <span className="truncate">
                {agentRt.connection_state === 'running'
                  ? `运行中 · ${agentRt.current_tool || agentRt.agent_name}`
                  : agentRt.bound
                  ? `${agentRt.agent_name || '已接入 Agent'} (${agentRt.slot_used}/${agentRt.slot_limit})`
                  : '未接入 (0/1 空闲)'}
              </span>
            </div>
          </div>
        </div>
      </div>

      {/* Unified Sub-Navigation Bar */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <TlSegmentedTabs
          value={subTab}
          onChange={setSubTab}
          items={[
            { id: 'rules', label: '客户话术与动作规则', icon: MessageSquare, count: ws.rules.length },
            { id: 'config', label: '客服账号绑定 & 官方 Agent 演练', icon: Smartphone },
            { id: 'mcp', label: '接入自有 Agent (MCP)', icon: Terminal },
            { id: 'logs', label: '接待与 MCP 日志', icon: ShieldAlert, count: ws.logs.length },
          ]}
        />

        <button
          onClick={() => loadWorkspace()}
          className="tl-btn-secondary flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs"
        >
          <RefreshCw className="h-3.5 w-3.5" /> 刷新
        </button>
      </div>

      {/* TAB 1: Customer Scripts & Action Rules */}
      {subTab === 'rules' && (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <h3 className="text-sm font-bold text-slate-900">客户话术库与常用动作规则</h3>
              <p className="mt-0.5 text-xs text-slate-500">
                官方 Agent 接待与外部 MCP Agent（wechat_cs_list_rules / wechat_cs_match_rule）共用此规则库，按优先级从高到低匹配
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
                className={`tl-card tl-card-hover flex flex-col justify-between rounded-3xl p-5 ${
                  r.enabled ? '' : 'opacity-65'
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
                      <span className="rounded-full bg-slate-100 px-2.5 py-0.5 text-[11px] font-medium text-slate-600 tabular-nums">
                        优先级 {r.priority}
                      </span>
                      <span className="rounded-full bg-amber-50 px-2.5 py-0.5 text-[11px] font-medium text-amber-700">
                        {ACTION_LABELS[r.action_type] || r.action_type}
                      </span>
                    </div>
                    <span className="shrink-0 text-[11px] tabular-nums text-slate-400">命中 {r.hit_count} 次</span>
                  </div>

                  <h4 className="mt-3 text-sm font-bold text-slate-900">{r.name}</h4>

                  <div className="mt-2 flex flex-wrap gap-1.5">
                    {r.trigger_keywords.map((kw) => (
                      <span key={kw} className="rounded-lg bg-slate-100 px-2 py-0.5 text-[11px] font-medium text-slate-700">
                        {kw}
                      </span>
                    ))}
                  </div>

                  <div className="mt-3 rounded-2xl border border-slate-100 bg-slate-50/80 p-3.5 text-xs leading-relaxed text-slate-700">
                    {r.reply_template || '（无固定话术，仅执行动作）'}
                  </div>
                </div>

                <div className="mt-4 flex items-center justify-between border-t border-slate-100 pt-3.5">
                  <div className="flex items-center gap-2.5">
                    <TlSwitch
                      size="sm"
                      checked={r.enabled}
                      ariaLabel={`切换规则 ${r.name} 启用状态`}
                      onChange={async (checked) => {
                        await api.updateWeChatCsRule(r.id, { ...r, enabled: checked })
                        loadWorkspace()
                      }}
                    />
                    <span className="text-xs font-medium text-slate-600">{r.enabled ? '已启用' : '已停用'}</span>
                  </div>
                  <div className="flex gap-2">
                    <button
                      onClick={() => {
                        setEditingRule(r)
                        setShowRuleModal(true)
                      }}
                      className="tl-btn-secondary rounded-xl px-3 py-1.5 text-xs"
                    >
                      编辑
                    </button>
                    <button
                      onClick={async () => {
                        await api.deleteWeChatCsRule(r.id)
                        notify('已删除规则')
                        loadWorkspace()
                      }}
                      className="tl-btn-danger rounded-xl px-2.5 py-1.5 text-xs"
                      aria-label="删除规则"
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
          <div className="tl-card space-y-5 rounded-3xl p-6 lg:col-span-7">
            <div>
              <h3 className="text-sm font-bold text-slate-900">客服微信号绑定与官方 Agent 配置</h3>
              <p className="mt-0.5 text-xs text-slate-500">选择运行模式、绑定执行节点，并配置官方客服人设与敏感词保护</p>
            </div>

            <div>
              <label className="tl-label">运行模式</label>
              <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3">
                {[
                  { id: 'official_agent' as const, label: '官方 Agent 全托管', desc: '按话术库与人设自动接待' },
                  { id: 'external_mcp' as const, label: '仅自有 Agent (MCP)', desc: '由外部智能体全权接管' },
                  { id: 'hybrid' as const, label: '官方 + MCP 混合', desc: '同时开放规则托管与 MCP' },
                ].map((m) => {
                  const active = mode === m.id
                  return (
                    <button
                      key={m.id}
                      type="button"
                      onClick={() => setMode(m.id)}
                      className={`rounded-2xl border px-3.5 py-3 text-left transition ${
                        active
                          ? 'border-emerald-500 bg-emerald-50/70 ring-1 ring-emerald-200'
                          : 'border-slate-200 bg-white hover:border-slate-300 hover:bg-slate-50/60'
                      }`}
                    >
                      <div className={`text-xs font-bold ${active ? 'text-emerald-900' : 'text-slate-900'}`}>{m.label}</div>
                      <div className="mt-0.5 text-[11px] text-slate-500">{m.desc}</div>
                    </button>
                  )
                })}
              </div>
            </div>

            <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
              <div>
                <label className="tl-label">绑定手机 + ESP32 节点</label>
                <TlSelect
                  value={boundDevId}
                  onChange={setBoundDevId}
                  options={deviceOptions}
                  ariaLabel="绑定手机 + ESP32 节点"
                />
              </div>
              <div>
                <label className="tl-label">微信登录槽位</label>
                <TlSelect
                  value={cloneSlot}
                  onChange={setCloneSlot}
                  options={CLONE_SLOT_OPTIONS}
                  ariaLabel="微信登录槽位"
                />
              </div>
              <div>
                <label className="tl-label">微信客服昵称（也可在 App 内填写）</label>
                <input
                  value={wechatName}
                  onChange={(e) => setWechatName(e.target.value)}
                  placeholder="例如：灵指官方客服-小灵"
                  className="tl-input"
                />
              </div>
              <div>
                <label className="tl-label">客服微信号 (WeChat ID)</label>
                <input
                  value={wechatId}
                  onChange={(e) => setWechatId(e.target.value)}
                  placeholder="例如：touchlink_cs_01"
                  className="tl-input"
                />
              </div>
            </div>

            <div>
              <label className="tl-label">官方客服 Agent 人设与回复原则</label>
              <textarea
                rows={3}
                value={persona}
                onChange={(e) => setPersona(e.target.value)}
                placeholder="描述客服的语气、边界与回答风格..."
                className="tl-textarea"
              />
            </div>

            <div>
              <label className="tl-label">默认打招呼 / 兜底欢迎语</label>
              <input
                value={greeting}
                onChange={(e) => setGreeting(e.target.value)}
                placeholder="例如：您好，欢迎咨询灵指官方客服，请问有什么可以帮您？"
                className="tl-input"
              />
            </div>

            <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
              <div className="sm:col-span-2">
                <label className="tl-label">转人工保护敏感词（逗号分隔）</label>
                <input
                  value={escKeywords}
                  onChange={(e) => setEscKeywords(e.target.value)}
                  placeholder="例如：退款，投诉，人工，发票"
                  className="tl-input"
                />
              </div>
              <div>
                <label className="tl-label">自动巡检间隔 (秒)</label>
                <input
                  type="number"
                  min={10}
                  max={3600}
                  value={pollSec}
                  onChange={(e) => setPollSec(Number(e.target.value || 30))}
                  className="tl-input tabular-nums"
                />
              </div>
            </div>

            <div className="flex items-center justify-between gap-4 rounded-2xl border border-slate-200/90 bg-slate-50/75 px-4 py-3.5">
              <div>
                <div className="text-xs font-bold text-slate-900">启用官方 Agent 自动值守</div>
                <div className="mt-0.5 text-[11px] text-slate-500">开启后按规则与人设自动接待未读客户（敏感词自动转人工）</div>
              </div>
              <TlSwitch checked={autoReply} onChange={setAutoReply} ariaLabel="启用官方 Agent 自动值守" />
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
            <div className="space-y-4">
              <div>
                <div className="flex items-center gap-2 text-sm font-bold text-slate-900">
                  <Sparkles className="h-4 w-4 text-emerald-600" /> 话术规则 &amp; 官方 Agent 在线演练台
                </div>
                <p className="mt-1 text-xs leading-relaxed text-slate-500">
                  正式开启真机值守前，可先模拟任意客户提问，实时验证关键词命中、转人工风控与官方 Agent 回复效果。
                </p>
              </div>

              <div>
                <label className="tl-label">模拟客户昵称</label>
                <input
                  value={simCustomer}
                  onChange={(e) => setSimCustomer(e.target.value)}
                  placeholder="例如：王先生"
                  className="tl-input"
                />
              </div>

              <div>
                <label className="tl-label">客户发来的微信消息</label>
                <textarea
                  rows={3}
                  value={simMsg}
                  onChange={(e) => setSimMsg(e.target.value)}
                  placeholder="输入一句客户发来的微信消息..."
                  className="tl-textarea"
                />
              </div>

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
                      className={`rounded-full px-2.5 py-0.5 text-[10px] font-bold ${
                        simRes.escalate ? 'bg-rose-100 text-rose-700' : 'bg-emerald-100 text-emerald-700'
                      }`}
                    >
                      {simRes.escalate ? '已触发转人工保护' : ACTION_LABELS[simRes.action_type] || simRes.action_type}
                    </span>
                  </div>
                  <div className="rounded-xl border border-emerald-100 bg-white p-3 leading-relaxed text-slate-800 shadow-2xs">
                    {simRes.reply_text}
                  </div>
                  <div className="text-[11px] text-slate-500">判定说明：{simRes.reason}</div>
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {/* TAB 3: External Agent MCP Integration */}
      {subTab === 'mcp' && (
        <div className="space-y-6">
          {/* Live Single-Agent Connection & Runtime Monitor Card */}
          <div className="tl-card rounded-3xl p-6">
            <div className="flex flex-wrap items-start justify-between gap-4">
              <div className="flex items-start gap-3.5">
                <div
                  className={`flex h-11 w-11 shrink-0 items-center justify-center rounded-2xl ring-1 ${
                    agentRt.connection_state === 'running'
                      ? 'bg-cyan-50 text-cyan-700 ring-cyan-200'
                      : agentRt.connection_state === 'online'
                      ? 'bg-emerald-50 text-emerald-700 ring-emerald-200'
                      : agentRt.connection_state === 'idle'
                      ? 'bg-amber-50 text-amber-700 ring-amber-200'
                      : 'bg-slate-100 text-slate-400 ring-slate-200'
                  }`}
                >
                  {agentRt.connection_state === 'running' ? (
                    <Activity className="h-5 w-5 animate-pulse" />
                  ) : (
                    <Radio className="h-5 w-5" />
                  )}
                </div>
                <div>
                  <div className="flex flex-wrap items-center gap-2">
                    <h3 className="text-sm font-bold text-slate-900">
                      {agentRt.bound
                        ? `当前已接入 Agent：${agentRt.agent_name}${agentRt.agent_version ? ` v${agentRt.agent_version}` : ''}`
                        : '当前暂无外部 Agent 接入'}
                    </h3>
                    <span
                      className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-[11px] font-semibold ring-1 ${
                        agentRt.connection_state === 'running'
                          ? 'bg-cyan-50 text-cyan-700 ring-cyan-200'
                          : agentRt.connection_state === 'online'
                          ? 'bg-emerald-50 text-emerald-700 ring-emerald-200'
                          : agentRt.connection_state === 'idle'
                          ? 'bg-amber-50 text-amber-700 ring-amber-200'
                          : 'bg-slate-100 text-slate-600 ring-slate-200'
                      }`}
                    >
                      <span
                        className={`h-1.5 w-1.5 rounded-full ${
                          agentRt.connection_state === 'running'
                            ? 'animate-ping bg-cyan-500'
                            : agentRt.connection_state === 'online'
                            ? 'bg-emerald-500'
                            : agentRt.connection_state === 'idle'
                            ? 'bg-amber-500'
                            : 'bg-slate-400'
                        }`}
                      />
                      {agentRt.connection_state === 'running'
                        ? `运行中 · ${agentRt.current_tool || '执行 MCP 工具'}`
                        : agentRt.connection_state === 'online'
                        ? '已接入 · 在线待命'
                        : agentRt.connection_state === 'idle'
                        ? '已绑定 · 静默待机'
                        : '等待接入'}
                    </span>
                    <span className="inline-flex items-center gap-1 rounded-full bg-slate-100 px-2.5 py-0.5 text-[11px] font-semibold text-slate-700 ring-1 ring-slate-200/80 tabular-nums">
                      <ShieldCheck className="h-3 w-3 text-emerald-600" />
                      单订阅独占配额 {agentRt.slot_used} / {agentRt.slot_limit}
                    </span>
                  </div>
                  <p className="mt-1 text-xs text-slate-500">
                    {agentRt.bound
                      ? '本订阅已由上述 Agent 独占接入；其它 Agent 使用同一密钥尝试接入时将被服务端自动拦截（409），如需更换请先断开释放名额。'
                      : '每个微信客服订阅仅允许同时接入 1 个外部 Agent。将下方 MCP JSON 填入你的 Agent 后，此处将实时显示连接与工具执行状态。'}
                  </p>
                </div>
              </div>

              <div className="flex flex-wrap items-center gap-2">
                <span className="flex items-center gap-1 rounded-xl bg-slate-50 px-2.5 py-1.5 text-[11px] font-medium text-slate-500 ring-1 ring-slate-200/70">
                  <Clock className="h-3 w-3 text-emerald-600" /> 每 4 秒自动同步
                </span>
                <button
                  onClick={() => loadWorkspace()}
                  className="tl-btn-secondary flex items-center gap-1.5 rounded-xl px-3 py-1.5 text-xs"
                >
                  <RefreshCw className="h-3.5 w-3.5" /> 立即刷新
                </button>
                {agentRt.bound && (
                  <button
                    disabled={disconnectingAgent}
                    onClick={handleDisconnectAgent}
                    className="tl-btn-danger flex items-center gap-1.5 rounded-xl px-3.5 py-1.5 text-xs disabled:opacity-50"
                  >
                    <Unplug className="h-3.5 w-3.5" /> {disconnectingAgent ? '断开中...' : '断开并释放名额'}
                  </button>
                )}
              </div>
            </div>

            {/* 4-Column Runtime Telemetry Strip */}
            <div className="mt-5 grid grid-cols-2 gap-3.5 border-t border-slate-100 pt-5 lg:grid-cols-4">
              <div className="rounded-2xl border border-slate-200/80 bg-slate-50/70 p-3.5">
                <div className="text-[11px] font-medium text-slate-500">会话 ID / 来源 IP</div>
                <div className="mt-1 truncate font-mono text-xs font-bold text-slate-900">
                  {agentRt.session_id || '未建立会话'}
                </div>
                <div className="mt-0.5 text-[11px] text-slate-400">IP: {agentRt.client_ip || '—'}</div>
              </div>

              <div className="rounded-2xl border border-slate-200/80 bg-slate-50/70 p-3.5">
                <div className="text-[11px] font-medium text-slate-500">最近活跃 / 接入时间</div>
                <div className="mt-1 text-xs font-bold text-slate-900">
                  {agentRt.bound ? fmtAgo(agentRt.seconds_since_last_seen) : '等待首次握手'}
                </div>
                <div className="mt-0.5 text-[11px] text-slate-400">
                  {agentRt.connected_at ? `接入于 ${fmtTime(agentRt.connected_at)}` : '—'}
                </div>
              </div>

              <div className="rounded-2xl border border-slate-200/80 bg-slate-50/70 p-3.5">
                <div className="text-[11px] font-medium text-slate-500">当前 / 最近执行工具</div>
                <div className="mt-1 truncate font-mono text-xs font-bold text-emerald-800">
                  {agentRt.current_tool || agentRt.last_tool || agentRt.last_method || '暂无调用'}
                </div>
                <div className="mt-0.5 flex items-center gap-2 text-[11px] text-slate-400 tabular-nums">
                  <span>
                    {agentRt.last_status === 'running'
                      ? '正在执行...'
                      : agentRt.last_status === 'error'
                      ? '上次调用异常'
                      : agentRt.last_tool
                      ? '上次执行成功'
                      : '待命'}
                  </span>
                  {agentRt.last_duration_ms > 0 && <span>· {agentRt.last_duration_ms}ms</span>}
                </div>
              </div>

              <div className="rounded-2xl border border-slate-200/80 bg-slate-50/70 p-3.5">
                <div className="text-[11px] font-medium text-slate-500">本会话调用 / 多余接入拦截</div>
                <div className="mt-1 text-xs font-bold tabular-nums text-slate-900">
                  {agentRt.session_call_count} 次工具调用
                  <span className="ml-1.5 font-normal text-slate-400">(累计 {sub.stats?.mcp_calls || 0})</span>
                </div>
                <div className={`mt-0.5 text-[11px] tabular-nums ${agentRt.rejected_attempts > 0 ? 'font-semibold text-amber-700' : 'text-slate-400'}`}>
                  已拦截多余接入：{agentRt.rejected_attempts} 次
                </div>
              </div>
            </div>

            {agentRt.last_error && (
              <div className="mt-3.5 rounded-2xl border border-rose-200 bg-rose-50 px-4 py-2.5 text-xs text-rose-700">
                <strong>最近执行报错：</strong>
                {agentRt.last_error}
              </div>
            )}

            {agentRt.recent_events.length > 0 && (
              <div className="mt-4 rounded-2xl border border-slate-200/80 bg-slate-50/60 p-3.5">
                <div className="mb-2 flex items-center justify-between text-[11px] font-semibold text-slate-600">
                  <span>最近 Agent 接入与运行事件</span>
                  <span className="text-slate-400">实时追踪最近 {Math.min(5, agentRt.recent_events.length)} 条</span>
                </div>
                <div className="space-y-1.5">
                  {agentRt.recent_events.slice(0, 5).map((ev, idx) => (
                    <div
                      key={`${ev.at}-${idx}`}
                      className="flex items-center justify-between gap-3 rounded-xl bg-white px-3 py-2 text-xs ring-1 ring-slate-200/60"
                    >
                      <div className="flex min-w-0 flex-1 items-center gap-2">
                        <span
                          className={`shrink-0 rounded-md px-1.5 py-0.5 text-[10px] font-semibold ${
                            ev.status === 'error'
                              ? 'bg-rose-50 text-rose-700 ring-1 ring-rose-200'
                              : ev.event === 'tool_call'
                              ? 'bg-cyan-50 text-cyan-700 ring-1 ring-cyan-200'
                              : 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200'
                          }`}
                        >
                          {ev.event === 'connected'
                            ? '已接入'
                            : ev.event === 'reconnected'
                            ? '重连'
                            : ev.event === 'tool_call'
                            ? '工具调用'
                            : ev.event === 'rejected'
                            ? '拦截冲突'
                            : ev.event === 'disconnected'
                            ? '已断开'
                            : ev.event === 'token_rotated'
                            ? '重置密钥'
                            : ev.event}
                        </span>
                        {ev.tool && <code className="font-mono text-[11px] font-semibold text-slate-800">{ev.tool}</code>}
                        <span className="truncate text-slate-600">{ev.detail}</span>
                      </div>
                      <div className="flex shrink-0 items-center gap-2 text-[11px] tabular-nums text-slate-400">
                        {ev.duration_ms > 0 && <span>{ev.duration_ms}ms</span>}
                        <span>{fmtTime(ev.at)}</span>
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            )}
          </div>

          <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
            <div className="tl-card space-y-4 rounded-3xl p-6 lg:col-span-7">
              <div className="flex flex-wrap items-start justify-between gap-3">
                <div>
                  <h3 className="text-sm font-bold text-slate-900">接入你自己的智能体（微信客服专属 MCP）</h3>
                  <p className="mt-0.5 text-xs text-slate-500">
                    支持 SuperWagie、Claude Desktop、Cursor、Dify、Coze、OpenClaw 或任意自研 Agent 通过标准 Streamable HTTP MCP 驱动你的手机+ESP32 操作微信客服。每个订阅仅限同时接入 1 个 Agent。
                  </p>
                </div>
                <button
                  onClick={async () => {
                    const res = await api.rotateWeChatCsMcpToken()
                    setFreshMcpToken(res.mcp_token)
                    notify('已签发全新微信客服 MCP 密钥（原 Agent 会话已自动解绑），请立即复制保存！')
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
                    className="flex items-center gap-1 font-semibold text-emerald-700 hover:underline"
                  >
                    <Copy className="h-3 w-3" /> 复制地址
                  </button>
                </div>
                <div className="mt-1 font-mono text-slate-900">{sub.mcp_endpoint}</div>
                <div className="mt-3 text-slate-500">
                  当前密钥前缀：<code className="rounded bg-white px-2 py-0.5 text-slate-900 ring-1 ring-slate-200">{sub.mcp_token_prefix || '未签发'}</code>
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
                        className="rounded-lg bg-emerald-600 px-2.5 py-1 text-[11px] text-white hover:bg-emerald-700"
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
                    <th className="px-5 py-3 font-semibold">客户 / 来源</th>
                    <th className="px-4 py-3 font-semibold">客户消息</th>
                    <th className="px-4 py-3 font-semibold">回复 / 执行结果</th>
                    <th className="px-4 py-3 font-semibold">状态</th>
                    <th className="px-5 py-3 text-right font-semibold">时间</th>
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
        enabled: initial ? initial.enabled : true,
      }
      if (initial) await api.updateWeChatCsRule(initial.id, payload)
      else await api.createWeChatCsRule(payload)
      onSaved()
    } finally {
      setSaving(false)
    }
  }

  return (
    <TlModal
      title={initial ? '编辑话术 / 动作规则' : '新增客户话术 / 动作规则'}
      subtitle="配置关键词触发条件、自动回复话术与常用跟进动作"
      icon={<SlidersHorizontal className="h-4 w-4" />}
      maxWidth="max-w-xl"
      onClose={onClose}
      footer={
        <>
          <button type="button" onClick={onClose} className="tl-btn-secondary rounded-xl px-4 py-2 text-xs">
            取消
          </button>
          <button
            type="button"
            disabled={saving || !name.trim()}
            onClick={submit}
            className="tl-btn-brand rounded-xl px-5 py-2 text-xs disabled:opacity-50"
          >
            {saving ? '保存中...' : '保存规则'}
          </button>
        </>
      }
    >
      <div>
        <label className="tl-label">规则名称 *</label>
        <input
          value={name}
          onChange={(e) => setName(e.target.value)}
          placeholder="例如：物流发货说明 / 发产品画册"
          className="tl-input"
        />
      </div>

      <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-3">
        <div>
          <label className="tl-label">规则类型</label>
          <TlSelect value={ruleType} onChange={setRuleType} options={RULE_TYPE_OPTIONS} ariaLabel="规则类型" />
        </div>
        <div>
          <label className="tl-label">触发动作</label>
          <TlSelect value={actionType} onChange={setActionType} options={ACTION_TYPE_OPTIONS} ariaLabel="触发动作" />
        </div>
        <div>
          <label className="tl-label">优先级 (越高越先匹配)</label>
          <input
            type="number"
            value={priority}
            onChange={(e) => setPriority(Number(e.target.value || 10))}
            className="tl-input tabular-nums"
          />
        </div>
      </div>

      <div>
        <label className="tl-label">触发关键词（用逗号分隔）</label>
        <input
          value={keywordsText}
          onChange={(e) => setKeywordsText(e.target.value)}
          placeholder="例如：多少钱，报价，怎么买"
          className="tl-input"
        />
      </div>

      <div>
        <label className="tl-label">回复话术内容</label>
        <textarea
          rows={4}
          value={replyTemplate}
          onChange={(e) => setReplyTemplate(e.target.value)}
          placeholder="输入命中后自动回复给微信客户的标准话术..."
          className="tl-textarea"
        />
      </div>
    </TlModal>
  )
}
