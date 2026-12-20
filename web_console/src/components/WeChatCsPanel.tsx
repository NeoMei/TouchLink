import { useEffect, useRef, useState } from 'react'
import {
  Activity,
  Bell,
  Bot,
  CheckCircle2,
  Clock,
  Copy,
  Download,
  KeyRound,
  MessageSquare,
  PauseCircle,
  Play,
  PlayCircle,
  Plus,
  Radio,
  RefreshCw,
  Search,
  Send,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  Smartphone,
  Sparkles,
  Tag,
  Terminal,
  Trash2,
  Unplug,
  Upload,
  Users,
  Wrench,
} from 'lucide-react'
import {
  api,
  OperatorRelayConfigResponse,
  OperatorRelayLatestPairingResponse,
  SuperBotsConsentContext,
  SuperBotsGrantStatus,
  WeChatCsAgentRuntime,
  WeChatCsCustomer,
  WeChatCsLog,
  WeChatCsRule,
  WeChatCsWorkspace,
  WeChatManagedDeviceAssignmentStatus,
} from '../api'
import { fmtTime } from '../formatters'
import { TlModal, TlSegmentedTabs, TlSelect, TlSelectOption, TlSwitch } from './UiPrimitives'
import { WeChatManagerRelayCard } from './WeChatManagerRelayCard'
import { WeChatDeviceAssignmentCard } from './WeChatDeviceAssignmentCard'

const PLAN_LABELS: Record<string, string> = {
  trial: '免费体验版',
  tl_svc_wechat_cs_mcp: 'MCP 接入版 (月付)',
  tl_svc_wechat_cs_managed: '官方全托管版 (月付)',
  tl_svc_wechat_cs_pro_year: '企业年付尊享版',
}

const ACTION_LABELS: Record<string, string> = {
  reply_text: '仅回复话术',
  forward_to_group: '回复并转发内部群',
  escalate_human: '登记转人工并静默',
  run_blueprint: '触发指定灵指蓝图',
  tag_customer: '回复并标记客户',
  skip: '策略跳过',
}

const RULE_TYPE_LABELS: Record<string, string> = {
  faq_script: '客户话术问答',
  action_rule: '常用动作规则',
  quick_reply: '快捷回复模板',
}

const MATCH_MODE_LABELS: Record<string, string> = {
  any_keyword: '任意关键词',
  all_keywords: '全部关键词',
  intent_llm: 'AI 语义意图',
}

const MSG_TYPE_LABELS: Record<string, string> = {
  text: '文本',
  image: '图片',
  voice: '语音',
  file: '文件',
  miniprogram: '小程序',
  card: '卡片/链接',
  quote: '引用回复',
}

const LOG_STATUS_LABELS: Record<string, { label: string; cls: string }> = {
  replied: { label: '已回复', cls: 'bg-emerald-50 text-emerald-700' },
  ui_displayed: { label: '界面已显示', cls: 'bg-emerald-50 text-emerald-700' },
  accepted: { label: '接口已受理', cls: 'bg-cyan-50 text-cyan-700' },
  escalated: { label: '已转人工', cls: 'bg-rose-50 text-rose-700' },
  skipped_takeover: { label: '人工静默跳过', cls: 'bg-amber-50 text-amber-700' },
  skipped_duplicate: { label: '防重跳过', cls: 'bg-slate-100 text-slate-600' },
  cancelled_stale: { label: '绑定变更失效', cls: 'bg-amber-50 text-amber-700' },
  send_unknown: { label: '结果未知待核查', cls: 'bg-amber-100 text-amber-800' },
  takeover_enabled: { label: '人工接管', cls: 'bg-rose-50 text-rose-700' },
  takeover_released: { label: '释放接管', cls: 'bg-emerald-50 text-emerald-700' },
  device_offline: { label: '设备离线暂停', cls: 'bg-slate-200 text-slate-700' },
  device_online: { label: '设备重连待核对', cls: 'bg-cyan-50 text-cyan-700' },
  mcp_executed: { label: 'MCP 执行', cls: 'bg-cyan-50 text-cyan-700' },
  failed: { label: '失败', cls: 'bg-rose-50 text-rose-700' },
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

const MATCH_MODE_OPTIONS: TlSelectOption<'any_keyword' | 'all_keywords' | 'intent_llm'>[] = [
  { value: 'any_keyword', label: '命中任一关键词', description: '客户消息包含任意一个关键词即触发' },
  { value: 'all_keywords', label: '同时命中全部关键词', description: '消息需同时包含所有列出的关键词才触发' },
  { value: 'intent_llm', label: 'AI 语义意图匹配', description: '由云端大模型理解客户意图并路由至本规则' },
]

const ACTION_TYPE_OPTIONS: TlSelectOption<WeChatCsRule['action_type']>[] = [
  { value: 'reply_text', label: '仅回复话术', description: '直接发送预设回复给当前微信客户' },
  { value: 'escalate_human', label: '登记转人工并静默', description: '加入人工接管静默列表并推送 Webhook/邮件告警' },
  { value: 'forward_to_group', label: '回复并转发内部群', description: '回复客户后自动将线索转发至指定微信内部群' },
  { value: 'run_blueprint', label: '触发指定灵指蓝图', description: '自动派发关联的灵指任务蓝图到真机执行' },
  { value: 'tag_customer', label: '回复并标记客户', description: '发送话术并为该客户持久打上业务标签' },
]

const SIM_MSG_TYPE_OPTIONS: TlSelectOption<string>[] = [
  { value: 'text', label: '文本消息' },
  { value: 'image', label: '图片 / 截图' },
  { value: 'voice', label: '语音消息' },
  { value: 'file', label: '文件' },
  { value: 'miniprogram', label: '小程序 / 卡片' },
]

function splitTokens(raw: string): string[] {
  return raw
    .split(/[,，\n]/)
    .map((x) => x.trim())
    .filter(Boolean)
}

export function WeChatCsPanel({
  onGoSubscribe,
  onOpenReplay,
  notify,
  userId = '',
  superbotsCode = '',
  onClearSuperBotsCode,
  managerSubscriptionId = '',
  onSelectManagerSubscription,
}: {
  onGoSubscribe: () => void
  onOpenReplay: (taskId: string) => void
  notify: (msg: string) => void
  userId?: string
  superbotsCode?: string
  onClearSuperBotsCode?: () => void
  managerSubscriptionId?: string
  onSelectManagerSubscription?: (subId: string) => void
}) {
  const subStorageKey = userId ? `tl_wechat_cs_selected_sub:${userId}` : ''
  const [ws, setWs] = useState<WeChatCsWorkspace | null>(null)
  const [selectedSubId, setSelectedSubId] = useState(() => {
    if (managerSubscriptionId) return managerSubscriptionId
    if (subStorageKey) return sessionStorage.getItem(subStorageKey) || ''
    return ''
  })
  const [loading, setLoading] = useState(true)
  const [loadErr, setLoadErr] = useState('')
  const [subTab, setSubTab] = useState<'rules' | 'config' | 'customers' | 'mcp' | 'logs'>('rules')
  const [freshMcpToken, setFreshMcpToken] = useState('')
  const [showNewInstanceModal, setShowNewInstanceModal] = useState(false)
  const [sbStatus, setSbStatus] = useState<SuperBotsGrantStatus | null>(null)
  const [managedDeviceStatus, setManagedDeviceStatus] = useState<WeChatManagedDeviceAssignmentStatus | null>(null)
  const [showSuperBotsModal, setShowSuperBotsModal] = useState(() => Boolean(superbotsCode))
  const [revokingSuperBots, setRevokingSuperBots] = useState(false)
  const [managerRelayCfg, setManagerRelayCfg] = useState<OperatorRelayConfigResponse | null>(null)
  const [managerLatestPairing, setManagerLatestPairing] = useState<OperatorRelayLatestPairingResponse | null>(null)
  const [managerLoading, setManagerLoading] = useState(false)
  const [managerTargetError, setManagerTargetError] = useState('')
  const [managerHighlighted, setManagerHighlighted] = useState(false)
  const [hydratedSubId, setHydratedSubId] = useState('')
  const selectedSubIdRef = useRef(selectedSubId)
  selectedSubIdRef.current = selectedSubId
  const activeSubIdRef = useRef(selectedSubId)
  const hydratedSubIdRef = useRef('')
  const instanceEpochRef = useRef(0)
  const foregroundReqSeqRef = useRef(0)
  const pendingForegroundSeqRef = useRef<number | null>(null)
  const silentReqSeqRef = useRef(0)
  const managerReqSeqRef = useRef(0)
  const pendingManagerReqRef = useRef<{ seq: number; subId: string; epoch: number } | null>(null)
  const sbStatusReqSeqRef = useRef(0)
  const managedStatusReqSeqRef = useRef(0)
  const managerCardRef = useRef<HTMLDivElement | null>(null)
  const scrolledMgrSubRef = useRef('')
  const logsReqSeqRef = useRef(0)
  const saveSeqRef = useRef(0)
  const rotateTokenSeqRef = useRef(0)
  const disconnectSeqRef = useRef(0)
  const revokeSeqRef = useRef(0)
  const simReqSeqRef = useRef(0)

  // Config draft state
  const [accountLabel, setAccountLabel] = useState('')
  const [mode, setMode] = useState<'official_agent' | 'external_mcp' | 'hybrid'>('hybrid')
  const [externalReplyOnly, setExternalReplyOnly] = useState(false)
  const [boundDevId, setBoundDevId] = useState('')
  const [wechatName, setWechatName] = useState('')
  const [wechatId, setWechatId] = useState('')
  const [cloneSlot, setCloneSlot] = useState<'primary' | 'clone'>('primary')
  const [persona, setPersona] = useState('')
  const [greeting, setGreeting] = useState('')
  const [escKeywords, setEscKeywords] = useState('')
  const [escWebhook, setEscWebhook] = useState('')
  const [escEmail, setEscEmail] = useState('')
  const [pollSec, setPollSec] = useState(30)
  const [autoReply, setAutoReply] = useState(false)
  // Working hours draft
  const [whEnabled, setWhEnabled] = useState(false)
  const [whStart, setWhStart] = useState('09:00')
  const [whEnd, setWhEnd] = useState('21:00')
  const [whOffReply, setWhOffReply] = useState('')
  // Group CS draft
  const [grpEnabled, setGrpEnabled] = useState(false)
  const [grpWhitelist, setGrpWhitelist] = useState('')
  const [grpMentionOnly, setGrpMentionOnly] = useState(true)
  const [grpMentionNames, setGrpMentionNames] = useState('')
  const [savingCfg, setSavingCfg] = useState(false)

  // Simulator state
  const [simCustomer, setSimCustomer] = useState('王先生')
  const [simMsg, setSimMsg] = useState('你们这套硬件多少钱？需要 root 吗？')
  const [simIsGroup, setSimIsGroup] = useState(false)
  const [simMsgType, setSimMsgType] = useState('text')
  const [simBusy, setSimBusy] = useState(false)
  const [simRes, setSimRes] = useState<{
    reply_text: string
    matched_rule_name: string
    action_type: string
    escalate: boolean
    source: string
    reason: string
  } | null>(null)

  // Rule modals
  const [showRuleModal, setShowRuleModal] = useState(false)
  const [editingRule, setEditingRule] = useState<WeChatCsRule | null>(null)
  const [showImportModal, setShowImportModal] = useState(false)
  const [disconnectingAgent, setDisconnectingAgent] = useState(false)

  // Customers / Takeover queue state
  const [custOnlyTakeover, setCustOnlyTakeover] = useState(false)
  const [custQuery, setCustQuery] = useState('')
  const [showAddCustModal, setShowAddCustModal] = useState(false)
  const [editingCust, setEditingCust] = useState<WeChatCsCustomer | null>(null)

  // Paginated Logs state
  const [logItems, setLogItems] = useState<WeChatCsLog[]>([])
  const [logTotal, setLogTotal] = useState(0)
  const [logPage, setLogPage] = useState(1)
  const [logStatusFilter, setLogStatusFilter] = useState('')
  const [logActorFilter, setLogActorFilter] = useState('')
  const [logQuery, setLogQuery] = useState('')
  const [logsLoading, setLogsLoading] = useState(false)
  const LOG_PAGE_SIZE = 20

  const applyConfigFromSubscription = (s: WeChatCsWorkspace['subscription']) => {
    setAccountLabel(s.account_label || s.wechat_account_name || '')
    setMode(s.mode)
    setExternalReplyOnly(Boolean(s.external_reply_only))
    setBoundDevId(s.bound_device_id)
    setWechatName(s.wechat_account_name)
    setWechatId(s.wechat_id)
    setCloneSlot(s.wechat_clone_slot)
    setPersona(s.agent_persona)
    setGreeting(s.greeting_text)
    setEscKeywords((s.escalation_keywords || []).join('，'))
    setEscWebhook(s.escalation_notify_webhook || '')
    setEscEmail(s.escalation_notify_email || '')
    setPollSec(s.poll_interval_sec || 30)
    setAutoReply(Boolean(s.auto_reply_enabled))
    const wh = s.working_hours
    setWhEnabled(Boolean(wh?.enabled))
    setWhStart(wh?.start || '09:00')
    setWhEnd(wh?.end || '21:00')
    setWhOffReply(wh?.off_hours_reply || '您好，当前为非工作时间，我们已记录您的问题，工作时间第一时间为您处理。')
    const gc = s.group_cs
    setGrpEnabled(Boolean(gc?.enabled))
    setGrpWhitelist((gc?.whitelist_groups || []).join('，'))
    setGrpMentionOnly(gc?.reply_on_mention_only ?? true)
    setGrpMentionNames((gc?.bot_mention_names || []).join('，'))
  }

  const refreshInstanceSideStatuses = (effectiveSubId: string) => {
    if (!effectiveSubId) return
    const reqEpoch = instanceEpochRef.current
    const sbSeq = ++sbStatusReqSeqRef.current
    const mdSeq = ++managedStatusReqSeqRef.current
    api
      .getSuperBotsStatus(effectiveSubId)
      .then((res) => {
        if (
          instanceEpochRef.current === reqEpoch &&
          sbStatusReqSeqRef.current === sbSeq &&
          activeSubIdRef.current === effectiveSubId &&
          res.subscription_id === effectiveSubId
        ) {
          setSbStatus(res)
        }
      })
      .catch(() => {})
    api
      .getManagedDeviceAssignmentStatus(effectiveSubId)
      .then((res) => {
        if (
          instanceEpochRef.current === reqEpoch &&
          managedStatusReqSeqRef.current === mdSeq &&
          activeSubIdRef.current === effectiveSubId &&
          res.subscription_id === effectiveSubId
        ) {
          setManagedDeviceStatus(res)
        }
      })
      .catch(() => {
        if (
          instanceEpochRef.current === reqEpoch &&
          managedStatusReqSeqRef.current === mdSeq &&
          activeSubIdRef.current === effectiveSubId
        ) {
          setManagedDeviceStatus((prev) => (prev && prev.subscription_id === effectiveSubId ? prev : null))
        }
      })
  }

  const switchInstance = (nextSubId: string) => {
    instanceEpochRef.current += 1
    activeSubIdRef.current = nextSubId
    selectedSubIdRef.current = nextSubId
    hydratedSubIdRef.current = ''
    foregroundReqSeqRef.current += 1
    pendingForegroundSeqRef.current = null
    silentReqSeqRef.current += 1
    managedStatusReqSeqRef.current += 1
    sbStatusReqSeqRef.current += 1
    managerReqSeqRef.current += 1
    pendingManagerReqRef.current = null
    logsReqSeqRef.current += 1
    saveSeqRef.current += 1
    rotateTokenSeqRef.current += 1
    disconnectSeqRef.current += 1
    revokeSeqRef.current += 1
    simReqSeqRef.current += 1
    setHydratedSubId('')
    setSelectedSubId(nextSubId)
    setManagedDeviceStatus(null)
    setSbStatus(null)
    setManagerRelayCfg(null)
    setManagerLatestPairing(null)
    setManagerLoading(false)
    setManagerTargetError('')
    setManagerHighlighted(false)
    setFreshMcpToken('')
    setSavingCfg(false)
    setDisconnectingAgent(false)
    setRevokingSuperBots(false)
    setSimBusy(false)
    setSimRes(null)
    setLogsLoading(false)
    setLogItems([])
    setLogTotal(0)
    setLogPage(1)
  }

  const loadManagerState = async (targetSubId: string, silent = false, skipIfInFlight = silent) => {
    if (!targetSubId) {
      if (!activeSubIdRef.current) {
        managerReqSeqRef.current += 1
        pendingManagerReqRef.current = null
        setManagerRelayCfg(null)
        setManagerLatestPairing(null)
        setManagerLoading(false)
      }
      return
    }
    if (activeSubIdRef.current !== targetSubId || selectedSubIdRef.current !== targetSubId) {
      return
    }
    const reqEpoch = instanceEpochRef.current
    const inFlight = pendingManagerReqRef.current
    if (skipIfInFlight && inFlight && inFlight.subId === targetSubId && inFlight.epoch === reqEpoch) {
      return
    }
    const seq = ++managerReqSeqRef.current
    pendingManagerReqRef.current = { seq, subId: targetSubId, epoch: reqEpoch }
    const isCurrentRequest = () =>
      seq === managerReqSeqRef.current &&
      instanceEpochRef.current === reqEpoch &&
      activeSubIdRef.current === targetSubId &&
      selectedSubIdRef.current === targetSubId
    if (!silent) {
      setManagerLoading(true)
    }
    try {
      const [cfgRes, pairRes] = await Promise.all([
        api.getOperatorRelayConfig(targetSubId),
        api.getLatestOperatorPairing(targetSubId),
      ])
      if (!isCurrentRequest()) {
        return
      }
      if (cfgRes.subscription_id !== targetSubId || pairRes.subscription_id !== targetSubId) {
        setManagerRelayCfg(null)
        setManagerLatestPairing(null)
        setManagerTargetError('当前客服与客户经理配置不一致，已暂停操作以防串号。')
        return
      }
      setManagerRelayCfg(cfgRes)
      setManagerLatestPairing(pairRes)
      setManagerTargetError('')
    } catch {
      if (!isCurrentRequest()) {
        return
      }
      setManagerRelayCfg(null)
      setManagerLatestPairing(null)
      if (!silent) {
        setManagerTargetError('无法读取该客服实例的客户经理配置，已暂停操作。')
      }
    } finally {
      if (isCurrentRequest()) {
        pendingManagerReqRef.current = null
        setManagerLoading(false)
      }
    }
  }

  const loadWorkspace = async (silent = false, targetSubId = selectedSubIdRef.current) => {
    const requestedSubId = targetSubId
    if (requestedSubId !== activeSubIdRef.current) {
      return
    }
    if (silent) {
      if (pendingForegroundSeqRef.current !== null) return
      if (!requestedSubId || hydratedSubIdRef.current !== requestedSubId || activeSubIdRef.current !== requestedSubId) {
        return
      }
      const silentSeq = ++silentReqSeqRef.current
      const silentEpoch = instanceEpochRef.current
      try {
        const data = await api.getWeChatCs(requestedSubId)
        if (silentReqSeqRef.current !== silentSeq || instanceEpochRef.current !== silentEpoch) return
        if (pendingForegroundSeqRef.current !== null) return
        const effectiveSubId = data.subscription?.id || requestedSubId
        if (
          activeSubIdRef.current !== requestedSubId ||
          effectiveSubId !== activeSubIdRef.current ||
          hydratedSubIdRef.current !== effectiveSubId
        ) {
          return
        }
        setWs(data)
        refreshInstanceSideStatuses(effectiveSubId)
        loadManagerState(effectiveSubId, true)
        if (data.new_mcp_token) setFreshMcpToken(data.new_mcp_token)
      } catch {
      }
      return
    }

    const fgSeq = ++foregroundReqSeqRef.current
    const fgEpoch = instanceEpochRef.current
    silentReqSeqRef.current += 1
    pendingForegroundSeqRef.current = fgSeq
    setLoading(true)
    setLoadErr('')
    setManagerTargetError('')
    try {
      const data = await api.getWeChatCs(requestedSubId)
      if (foregroundReqSeqRef.current !== fgSeq || instanceEpochRef.current !== fgEpoch) return
      const loadedId = data.subscription?.id || ''
      if (requestedSubId && loadedId !== requestedSubId) {
        hydratedSubIdRef.current = ''
        setHydratedSubId('')
        setManagerRelayCfg(null)
        setManagerLatestPairing(null)
        setManagerTargetError('未找到指定的客服实例，已禁止操作以防误改其他客服。')
        setLoadErr('未找到指定的客服实例，已禁止操作以防误改其他客服。')
        return
      }
      const effectiveSubId = loadedId || requestedSubId
      if (
        requestedSubId &&
        activeSubIdRef.current &&
        activeSubIdRef.current !== requestedSubId &&
        effectiveSubId !== activeSubIdRef.current
      ) {
        return
      }
      if (effectiveSubId) {
        activeSubIdRef.current = effectiveSubId
        selectedSubIdRef.current = effectiveSubId
        hydratedSubIdRef.current = effectiveSubId
        setHydratedSubId(effectiveSubId)
      }
      setWs(data)
      if (loadedId) {
        selectedSubIdRef.current = loadedId
        setSelectedSubId(loadedId)
        if (subStorageKey) sessionStorage.setItem(subStorageKey, loadedId)
      }
      refreshInstanceSideStatuses(effectiveSubId)
      if (effectiveSubId) {
        loadManagerState(effectiveSubId, false)
      }
      if (
        managerSubscriptionId &&
        loadedId === managerSubscriptionId &&
        scrolledMgrSubRef.current !== managerSubscriptionId
      ) {
        scrolledMgrSubRef.current = managerSubscriptionId
        setManagerHighlighted(true)
        setTimeout(() => {
          managerCardRef.current?.scrollIntoView({ behavior: 'smooth', block: 'center' })
        }, 80)
      }
      if (data.new_mcp_token) setFreshMcpToken(data.new_mcp_token)
      applyConfigFromSubscription(data.subscription)
    } catch (e: any) {
      if (foregroundReqSeqRef.current !== fgSeq || instanceEpochRef.current !== fgEpoch) return
      const msg = e.message || '加载微信客服工作台失败'
      if (managerSubscriptionId) {
        setManagerRelayCfg(null)
        setManagerLatestPairing(null)
        setManagerTargetError('未找到链接指定的客服实例，或当前登录账号无权查看该实例，已禁止操作以防误改其他客服。')
      } else if (requestedSubId && subStorageKey && sessionStorage.getItem(subStorageKey) === requestedSubId) {
        sessionStorage.removeItem(subStorageKey)
        switchInstance('')
        loadWorkspace(false, '')
        return
      }
      setLoadErr(msg)
      notify(msg)
    } finally {
      if (pendingForegroundSeqRef.current === fgSeq && instanceEpochRef.current === fgEpoch) {
        pendingForegroundSeqRef.current = null
        setLoading(false)
      }
    }
  }

  const loadLogs = async (page = logPage, targetSubId = selectedSubId) => {
    const reqSubId = targetSubId || activeSubIdRef.current
    const reqSeq = ++logsReqSeqRef.current
    const reqEpoch = instanceEpochRef.current
    setLogsLoading(true)
    try {
      const res = await api.listWeChatCsLogs({
        subscription_id: reqSubId,
        page,
        page_size: LOG_PAGE_SIZE,
        status: logStatusFilter,
        actor: logActorFilter,
        q: logQuery,
      })
      if (
        logsReqSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        (reqSubId && activeSubIdRef.current && activeSubIdRef.current !== reqSubId)
      ) {
        return
      }
      setLogItems(res.items)
      setLogTotal(res.total)
      setLogPage(res.page)
    } catch (e: any) {
      if (
        logsReqSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        (reqSubId && activeSubIdRef.current && activeSubIdRef.current !== reqSubId)
      ) {
        return
      }
      notify(e.message || '加载日志失败')
    } finally {
      if (logsReqSeqRef.current === reqSeq && instanceEpochRef.current === reqEpoch) {
        setLogsLoading(false)
      }
    }
  }

  useEffect(() => {
    const storedSubId = subStorageKey ? sessionStorage.getItem(subStorageKey) || '' : ''
    const nextTarget = managerSubscriptionId || selectedSubIdRef.current || storedSubId
    if (managerSubscriptionId && selectedSubIdRef.current !== managerSubscriptionId) {
      switchInstance(managerSubscriptionId)
    }
    loadWorkspace(false, nextTarget)
  }, [userId, managerSubscriptionId])

  useEffect(() => {
    if (superbotsCode) {
      setShowSuperBotsModal(true)
    }
  }, [superbotsCode])

  useEffect(() => {
    if (subTab === 'logs') {
      loadLogs(1, selectedSubId)
    }
  }, [subTab, logStatusFilter, logActorFilter, selectedSubId])

  useEffect(() => {
    if (subTab !== 'mcp' || !selectedSubId || hydratedSubId !== selectedSubId) return
    const timer = setInterval(() => {
      loadWorkspace(true, selectedSubIdRef.current)
    }, 4000)
    return () => clearInterval(timer)
  }, [subTab, selectedSubId, hydratedSubId])

  const saveConfig = async (override?: Record<string, any>) => {
    const targetSubId = selectedSubId || ws?.subscription?.id || ''
    if (
      !targetSubId ||
      pendingForegroundSeqRef.current !== null ||
      hydratedSubIdRef.current !== targetSubId ||
      activeSubIdRef.current !== targetSubId ||
      ws?.subscription?.id !== targetSubId
    ) {
      notify('正在切换客服实例，请等待配置加载完成后再保存')
      return
    }
    const reqSeq = ++saveSeqRef.current
    const reqEpoch = instanceEpochRef.current
    setSavingCfg(true)
    try {
      await api.updateWeChatCsConfig(
        {
          account_label: accountLabel,
          mode,
          external_reply_only: externalReplyOnly,
          bound_device_id: boundDevId,
          wechat_account_name: wechatName,
          wechat_id: wechatId,
          wechat_clone_slot: cloneSlot,
          agent_persona: persona,
          greeting_text: greeting,
          escalation_keywords: splitTokens(escKeywords),
          escalation_notify_webhook: escWebhook,
          escalation_notify_email: escEmail,
          poll_interval_sec: pollSec,
          auto_reply_enabled: autoReply,
          working_hours: {
            enabled: whEnabled,
            start: whStart,
            end: whEnd,
            timezone: 'Asia/Shanghai',
            off_hours_reply: whOffReply,
          },
          group_cs: {
            enabled: grpEnabled,
            whitelist_groups: splitTokens(grpWhitelist),
            reply_on_mention_only: grpMentionOnly,
            bot_mention_names: splitTokens(grpMentionNames),
          },
          ...override,
        },
        targetSubId,
      )
      if (
        saveSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        activeSubIdRef.current !== targetSubId
      ) {
        return
      }
      notify('微信客服配置已保存')
      loadWorkspace(false, targetSubId)
    } catch (e: any) {
      if (
        saveSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        activeSubIdRef.current !== targetSubId
      ) {
        return
      }
      notify(e.message || '保存失败')
    } finally {
      if (saveSeqRef.current === reqSeq && instanceEpochRef.current === reqEpoch) {
        setSavingCfg(false)
      }
    }
  }

  const runLivePatrol = async (dryRun: boolean) => {
    const targetSubId = selectedSubId || ws?.subscription?.id || ''
    const reqEpoch = instanceEpochRef.current
    try {
      const res = await api.runWeChatCsNow(dryRun, 3, targetSubId)
      if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
      notify(res.message)
      onOpenReplay(res.task_id)
    } catch (e: any) {
      if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
      notify(e.message || '触发失败')
    }
  }

  const handleExportRules = async () => {
    const targetSubId = selectedSubId || ws?.subscription?.id || ''
    const reqEpoch = instanceEpochRef.current
    try {
      const data = await api.exportWeChatCsRules(targetSubId)
      if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
      const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json;charset=utf-8' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = `wechat-cs-rules-${new Date().toISOString().slice(0, 10)}.json`
      a.click()
      URL.revokeObjectURL(url)
      notify(`已导出 ${data.rules.length} 条规则`)
    } catch (e: any) {
      if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
      notify(e.message || '导出规则失败')
    }
  }

  const handleExportLogsCsv = async () => {
    const targetSubId = selectedSubId || ws?.subscription?.id || ''
    const reqEpoch = instanceEpochRef.current
    try {
      const blob = await api.downloadWeChatCsLogsCsv({
        subscription_id: targetSubId,
        status: logStatusFilter,
        actor: logActorFilter,
        q: logQuery,
      })
      if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = `wechat-cs-logs-${new Date().toISOString().slice(0, 10)}.csv`
      a.click()
      URL.revokeObjectURL(url)
      notify('已导出客服接待日志 CSV')
    } catch (e: any) {
      if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
      notify(e.message || '导出 CSV 失败')
    }
  }

  if (loading && !ws) {
    return <div className="tl-card rounded-3xl p-8 text-center text-sm text-slate-400">正在加载官方微信智能客服工作台...</div>
  }
  if (!ws) {
    return (
      <div className="space-y-4">
        {managerSubscriptionId && (
          <WeChatManagerRelayCard
            ref={managerCardRef}
            subscriptionId=""
            customerServiceName="未匹配"
            isOwnedInstance={false}
            requestedSubId={managerSubscriptionId}
            targetError={managerTargetError || '未找到链接指定的客服实例，或当前登录账号无权查看该实例，已禁止操作以防误改其他客服。'}
            configData={null}
            latestPairingData={null}
            loading={false}
            highlighted={true}
            onUpdated={() => loadWorkspace(false, managerSubscriptionId)}
            notify={notify}
          />
        )}
        <div className="tl-card flex flex-col items-center justify-center gap-3 rounded-3xl p-10 text-center">
          <div className="text-sm font-semibold text-slate-800">微信客服工作台加载失败</div>
          <div className="text-xs text-slate-500">{loadErr || '请检查后端服务状态后重试'}</div>
          <button onClick={() => loadWorkspace(false, managerSubscriptionId || selectedSubIdRef.current)} className="tl-btn-brand mt-1 rounded-xl px-4 py-2 text-xs">
            重新加载
          </button>
        </div>
      </div>
    )
  }

  const sub = ws.subscription
  const customers = ws.customers || []
  const takeoverCount = customers.filter((c) => c.human_takeover).length
  const filteredCustomers = customers.filter((c) => {
    if (custOnlyTakeover && !c.human_takeover) return false
    if (custQuery.trim()) {
      const q = custQuery.trim().toLowerCase()
      const hitName = c.customer_name.toLowerCase().includes(q)
      const hitReason = (c.takeover_reason || '').toLowerCase().includes(q)
      const hitTag = (c.tags || []).some((t) => t.toLowerCase().includes(q))
      return hitName || hitReason || hitTag
    }
    return true
  })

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
    const targetSubId = effectiveCardSubId
    if (!isFormReady || !targetSubId) return
    const reqSeq = ++disconnectSeqRef.current
    const reqEpoch = instanceEpochRef.current
    setDisconnectingAgent(true)
    try {
      const res = await api.disconnectWeChatCsAgent(targetSubId)
      if (
        disconnectSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        activeSubIdRef.current !== targetSubId
      ) {
        return
      }
      notify(res.message)
      loadWorkspace(false, targetSubId)
    } catch (e: any) {
      if (
        disconnectSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        activeSubIdRef.current !== targetSubId
      ) {
        return
      }
      notify(e.message || '断开 Agent 失败')
    } finally {
      if (disconnectSeqRef.current === reqSeq && instanceEpochRef.current === reqEpoch) {
        setDisconnectingAgent(false)
      }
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
      label: '未绑定专属手机（请先绑定）',
      description: '确定性路由要求绑定专属手机设备，离线时不换机',
      badge: '待绑定',
      badgeTone: 'slate',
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

  const instances = ws.instances && ws.instances.length > 0 ? ws.instances : [sub]
  const totalLogPages = Math.max(1, Math.ceil(logTotal / LOG_PAGE_SIZE))
  const effectiveCardSubId = selectedSubId || sub.id
  const scopedSbStatus =
    sbStatus && sbStatus.subscription_id === effectiveCardSubId
      ? sbStatus
      : null
  const renderEpoch = instanceEpochRef.current
  const isFormReady = Boolean(
    effectiveCardSubId && hydratedSubId === effectiveCardSubId && sub.id === effectiveCardSubId,
  )
  const scopedManagedStatus =
    managedDeviceStatus && managedDeviceStatus.subscription_id === effectiveCardSubId
      ? managedDeviceStatus
      : null
  const assignmentConfigKey = [
    effectiveCardSubId,
    sub.id,
    sub.account_label || '',
    sub.bound_device_id || '',
    sub.wechat_id || '',
    sub.wechat_account_name || '',
    sub.wechat_clone_slot || 'primary',
    String(sub.binding_version || 1),
    sub.mode,
    String(Boolean(sub.external_reply_only)),
    sbStatus?.subscription_id === effectiveCardSubId ? String(Boolean(sbStatus.authorized)) : '',
    sbStatus?.subscription_id === effectiveCardSubId ? sbStatus.grant?.id || '' : '',
    accountLabel,
    boundDevId,
    wechatId,
    wechatName,
    cloneSlot,
    mode,
    String(externalReplyOnly),
  ].join('|')

  const hasUnsavedSyncConfig = Boolean(
    isFormReady &&
      ((boundDevId || '') !== (sub.bound_device_id || '') ||
        (wechatId || '') !== (sub.wechat_id || '') ||
        (wechatName || '') !== (sub.wechat_account_name || '') ||
        (cloneSlot || 'primary') !== (sub.wechat_clone_slot || 'primary') ||
        mode !== sub.mode ||
        externalReplyOnly !== Boolean(sub.external_reply_only)),
  )
  const savedDeviceObj = ws.devices.find((d) => d.id === sub.bound_device_id)
  const savedDeviceName = sub.bound_device_id
    ? savedDeviceObj?.model_name || sub.bound_device_model
      ? `${savedDeviceObj?.model_name || sub.bound_device_model} (${sub.bound_device_id})`
      : sub.bound_device_id
    : '未绑定手机'
  const savedModeLabel =
    sub.mode === 'official_agent'
      ? '官方 Agent 全托管'
      : sub.mode === 'external_mcp'
      ? '仅自有 Agent (MCP)'
      : '官方 + MCP 混合'
  const savedSlotLabel = (sub.wechat_clone_slot || 'primary') === 'clone' ? '微信双开分身' : '主微信'
  const savedReplyLabel = sub.external_reply_only ? '仅外部接待' : '允许官方回复'
  const savedWechatLabel = `${sub.wechat_account_name || '未填昵称'} / ${sub.wechat_id || '未填微信号'}`
  const savedSyncTargetSummary = `已保存目标：设备 ${savedDeviceName} · 微信 ${savedWechatLabel} · 槽位 ${savedSlotLabel} · ${savedModeLabel}（${savedReplyLabel}）`

  const handleRevokeSuperBots = async () => {
    const targetSubId = effectiveCardSubId
    if (!isFormReady || !targetSubId) return
    const reqSeq = ++revokeSeqRef.current
    const reqEpoch = instanceEpochRef.current
    setRevokingSuperBots(true)
    try {
      await api.revokeSuperBotsGrant(targetSubId)
      if (
        revokeSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        activeSubIdRef.current !== targetSubId
      ) {
        return
      }
      notify('已撤销 SuperBots 微信客服授权')
      await loadWorkspace(false, targetSubId)
    } catch (e: any) {
      if (
        revokeSeqRef.current !== reqSeq ||
        instanceEpochRef.current !== reqEpoch ||
        activeSubIdRef.current !== targetSubId
      ) {
        return
      }
      notify(e.message || '撤销 SuperBots 授权失败')
    } finally {
      if (revokeSeqRef.current === reqSeq && instanceEpochRef.current === reqEpoch) {
        setRevokingSuperBots(false)
      }
    }
  }

  return (
    <div className="space-y-6">
      {superbotsCode && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-emerald-200 bg-emerald-50/90 px-4 py-3 text-xs text-emerald-950">
          <div className="flex flex-wrap items-center gap-2">
            <ShieldCheck className="h-4 w-4 text-emerald-600" />
            <span>
              待处理 SuperBots 微信客服接入授权，核对码：<code className="rounded bg-white px-2 py-0.5 font-mono font-bold ring-1 ring-emerald-200">{superbotsCode}</code>
            </span>
          </div>
          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={() => setShowSuperBotsModal(true)}
              className="tl-btn-brand rounded-xl px-3.5 py-1.5 text-xs"
            >
              打开确认授权框
            </button>
            {onClearSuperBotsCode && (
              <button
                type="button"
                onClick={onClearSuperBotsCode}
                className="tl-btn-secondary rounded-xl px-3 py-1.5 text-xs"
              >
                忽略
              </button>
            )}
          </div>
        </div>
      )}
      {/* Multi-Instance Switcher Bar (1 Account Instance = 1 Exclusive External Agent) */}
      <div className="tl-card flex flex-wrap items-center justify-between gap-3 rounded-2xl px-4 py-3">
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-xs font-bold text-slate-700">客服账号实例 ({instances.length})</span>
          {instances.map((inst) => {
            const active = inst.id === effectiveCardSubId
            const rt = inst.agent_runtime
            const label = inst.account_label || inst.wechat_account_name || inst.id
            return (
              <button
                key={inst.id}
                type="button"
                onClick={() => {
                  switchInstance(inst.id)
                  if (subStorageKey) sessionStorage.setItem(subStorageKey, inst.id)
                  if (managerSubscriptionId) {
                    onSelectManagerSubscription?.(inst.id)
                  } else {
                    loadWorkspace(false, inst.id)
                  }
                }}
                className={`flex items-center gap-2 rounded-xl border px-3 py-1.5 text-xs transition ${
                  active
                    ? 'border-emerald-500 bg-emerald-50 font-semibold text-emerald-900 ring-1 ring-emerald-200'
                    : 'border-slate-200 bg-white text-slate-700 hover:bg-slate-50'
                }`}
              >
                <span
                  className={`h-2 w-2 rounded-full ${
                    inst.bound_device_online ? 'bg-emerald-500' : 'bg-slate-300'
                  }`}
                />
                <span>{label}</span>
                <span className="rounded bg-slate-100 px-1.5 py-0.5 text-[10px] text-slate-600">
                  {inst.wechat_clone_slot === 'clone' ? '分身' : '主微信'}
                </span>
                {rt?.bound && (
                  <span className="rounded bg-cyan-50 px-1.5 py-0.5 text-[10px] text-cyan-700">
                    {rt.agent_name || 'Agent 1/1'}
                  </span>
                )}
              </button>
            )
          })}
        </div>
        <button
          type="button"
          onClick={() => setShowNewInstanceModal(true)}
          className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-3.5 py-1.5 text-xs whitespace-nowrap"
        >
          <Plus className="h-3.5 w-3.5" /> 新增客服账号实例
        </button>
      </div>

      {/* Executive Hero Status Card */}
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
              <span className="rounded-full bg-white/10 px-2.5 py-0.5 text-[11px] font-medium text-slate-200">
                通道：{sub.channel_type === 'wecom_kf' ? '企微客服(预留)' : '真机微信'} · 绑定 v{sub.binding_version || 1}
              </span>
              {sub.needs_unread_reconcile && (
                <span className="rounded-full bg-amber-400/25 px-2.5 py-0.5 text-[11px] font-semibold text-amber-200">
                  待重核未读
                </span>
              )}
              {sub.auto_reply_enabled && (
                <span className="inline-flex items-center gap-1 rounded-full bg-emerald-400/20 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-200">
                  <span className="h-1.5 w-1.5 animate-pulse rounded-full bg-emerald-300" />
                  自动值守中（每 {sub.poll_interval_sec}s）
                </span>
              )}
              {sub.expires_at && (
                <span className="text-[11px] text-slate-300">有效期至 {sub.expires_at.slice(0, 10)}</span>
              )}
              {scopedSbStatus?.authorized && (
                <span className="inline-flex items-center gap-1 rounded-full bg-cyan-400/20 px-2.5 py-0.5 text-[11px] font-semibold text-cyan-200">
                  已授权 SuperBots
                </span>
              )}
              {scopedManagedStatus?.enabled && (
                <span className="inline-flex items-center gap-1 rounded-full bg-emerald-400/20 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-200">
                  已允许同步
                </span>
              )}
            </div>
            <h2 className="text-xl font-bold tracking-tight text-white">
              {sub.wechat_account_name
                ? `已绑定客服微信：${sub.wechat_account_name}${sub.wechat_id ? ` (${sub.wechat_id})` : ''}`
                : '尚未绑定微信客服账号（请在下方配置或从手机 App 一键告知）'}
            </h2>
            <p className="text-xs text-slate-300">
              支持 24h 自动值守巡检、多客户循环接待、工作时间段、群聊客服、人工接管静默与专属 /mcp/wechat-cs 接入
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <button
              onClick={() => runLivePatrol(false)}
              disabled={sub.mode === 'external_mcp' || !isFormReady}
              title={sub.mode === 'external_mcp' ? '仅 MCP 模式下已禁用官方托管巡检' : undefined}
              className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs whitespace-nowrap disabled:opacity-45"
            >
              <Play className="h-3.5 w-3.5" /> 立即执行一轮真机客服
            </button>
            <button
              onClick={() => runLivePatrol(true)}
              disabled={sub.mode === 'external_mcp' || !isFormReady}
              className="tl-btn-hero-ghost rounded-xl px-3.5 py-2 text-xs whitespace-nowrap disabled:opacity-45"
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
              <span>{sub.bound_device_id || '未绑定专属手机'}</span>
              {sub.bound_device_esp32_ready && (
                <span className="rounded bg-cyan-400/20 px-1.5 py-0.5 text-[10px] text-cyan-200">ESP32</span>
              )}
            </div>
          </div>
          <div>
            <div className="text-[11px] text-slate-300">累计自动接待 / 人工接管</div>
            <div className="mt-1 text-sm font-bold tabular-nums">
              {sub.stats?.replies_sent || 0} 条 · 静默中 {takeoverCount} 人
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

      <WeChatManagerRelayCard
        ref={managerCardRef}
        subscriptionId={sub.id}
        customerServiceName={
          sub.account_label && sub.wechat_account_name && sub.account_label !== sub.wechat_account_name
            ? `${sub.account_label}（${sub.wechat_account_name}）`
            : sub.account_label || sub.wechat_account_name || '未命名客服'
        }
        isOwnedInstance={instances.some((inst) => inst.id === sub.id)}
        requestedSubId={managerSubscriptionId}
        targetError={managerTargetError}
        configData={managerRelayCfg}
        latestPairingData={managerLatestPairing}
        loading={managerLoading}
        highlighted={managerHighlighted}
        onUpdated={() => loadManagerState(sub.id, true, false)}
        notify={notify}
      />

      {/* Unified Sub-Navigation Bar */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <TlSegmentedTabs
          value={subTab}
          onChange={setSubTab}
          items={[
            { id: 'rules', label: '话术与动作规则', icon: MessageSquare, count: ws.rules.length },
            { id: 'config', label: '值守配置 & 演练', icon: Smartphone },
            { id: 'customers', label: '人工接管与客户', icon: Users, count: takeoverCount || customers.length },
            { id: 'mcp', label: '自有 Agent (MCP)', icon: Terminal },
            { id: 'logs', label: '接待与审计日志', icon: ShieldAlert, count: logTotal || ws.logs.length },
          ]}
        />

        <button
          onClick={() => {
            loadWorkspace(false, effectiveCardSubId)
            if (subTab === 'logs') loadLogs(logPage, effectiveCardSubId)
          }}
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
                支持任意/全部关键词与 AI 语义意图匹配，动作规则真正驱动转人工告警静默、转发内部群、触发蓝图与客户打标签
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <button
                onClick={handleExportRules}
                className="tl-btn-secondary flex items-center gap-1.5 rounded-xl px-3 py-2 text-xs whitespace-nowrap"
              >
                <Download className="h-3.5 w-3.5" /> 导出 JSON
              </button>
              <button
                onClick={() => setShowImportModal(true)}
                className="tl-btn-secondary flex items-center gap-1.5 rounded-xl px-3 py-2 text-xs whitespace-nowrap"
              >
                <Upload className="h-3.5 w-3.5" /> 批量导入
              </button>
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
          </div>

          <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
            {ws.rules.map((r) => {
              const ap = r.action_params || {}
              const paramBadges: string[] = []
              if (ap.target_group) paramBadges.push(`内部群：${ap.target_group}`)
              if (ap.blueprint_id || ap.blueprint_code) paramBadges.push(`蓝图：${ap.blueprint_id || ap.blueprint_code}`)
              if (ap.tag_name) paramBadges.push(`标签：${ap.tag_name}`)
              if (Array.isArray(ap.tags) && ap.tags.length > 0) paramBadges.push(`标签：${ap.tags.join(' / ')}`)
              if (ap.notify_email) paramBadges.push(`邮箱告警：${ap.notify_email}`)
              if (ap.notify_webhook) paramBadges.push('自定义 Webhook')

              return (
                <div
                  key={r.id}
                  className={`tl-card tl-card-hover flex flex-col justify-between rounded-3xl p-5 ${
                    r.enabled ? '' : 'opacity-65'
                  }`}
                >
                  <div>
                    <div className="flex items-start justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span
                          className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold ring-1 ${
                            r.rule_type === 'action_rule'
                              ? 'bg-cyan-50 text-cyan-700 ring-cyan-200'
                              : 'bg-emerald-50 text-emerald-700 ring-emerald-200'
                          }`}
                        >
                          {RULE_TYPE_LABELS[r.rule_type] || r.rule_type}
                        </span>
                        <span className="rounded-full bg-indigo-50 px-2.5 py-0.5 text-[11px] font-medium text-indigo-700">
                          {MATCH_MODE_LABELS[r.match_mode] || r.match_mode}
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
                      {paramBadges.map((pb) => (
                        <span
                          key={pb}
                          className="rounded-lg bg-emerald-50 px-2 py-0.5 text-[11px] font-medium text-emerald-800 ring-1 ring-emerald-200/70"
                        >
                          {pb}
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
                          const targetSubId = effectiveCardSubId
                          const reqEpoch = instanceEpochRef.current
                          try {
                            await api.updateWeChatCsRule(r.id, { ...r, enabled: checked })
                            if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
                            loadWorkspace(false, targetSubId)
                          } catch (e: any) {
                            if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
                            notify(e.message || '更新规则状态失败')
                          }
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
                          const targetSubId = effectiveCardSubId
                          const reqEpoch = instanceEpochRef.current
                          try {
                            await api.deleteWeChatCsRule(r.id)
                            if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
                            notify('已删除规则')
                            loadWorkspace(false, targetSubId)
                          } catch (e: any) {
                            if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
                            notify(e.message || '删除规则失败')
                          }
                        }}
                        className="tl-btn-danger rounded-xl px-2.5 py-1.5 text-xs"
                        aria-label="删除规则"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </div>
                  </div>
                </div>
              )
            })}
          </div>
        </div>
      )}

      {/* TAB 2: Account Binding, 24h Patrol, Working Hours, Group CS, Alerts & Live Simulator */}
      {subTab === 'config' && (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
          <div className="tl-card space-y-5 rounded-3xl p-6 lg:col-span-7">
            <div>
              <h3 className="text-sm font-bold text-slate-900">客服微信号绑定、24h 值守与策略配置</h3>
              <p className="mt-0.5 text-xs text-slate-500">
                配置运行模式、工作时间段、群聊客服策略、转人工实时通知与自动巡检参数
              </p>
            </div>

            {!isFormReady && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-2xl border border-amber-200 bg-amber-50/90 px-4 py-3 text-xs text-amber-900">
                <span>
                  {loading
                    ? '正在切换并加载当前客服实例配置，加载完成前暂不可编辑或提交...'
                    : loadErr || '当前客服实例配置尚未加载完成，请重试后再编辑或保存'}
                </span>
                {!loading && (
                  <button
                    type="button"
                    onClick={() => loadWorkspace(false, effectiveCardSubId)}
                    className="tl-btn-secondary rounded-xl px-3 py-1.5 text-xs"
                  >
                    重新加载
                  </button>
                )}
              </div>
            )}

            <fieldset disabled={!isFormReady || savingCfg} className="space-y-5 disabled:opacity-60">
            <div>
              <label className="tl-label">运行模式（严格生效隔离）</label>
              <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-3">
                {[
                  { id: 'official_agent' as const, label: '官方 Agent 全托管', desc: '开启官方巡检，关闭外部 MCP' },
                  { id: 'external_mcp' as const, label: '仅自有 Agent (MCP)', desc: '由外部智能体接管，暂停官方巡检' },
                  { id: 'hybrid' as const, label: '官方 + MCP 混合', desc: '同时开放官方值守与 MCP（设备互斥保护）' },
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
              <div className="sm:col-span-2">
                <label className="tl-label">实例显示名称（用于多账号区分，如：北区售前 / 北区售后）</label>
                <input
                  value={accountLabel}
                  onChange={(e) => setAccountLabel(e.target.value)}
                  placeholder="例如：北区售前客服"
                  className="tl-input"
                />
              </div>
              <div>
                <label className="tl-label">绑定手机 + ESP32 节点</label>
                <TlSelect
                  value={boundDevId}
                  onChange={setBoundDevId}
                  options={deviceOptions}
                  disabled={!isFormReady || savingCfg}
                  ariaLabel="绑定手机 + ESP32 节点"
                />
              </div>
              <div>
                <label className="tl-label">微信登录槽位</label>
                <TlSelect
                  value={cloneSlot}
                  onChange={setCloneSlot}
                  options={CLONE_SLOT_OPTIONS}
                  disabled={!isFormReady || savingCfg}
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

            <WeChatDeviceAssignmentCard
              key={effectiveCardSubId}
              subscriptionId={effectiveCardSubId}
              status={scopedManagedStatus}
              configKey={assignmentConfigKey}
              hasUnsavedConfig={hasUnsavedSyncConfig}
              savedTargetSummary={savedSyncTargetSummary}
              onUpdated={(next) => {
                if (next.subscription_id !== activeSubIdRef.current) return
                managedStatusReqSeqRef.current += 1
                setManagedDeviceStatus(next)
                loadWorkspace(true, next.subscription_id)
              }}
              notify={notify}
              compact
            />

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

            {/* Escalation Guardrail & Real-time Alerts */}
            <div className="space-y-3 rounded-2xl border border-slate-200/90 bg-slate-50/70 p-4">
              <div className="flex items-center gap-1.5 text-xs font-bold text-slate-900">
                <Bell className="h-3.5 w-3.5 text-rose-600" /> 转人工敏感词与实时告警通知
              </div>
              <div>
                <label className="tl-label">转人工保护敏感词（逗号分隔，命中自动加入人工接管静默）</label>
                <input
                  value={escKeywords}
                  onChange={(e) => setEscKeywords(e.target.value)}
                  placeholder="例如：退款，投诉，人工，发票"
                  className="tl-input bg-white"
                />
              </div>
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <div>
                  <label className="tl-label">转人工告警 Webhook URL（飞书/钉钉/企业微信/自有）</label>
                  <input
                    value={escWebhook}
                    onChange={(e) => setEscWebhook(e.target.value)}
                    placeholder="https://hooks.example.com/wechat-cs"
                    className="tl-input bg-white"
                  />
                </div>
                <div>
                  <label className="tl-label">转人工告警邮箱</label>
                  <input
                    value={escEmail}
                    onChange={(e) => setEscEmail(e.target.value)}
                    placeholder="ops@company.com"
                    className="tl-input bg-white"
                  />
                </div>
              </div>
            </div>

            {/* Working Hours */}
            <div className="space-y-3 rounded-2xl border border-slate-200/90 bg-slate-50/70 p-4">
              <div className="flex items-center justify-between gap-3">
                <div>
                  <div className="text-xs font-bold text-slate-900">工作时间段（非工作时间自动值守留言）</div>
                  <div className="mt-0.5 text-[11px] text-slate-500">
                    开启后，未命中关键词规则的消息在非工作时段将自动回复下方留言（北京时间 Asia/Shanghai）
                  </div>
                </div>
                <TlSwitch checked={whEnabled} onChange={setWhEnabled} disabled={!isFormReady || savingCfg} ariaLabel="启用工作时间段" />
              </div>
              {whEnabled && (
                <div className="space-y-3 pt-1">
                  <div className="grid grid-cols-2 gap-3">
                    <div>
                      <label className="tl-label">开始时间</label>
                      <input type="time" value={whStart} onChange={(e) => setWhStart(e.target.value)} className="tl-input bg-white" />
                    </div>
                    <div>
                      <label className="tl-label">结束时间</label>
                      <input type="time" value={whEnd} onChange={(e) => setWhEnd(e.target.value)} className="tl-input bg-white" />
                    </div>
                  </div>
                  <div>
                    <label className="tl-label">非工作时间自动回复话术</label>
                    <input
                      value={whOffReply}
                      onChange={(e) => setWhOffReply(e.target.value)}
                      className="tl-input bg-white"
                    />
                  </div>
                </div>
              )}
            </div>

            {/* Group Chat CS */}
            <div className="space-y-3 rounded-2xl border border-slate-200/90 bg-slate-50/70 p-4">
              <div className="flex items-center justify-between gap-3">
                <div>
                  <div className="text-xs font-bold text-slate-900">微信群聊客服模式</div>
                  <div className="mt-0.5 text-[11px] text-slate-500">
                    开启后允许自动接待白名单群聊或被 @提及 的客户群消息（默认关闭，仅接待私聊）
                  </div>
                </div>
                <TlSwitch checked={grpEnabled} onChange={setGrpEnabled} disabled={!isFormReady || savingCfg} ariaLabel="启用群聊客服模式" />
              </div>
              {grpEnabled && (
                <div className="space-y-3 pt-1">
                  <div>
                    <label className="tl-label">允许接待的群聊白名单（逗号分隔，留空则匹配所有 @我 的群）</label>
                    <input
                      value={grpWhitelist}
                      onChange={(e) => setGrpWhitelist(e.target.value)}
                      placeholder="例如：灵指VIP交流群，企业客户售后群"
                      className="tl-input bg-white"
                    />
                  </div>
                  <div className="flex items-center justify-between gap-3 rounded-xl border border-slate-200 bg-white px-3.5 py-2.5">
                    <span className="text-xs font-medium text-slate-700">仅在群内 @客服昵称 时触发回复（推荐）</span>
                    <TlSwitch size="sm" checked={grpMentionOnly} onChange={setGrpMentionOnly} disabled={!isFormReady || savingCfg} ariaLabel="仅被@时触发回复" />
                  </div>
                  <div>
                    <label className="tl-label">额外 @触发别名（逗号分隔，默认自动包含客服昵称）</label>
                    <input
                      value={grpMentionNames}
                      onChange={(e) => setGrpMentionNames(e.target.value)}
                      placeholder="例如：小灵，客服助理"
                      className="tl-input bg-white"
                    />
                  </div>
                </div>
              )}
            </div>

            {/* 24h Auto-Patrol Switch & Interval */}
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div className="flex items-center justify-between gap-4 rounded-2xl border border-emerald-200 bg-emerald-50/50 px-4 py-3.5 sm:col-span-2">
                <div>
                  <div className="text-xs font-bold text-slate-900">启用 24h 官方 Agent 自动巡检值守</div>
                  <div className="mt-0.5 text-[11px] text-slate-600">
                    后端后台调度器按间隔自动派发真机巡检任务
                    {sub.last_patrol_at ? ` · 上次巡检：${fmtTime(sub.last_patrol_at)}` : ''}
                  </div>
                </div>
                <TlSwitch checked={autoReply} onChange={setAutoReply} disabled={!isFormReady || savingCfg} ariaLabel="启用官方 Agent 自动值守" />
              </div>
              <div className="rounded-2xl border border-slate-200 bg-slate-50/70 px-3.5 py-2.5">
                <label className="tl-label">巡检间隔 (秒)</label>
                <input
                  type="number"
                  min={10}
                  max={3600}
                  value={pollSec}
                  onChange={(e) => setPollSec(Number(e.target.value || 30))}
                  className="tl-input bg-white tabular-nums"
                />
              </div>
            </div>

            <div className="flex items-center justify-between gap-4 rounded-2xl border border-slate-200 bg-slate-50/70 px-4 py-3">
              <div>
                <div className="text-xs font-bold text-slate-900">纯外部决策模式（仅收信入流，禁止 TouchLink 自动回复）</div>
                <div className="mt-0.5 text-[11px] text-slate-500">
                  由 SuperBots 统一决策与审批发送时开启，彻底避免混合模式双回复
                </div>
              </div>
              <TlSwitch checked={externalReplyOnly} onChange={setExternalReplyOnly} disabled={!isFormReady || savingCfg} ariaLabel="纯外部决策模式" />
            </div>

            <button
              disabled={savingCfg || !isFormReady}
              onClick={() => saveConfig()}
              className="tl-btn-brand w-full rounded-xl py-2.5 text-xs font-semibold disabled:opacity-50"
            >
              {savingCfg ? '保存中...' : !isFormReady ? '正在切换实例...' : '保存全部客服账号与值守配置'}
            </button>
            </fieldset>
          </div>

          {/* Live Simulator Card */}
          <div className="tl-card flex flex-col justify-between space-y-4 rounded-3xl p-6 lg:col-span-5">
            <div className="space-y-4">
              <div>
                <div className="flex items-center gap-2 text-sm font-bold text-slate-900">
                  <Sparkles className="h-4 w-4 text-emerald-600" /> 话术规则 &amp; 官方 Agent 在线演练台
                </div>
                <p className="mt-1 text-xs leading-relaxed text-slate-500">
                  实时验证关键词/语义匹配、工作时间段、群聊 @策略、人工接管静默、富媒体引导与官方 Agent 回复效果。
                </p>
              </div>

              <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <div>
                  <label className="tl-label">模拟客户 / 群聊名称</label>
                  <input
                    value={simCustomer}
                    onChange={(e) => setSimCustomer(e.target.value)}
                    placeholder="例如：王先生"
                    className="tl-input"
                  />
                </div>
                <div>
                  <label className="tl-label">消息类型</label>
                  <TlSelect
                    value={simMsgType}
                    onChange={setSimMsgType}
                    options={SIM_MSG_TYPE_OPTIONS}
                    ariaLabel="模拟消息类型"
                  />
                </div>
              </div>

              <div className="flex items-center justify-between rounded-xl border border-slate-200 bg-slate-50/70 px-3.5 py-2.5">
                <span className="text-xs font-medium text-slate-700">模拟为微信群聊消息</span>
                <TlSwitch size="sm" checked={simIsGroup} onChange={setSimIsGroup} ariaLabel="模拟群聊消息" />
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
                disabled={simBusy || !simMsg.trim() || !isFormReady}
                onClick={async () => {
                  const targetSubId = effectiveCardSubId
                  if (!isFormReady || !targetSubId) return
                  const reqSeq = ++simReqSeqRef.current
                  const reqEpoch = instanceEpochRef.current
                  setSimBusy(true)
                  try {
                    const res = await api.simulateWeChatCs(simCustomer, simMsg, {
                      subscription_id: targetSubId,
                      is_group: simIsGroup,
                      msg_type: simMsgType,
                    })
                    if (
                      simReqSeqRef.current !== reqSeq ||
                      instanceEpochRef.current !== reqEpoch ||
                      activeSubIdRef.current !== targetSubId
                    ) {
                      return
                    }
                    setSimRes(res)
                  } catch (e: any) {
                    if (
                      simReqSeqRef.current !== reqSeq ||
                      instanceEpochRef.current !== reqEpoch ||
                      activeSubIdRef.current !== targetSubId
                    ) {
                      return
                    }
                    notify(e.message || '模拟演练失败')
                  } finally {
                    if (simReqSeqRef.current === reqSeq && instanceEpochRef.current === reqEpoch) {
                      setSimBusy(false)
                    }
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
                        simRes.escalate
                          ? 'bg-rose-100 text-rose-700'
                          : simRes.action_type === 'skip'
                          ? 'bg-amber-100 text-amber-700'
                          : 'bg-emerald-100 text-emerald-700'
                      }`}
                    >
                      {simRes.escalate
                        ? '已触发转人工 / 静默'
                        : ACTION_LABELS[simRes.action_type] || simRes.action_type}
                    </span>
                  </div>
                  <div className="rounded-xl border border-emerald-100 bg-white p-3 leading-relaxed text-slate-800 shadow-2xs">
                    {simRes.reply_text || '（保持静默，不发送自动回复）'}
                  </div>
                  <div className="text-[11px] text-slate-500">判定说明：{simRes.reason}</div>
                </div>
              )}
            </div>
          </div>
        </div>
      )}

      {/* TAB 3: Human Takeover Queue & Customer Tags CRM */}
      {subTab === 'customers' && (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <h3 className="text-sm font-bold text-slate-900">人工接管静默队列 &amp; 客户标签</h3>
              <p className="mt-0.5 text-xs text-slate-500">
                触发敏感词或人工接管的客户将自动暂停 AI 回复，防止打扰人工跟进；处理完毕后可一键恢复 AI 自动接待
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <div className="relative">
                <Search className="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-slate-400" />
                <input
                  value={custQuery}
                  onChange={(e) => setCustQuery(e.target.value)}
                  placeholder="搜索客户名 / 标签 / 原因..."
                  className="tl-input py-1.5 pl-8 text-xs"
                />
              </div>
              <button
                onClick={() => setCustOnlyTakeover(!custOnlyTakeover)}
                className={`rounded-xl border px-3 py-1.5 text-xs font-semibold transition ${
                  custOnlyTakeover
                    ? 'border-rose-300 bg-rose-50 text-rose-700'
                    : 'border-slate-200 bg-white text-slate-600 hover:bg-slate-50'
                }`}
              >
                {custOnlyTakeover ? `仅看静默中 (${takeoverCount})` : `筛选静默中 (${takeoverCount})`}
              </button>
              <button
                onClick={() => {
                  setEditingCust(null)
                  setShowAddCustModal(true)
                }}
                className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-3.5 py-1.5 text-xs"
              >
                <Plus className="h-3.5 w-3.5" /> 登记 / 静默客户
              </button>
            </div>
          </div>

          {filteredCustomers.length === 0 ? (
            <div className="tl-card rounded-3xl p-10 text-center text-xs text-slate-400">
              {custOnlyTakeover
                ? '当前没有处于人工接管静默中的客户，所有会话均由 AI 正常值守。'
                : '暂无客户会话记录。客户触发接待、打标签或转人工后将自动汇总在此处。'}
            </div>
          ) : (
            <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
              {filteredCustomers.map((c) => (
                <div
                  key={c.id}
                  className={`tl-card flex flex-col justify-between rounded-3xl p-5 ${
                    c.human_takeover ? 'ring-1 ring-rose-200' : ''
                  }`}
                >
                  <div>
                    <div className="flex items-start justify-between gap-3">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="text-sm font-bold text-slate-900">{c.customer_name}</span>
                        {c.is_group && (
                          <span className="rounded-full bg-indigo-50 px-2 py-0.5 text-[10px] font-semibold text-indigo-700">
                            群聊
                          </span>
                        )}
                        <span
                          className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${
                            c.human_takeover ? 'bg-rose-50 text-rose-700' : 'bg-emerald-50 text-emerald-700'
                          }`}
                        >
                          {c.human_takeover ? (
                            <>
                              <PauseCircle className="h-3 w-3" /> 人工接管静默中
                            </>
                          ) : (
                            <>
                              <PlayCircle className="h-3 w-3" /> AI 自动接待中
                            </>
                          )}
                        </span>
                      </div>
                      <span className="text-[11px] tabular-nums text-slate-400">累计 {c.message_count} 条</span>
                    </div>

                    {c.human_takeover && c.takeover_reason && (
                      <div className="mt-2.5 rounded-xl border border-rose-100 bg-rose-50/70 px-3 py-2 text-xs text-rose-700">
                        静默原因：{c.takeover_reason}
                        {c.takeover_at ? ` · ${fmtTime(c.takeover_at)}` : ''}
                      </div>
                    )}

                    <div className="mt-2.5 flex flex-wrap items-center gap-1.5">
                      {(c.tags || []).length > 0 ? (
                        c.tags.map((t) => (
                          <span
                            key={t}
                            className="inline-flex items-center gap-1 rounded-lg bg-slate-100 px-2 py-0.5 text-[11px] font-medium text-slate-700"
                          >
                            <Tag className="h-2.5 w-2.5 text-emerald-600" />
                            {t}
                          </span>
                        ))
                      ) : (
                        <span className="text-[11px] text-slate-400">暂无标签</span>
                      )}
                    </div>

                    {(c.last_incoming_text || c.last_reply_text) && (
                      <div className="mt-3 space-y-1 rounded-2xl border border-slate-100 bg-slate-50/80 p-3 text-xs text-slate-600">
                        {c.last_incoming_text && (
                          <div className="truncate">
                            <span className="font-semibold text-slate-500">最近来信：</span>
                            {c.last_incoming_text}
                          </div>
                        )}
                        {c.last_reply_text && (
                          <div className="truncate">
                            <span className="font-semibold text-emerald-700">最近回复：</span>
                            {c.last_reply_text}
                          </div>
                        )}
                      </div>
                    )}
                  </div>

                  <div className="mt-4 flex items-center justify-between border-t border-slate-100 pt-3">
                    <span className="text-[11px] text-slate-400">
                      {c.last_message_at ? `活跃于 ${fmtTime(c.last_message_at)}` : '手工登记'}
                    </span>
                    <div className="flex gap-2">
                      <button
                        onClick={() => {
                          setEditingCust(c)
                          setShowAddCustModal(true)
                        }}
                        className="tl-btn-secondary rounded-xl px-3 py-1.5 text-xs"
                      >
                        编辑标签
                      </button>
                      <button
                        onClick={async () => {
                          const targetSubId = effectiveCardSubId
                          const reqEpoch = instanceEpochRef.current
                          try {
                            await api.updateWeChatCsCustomer(c.id, {
                              human_takeover: !c.human_takeover,
                              takeover_reason: !c.human_takeover ? '控制台手动切换为人工接管' : '',
                            })
                            if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
                            notify(c.human_takeover ? `已恢复「${c.customer_name}」的 AI 自动接待` : `已将「${c.customer_name}」设为人工接管静默`)
                            loadWorkspace(false, targetSubId)
                          } catch (e: any) {
                            if (instanceEpochRef.current !== reqEpoch || activeSubIdRef.current !== targetSubId) return
                            notify(e.message || '更新客户接管状态失败')
                          }
                        }}
                        className={`rounded-xl px-3 py-1.5 text-xs font-semibold transition ${
                          c.human_takeover
                            ? 'bg-emerald-600 text-white hover:bg-emerald-700'
                            : 'bg-rose-50 text-rose-700 ring-1 ring-rose-200 hover:bg-rose-100'
                        }`}
                      >
                        {c.human_takeover ? '恢复 AI 接待' : '暂停 AI 接管'}
                      </button>
                    </div>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* TAB 4: External Agent MCP Integration */}
      {subTab === 'mcp' && (
        <div className="space-y-6">
          {sub.mode === 'official_agent' && (
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-amber-200 bg-amber-50 px-4 py-3 text-xs text-amber-800">
              <span>
                <strong>提示：</strong>当前运行模式为「官方 Agent 全托管」，服务端已自动拒绝外部 MCP 连接。如需接入自有智能体，请切换为「仅自有 Agent (MCP)」或「混合模式」。
              </span>
              <button
                disabled={savingCfg || !isFormReady}
                onClick={() => saveConfig({ mode: 'hybrid' })}
                className="rounded-xl bg-amber-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-amber-700 disabled:opacity-50"
              >
                一键切为混合模式
              </button>
            </div>
          )}

          <div className="tl-card flex flex-wrap items-center justify-between gap-4 rounded-3xl p-5">
            <div className="space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <ShieldCheck className="h-4 w-4 text-emerald-600" />
                <span className="text-sm font-bold text-slate-900">SuperBots 一键授权接入</span>
                <span
                  className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${
                    scopedSbStatus?.authorized
                      ? 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200'
                      : scopedSbStatus?.pending_claim
                      ? 'bg-amber-50 text-amber-700 ring-1 ring-amber-200'
                      : 'bg-slate-100 text-slate-600'
                  }`}
                >
                  {scopedSbStatus?.authorized ? '已授权接入' : scopedSbStatus?.pending_claim ? '待领取授权' : '未授权'}
                </span>
              </div>
              <p className="text-xs text-slate-500">
                {scopedSbStatus?.authorized
                  ? '当前实例已授权给 SuperBots 使用中；更换手机设备、更换客服微信号、关闭仅外部接待或订阅到期时授权将自动失效。'
                  : scopedSbStatus?.pending_claim
                  ? '您已批准当前实例接入 SuperBots，正等待 SuperBots 完成领取；如需取消可随时撤销授权。'
                  : !scopedSbStatus?.eligible && scopedSbStatus?.missing_fields?.length
                  ? `当前暂不可授权，请先补充：${scopedSbStatus.missing_fields.join('；')}`
                  : '仅限开启「仅外部接待」且已绑定完整微信号与可用手机设备的空闲实例；不会影响既有连接密钥。'}
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              {scopedSbStatus?.authorized || scopedSbStatus?.pending_claim ? (
                <button
                  type="button"
                  disabled={revokingSuperBots || !isFormReady}
                  onClick={handleRevokeSuperBots}
                  className="tl-btn-danger flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs disabled:opacity-50"
                >
                  <Unplug className="h-3.5 w-3.5" />
                  {revokingSuperBots ? '撤销中...' : '撤销 SuperBots 授权'}
                </button>
              ) : (
                <button
                  type="button"
                  disabled={!isFormReady || !scopedSbStatus}
                  onClick={() => setShowSuperBotsModal(true)}
                  className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs disabled:opacity-50"
                >
                  <ShieldCheck className="h-3.5 w-3.5" /> 核对码授权 SuperBots
                </button>
              )}
            </div>
          </div>

          <WeChatDeviceAssignmentCard
            key={effectiveCardSubId}
            subscriptionId={effectiveCardSubId}
            status={scopedManagedStatus}
            configKey={assignmentConfigKey}
            hasUnsavedConfig={hasUnsavedSyncConfig}
            savedTargetSummary={savedSyncTargetSummary}
            onUpdated={(next) => {
              if (next.subscription_id !== activeSubIdRef.current) return
              managedStatusReqSeqRef.current += 1
              setManagedDeviceStatus(next)
              loadWorkspace(true, next.subscription_id)
            }}
            notify={notify}
          />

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
                      ? '本订阅已由上述 Agent 独占接入（事件流水已持久化至数据库，服务重启不丢失）；其它 Agent 尝试接入将被拦截（409）。'
                      : '每个微信客服订阅仅允许同时接入 1 个外部 Agent。将下方 MCP JSON 填入你的 Agent 后，此处将实时显示连接与工具执行状态。'}
                  </p>
                </div>
              </div>

              <div className="flex flex-wrap items-center gap-2">
                <span className="flex items-center gap-1 rounded-xl bg-slate-50 px-2.5 py-1.5 text-[11px] font-medium text-slate-500 ring-1 ring-slate-200/70">
                  <Clock className="h-3 w-3 text-emerald-600" /> 每 4 秒自动同步
                </span>
                <button
                  onClick={() => loadWorkspace(false, effectiveCardSubId)}
                  className="tl-btn-secondary flex items-center gap-1.5 rounded-xl px-3 py-1.5 text-xs"
                >
                  <RefreshCw className="h-3.5 w-3.5" /> 立即刷新
                </button>
                {agentRt.bound && (
                  <button
                    disabled={disconnectingAgent || !isFormReady}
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
                  <span>最近 Agent 接入与运行事件（持久化）</span>
                  <span className="text-slate-400">最近 {Math.min(6, agentRt.recent_events.length)} 条</span>
                </div>
                <div className="space-y-1.5">
                  {agentRt.recent_events.slice(0, 6).map((ev, idx) => (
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
                    支持 SuperWagie、Claude Desktop、Cursor、Dify、Coze 或任意自研 Agent 通过标准 Streamable HTTP MCP 驱动手机+ESP32 操作微信客服。
                  </p>
                </div>
                <button
                  disabled={!isFormReady}
                  onClick={async () => {
                    const targetSubId = effectiveCardSubId
                    if (!isFormReady || !targetSubId) return
                    const reqSeq = ++rotateTokenSeqRef.current
                    const reqEpoch = instanceEpochRef.current
                    try {
                      const res = await api.rotateWeChatCsMcpToken(targetSubId)
                      if (
                        rotateTokenSeqRef.current !== reqSeq ||
                        instanceEpochRef.current !== reqEpoch ||
                        activeSubIdRef.current !== targetSubId ||
                        (res.subscription_id && res.subscription_id !== targetSubId)
                      ) {
                        return
                      }
                      setFreshMcpToken(res.mcp_token)
                      notify('已签发全新微信客服 MCP 密钥（原 Agent 会话已自动解绑），请立即复制保存！')
                      loadWorkspace(false, targetSubId)
                    } catch (e: any) {
                      if (
                        rotateTokenSeqRef.current !== reqSeq ||
                        instanceEpochRef.current !== reqEpoch ||
                        activeSubIdRef.current !== targetSubId
                      ) {
                        return
                      }
                      notify(e.message || '签发 MCP 密钥失败')
                    }
                  }}
                  className="tl-btn-brand flex shrink-0 items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs whitespace-nowrap disabled:opacity-50"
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
              <div className="max-h-[540px] space-y-2.5 overflow-y-auto pr-1">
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

      {/* TAB 5: Paginated, Searchable & Exportable Reception Logs */}
      {subTab === 'logs' && (
        <div className="tl-card overflow-hidden rounded-3xl">
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-100 px-6 py-4">
            <div>
              <div className="text-sm font-bold text-slate-900">微信客服接待与外部 MCP 审计日志</div>
              <div className="text-[11px] text-slate-400">共 {logTotal} 条记录 · 支持条件筛选、分页翻阅与 CSV 导出</div>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <div className="relative">
                <Search className="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-slate-400" />
                <input
                  value={logQuery}
                  onChange={(e) => setLogQuery(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') loadLogs(1)
                  }}
                  placeholder="搜客户/消息/规则..."
                  className="tl-input py-1.5 pl-8 text-xs"
                />
              </div>
              <select
                value={logStatusFilter}
                onChange={(e) => setLogStatusFilter(e.target.value)}
                className="rounded-xl border border-slate-200 bg-white px-2.5 py-1.5 text-xs text-slate-700"
              >
                <option value="">全部状态</option>
                <option value="ui_displayed">界面已显示</option>
                <option value="accepted">接口已受理</option>
                <option value="replied">已回复</option>
                <option value="send_unknown">结果未知待核查</option>
                <option value="escalated">已转人工</option>
                <option value="skipped_takeover">人工静默跳过</option>
                <option value="skipped_duplicate">防重跳过</option>
                <option value="cancelled_stale">绑定变更失效</option>
                <option value="failed">失败</option>
              </select>
              <select
                value={logActorFilter}
                onChange={(e) => setLogActorFilter(e.target.value)}
                className="rounded-xl border border-slate-200 bg-white px-2.5 py-1.5 text-xs text-slate-700"
              >
                <option value="">全部来源</option>
                <option value="official_agent">官方客服 Agent</option>
                <option value="external_mcp">自有 Agent (MCP)</option>
                <option value="external_agent">外部通道 API</option>
                <option value="human_operator">人工坐席</option>
                <option value="system">系统事件</option>
              </select>
              <button onClick={() => loadLogs(1)} className="tl-btn-secondary rounded-xl px-3 py-1.5 text-xs">
                筛选
              </button>
              <button
                onClick={handleExportLogsCsv}
                className="tl-btn-brand flex items-center gap-1 rounded-xl px-3 py-1.5 text-xs"
              >
                <Download className="h-3.5 w-3.5" /> 导出 CSV
              </button>
            </div>
          </div>

          {logsLoading && logItems.length === 0 ? (
            <div className="p-10 text-center text-xs text-slate-400">正在加载日志...</div>
          ) : logItems.length === 0 ? (
            <div className="p-10 text-center text-xs text-slate-400">
              暂无符合条件的接待日志。
            </div>
          ) : (
            <>
              <div className="overflow-x-auto">
                <table className="w-full text-left text-xs">
                  <thead className="border-b border-slate-100 bg-slate-50/80 text-slate-500">
                    <tr>
                      <th className="px-5 py-3 font-semibold">客户 / 来源</th>
                      <th className="px-4 py-3 font-semibold">客户消息</th>
                      <th className="px-4 py-3 font-semibold">回复 / 动作执行详情</th>
                      <th className="px-4 py-3 font-semibold">状态</th>
                      <th className="px-5 py-3 text-right font-semibold">时间</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100">
                    {logItems.map((l) => {
                      const stInfo = LOG_STATUS_LABELS[l.status] || {
                        label: l.status,
                        cls: 'bg-slate-100 text-slate-600',
                      }
                      return (
                        <tr key={l.id} className="hover:bg-slate-50/70">
                          <td className="px-5 py-3">
                            <div className="flex items-center gap-1.5 font-semibold text-slate-900">
                              <span>{l.customer_name || '微信客户'}</span>
                              {l.is_group && (
                                <span className="rounded bg-indigo-50 px-1.5 py-0.5 text-[10px] text-indigo-700">群</span>
                              )}
                            </div>
                            <div className="mt-0.5 flex items-center gap-1.5 text-[10px] text-slate-400">
                              <span>{l.actor === 'external_mcp' ? '自有 Agent (MCP)' : '官方客服 Agent'}</span>
                              {l.msg_type && l.msg_type !== 'text' && (
                                <span className="rounded bg-slate-100 px-1.5 py-0.5 text-slate-600">
                                  {MSG_TYPE_LABELS[l.msg_type] || l.msg_type}
                                </span>
                              )}
                            </div>
                          </td>
                          <td className="max-w-xs px-4 py-3 text-slate-600">{l.incoming_text || '—'}</td>
                          <td className="max-w-sm px-4 py-3">
                            <div className="text-slate-800">{l.reply_text || '—'}</div>
                            {l.matched_rule_name && (
                              <div className="mt-0.5 text-[10px] text-emerald-700">规则：{l.matched_rule_name}</div>
                            )}
                            {l.action_detail && (
                              <div className="mt-0.5 text-[10px] text-slate-500">执行：{l.action_detail}</div>
                            )}
                          </td>
                          <td className="px-4 py-3">
                            <span
                              className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${stInfo.cls}`}
                            >
                              <CheckCircle2 className="h-3 w-3" />
                              {stInfo.label}
                            </span>
                          </td>
                          <td className="px-5 py-3 text-right text-slate-400">{fmtTime(l.created_at)}</td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>

              <div className="flex items-center justify-between border-t border-slate-100 px-6 py-3 text-xs text-slate-500">
                <span>
                  第 {logPage} / {totalLogPages} 页（共 {logTotal} 条）
                </span>
                <div className="flex gap-2">
                  <button
                    disabled={logPage <= 1 || logsLoading}
                    onClick={() => loadLogs(logPage - 1)}
                    className="tl-btn-secondary rounded-xl px-3 py-1 text-xs disabled:opacity-40"
                  >
                    上一页
                  </button>
                  <button
                    disabled={logPage >= totalLogPages || logsLoading}
                    onClick={() => loadLogs(logPage + 1)}
                    className="tl-btn-secondary rounded-xl px-3 py-1 text-xs disabled:opacity-40"
                  >
                    下一页
                  </button>
                </div>
              </div>
            </>
          )}
        </div>
      )}

      {showRuleModal && (
        <RuleEditorModal
          initial={editingRule}
          subscriptionId={effectiveCardSubId}
          blueprints={ws.blueprints || []}
          onClose={() => setShowRuleModal(false)}
          onSaved={() => {
            if (instanceEpochRef.current !== renderEpoch || activeSubIdRef.current !== effectiveCardSubId) {
              return
            }
            setShowRuleModal(false)
            notify(editingRule ? '规则已更新' : '新话术/动作规则已创建')
            loadWorkspace(false, effectiveCardSubId)
          }}
        />
      )}

      {showImportModal && (
        <RuleImportModal
          subscriptionId={effectiveCardSubId}
          onClose={() => setShowImportModal(false)}
          onImported={(count) => {
            if (instanceEpochRef.current !== renderEpoch || activeSubIdRef.current !== effectiveCardSubId) {
              return
            }
            setShowImportModal(false)
            notify(`已成功导入 ${count} 条话术/动作规则`)
            loadWorkspace(false, effectiveCardSubId)
          }}
          notify={notify}
        />
      )}

      {showAddCustModal && (
        <CustomerEditorModal
          initial={editingCust}
          subscriptionId={effectiveCardSubId}
          onClose={() => setShowAddCustModal(false)}
          onSaved={() => {
            if (instanceEpochRef.current !== renderEpoch || activeSubIdRef.current !== effectiveCardSubId) {
              return
            }
            setShowAddCustModal(false)
            notify(editingCust ? '客户状态已更新' : '客户记录已保存')
            loadWorkspace(false, effectiveCardSubId)
          }}
        />
      )}

      {showNewInstanceModal && (
        <CreateInstanceModal
          deviceOptions={deviceOptions}
          onClose={() => setShowNewInstanceModal(false)}
          onCreated={(newSubId, token) => {
            if (instanceEpochRef.current !== renderEpoch || activeSubIdRef.current !== effectiveCardSubId) {
              return
            }
            setShowNewInstanceModal(false)
            switchInstance(newSubId)
            if (token) setFreshMcpToken(token)
            notify('已创建独立微信客服账号实例')
            loadWorkspace(false, newSubId)
          }}
          notify={notify}
        />
      )}

      {showSuperBotsModal && (
        <SuperBotsConsentModal
          initialCode={superbotsCode}
          defaultSubscriptionId={effectiveCardSubId}
          onClose={() => setShowSuperBotsModal(false)}
          onCompleted={(nextSubId) => {
            if (instanceEpochRef.current !== renderEpoch || activeSubIdRef.current !== effectiveCardSubId) {
              return
            }
            setShowSuperBotsModal(false)
            onClearSuperBotsCode?.()
            const targetId = nextSubId || activeSubIdRef.current
            if (nextSubId && nextSubId !== activeSubIdRef.current) {
              switchInstance(nextSubId)
            }
            loadWorkspace(false, targetId)
          }}
          notify={notify}
        />
      )}
    </div>
  )
}

function RuleEditorModal({
  initial,
  subscriptionId,
  blueprints,
  onClose,
  onSaved,
}: {
  initial: WeChatCsRule | null
  subscriptionId: string
  blueprints: Array<{ id: string; code: string; name: string; description: string }>
  onClose: () => void
  onSaved: () => void
}) {
  const initParams = initial?.action_params || {}
  const [name, setName] = useState(initial?.name || '')
  const [ruleType, setRuleType] = useState<'faq_script' | 'action_rule' | 'quick_reply'>(
    initial?.rule_type || 'faq_script',
  )
  const [matchMode, setMatchMode] = useState<'any_keyword' | 'all_keywords' | 'intent_llm'>(
    initial?.match_mode || 'any_keyword',
  )
  const [keywordsText, setKeywordsText] = useState((initial?.trigger_keywords || []).join('，'))
  const [replyTemplate, setReplyTemplate] = useState(initial?.reply_template || '')
  const [actionType, setActionType] = useState<WeChatCsRule['action_type']>(initial?.action_type || 'reply_text')
  const [priority, setPriority] = useState(initial?.priority ?? 30)

  // Dynamic action_params
  const [targetGroup, setTargetGroup] = useState(String(initParams.target_group || ''))
  const [blueprintId, setBlueprintId] = useState(String(initParams.blueprint_id || initParams.blueprint_code || ''))
  const [tagsText, setTagsText] = useState(
    Array.isArray(initParams.tags)
      ? initParams.tags.join('，')
      : String(initParams.tag_name || ''),
  )
  const [notifyWebhook, setNotifyWebhook] = useState(String(initParams.notify_webhook || ''))
  const [notifyEmail, setNotifyEmail] = useState(String(initParams.notify_email || ''))
  const [saving, setSaving] = useState(false)
  const mountedRef = useRef(true)
  const submitSeqRef = useRef(0)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      submitSeqRef.current += 1
    }
  }, [])

  const submit = async () => {
    if (!name.trim()) return
    const seq = ++submitSeqRef.current
    setSaving(true)
    try {
      const actionParams: Record<string, any> = {}
      if (actionType === 'forward_to_group' && targetGroup.trim()) {
        actionParams.target_group = targetGroup.trim()
      } else if (actionType === 'run_blueprint' && blueprintId.trim()) {
        actionParams.blueprint_id = blueprintId.trim()
      } else if (actionType === 'tag_customer') {
        const tagList = splitTokens(tagsText)
        if (tagList.length > 0) actionParams.tags = tagList
      } else if (actionType === 'escalate_human') {
        if (notifyWebhook.trim()) actionParams.notify_webhook = notifyWebhook.trim()
        if (notifyEmail.trim()) actionParams.notify_email = notifyEmail.trim()
      }

      const payload = {
        name: name.trim(),
        rule_type: ruleType,
        trigger_keywords: splitTokens(keywordsText),
        match_mode: matchMode,
        reply_template: replyTemplate.trim(),
        action_type: actionType,
        action_params: actionParams,
        priority,
        enabled: initial ? initial.enabled : true,
      }
      if (initial) await api.updateWeChatCsRule(initial.id, payload)
      else await api.createWeChatCsRule(payload, subscriptionId)
      if (!mountedRef.current || submitSeqRef.current !== seq) return
      onSaved()
    } finally {
      if (mountedRef.current && submitSeqRef.current === seq) {
        setSaving(false)
      }
    }
  }

  return (
    <TlModal
      title={initial ? '编辑话术 / 动作规则' : '新增客户话术 / 动作规则'}
      subtitle="配置触发模式、关键词/语义提示、自动回复话术与动作执行参数"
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
          placeholder="例如：物流发货说明 / 大客户线索转群"
          className="tl-input"
        />
      </div>

      <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
        <div>
          <label className="tl-label">规则类型</label>
          <TlSelect value={ruleType} onChange={setRuleType} options={RULE_TYPE_OPTIONS} ariaLabel="规则类型" />
        </div>
        <div>
          <label className="tl-label">匹配模式</label>
          <TlSelect value={matchMode} onChange={setMatchMode} options={MATCH_MODE_OPTIONS} ariaLabel="匹配模式" />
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
        <label className="tl-label">
          {matchMode === 'intent_llm' ? '语义意图示例/提示词（逗号分隔）' : '触发关键词（用逗号分隔）'}
        </label>
        <input
          value={keywordsText}
          onChange={(e) => setKeywordsText(e.target.value)}
          placeholder={matchMode === 'intent_llm' ? '例如：询问企业批量采购折扣，希望开发票走对公' : '例如：多少钱，报价，怎么买'}
          className="tl-input"
        />
      </div>

      {/* Dynamic Action Params */}
      {actionType === 'forward_to_group' && (
        <div className="rounded-2xl border border-emerald-200/80 bg-emerald-50/40 p-3.5">
          <label className="tl-label">目标内部微信群名称 *</label>
          <input
            value={targetGroup}
            onChange={(e) => setTargetGroup(e.target.value)}
            placeholder="例如：商务对接群"
            className="tl-input bg-white"
          />
        </div>
      )}

      {actionType === 'run_blueprint' && (
        <div className="rounded-2xl border border-emerald-200/80 bg-emerald-50/40 p-3.5">
          <label className="tl-label">选择要自动派发的灵指蓝图（或输入蓝图 code/ID）</label>
          {blueprints.length > 0 && (
            <select
              value={blueprintId}
              onChange={(e) => setBlueprintId(e.target.value)}
              className="tl-input mb-2 bg-white"
            >
              <option value="">-- 从已有蓝图选择 --</option>
              {blueprints.map((bp) => (
                <option key={bp.id} value={bp.id}>
                  {bp.name} ({bp.code})
                </option>
              ))}
            </select>
          )}
          <input
            value={blueprintId}
            onChange={(e) => setBlueprintId(e.target.value)}
            placeholder="蓝图 ID 或 code"
            className="tl-input bg-white"
          />
        </div>
      )}

      {actionType === 'tag_customer' && (
        <div className="rounded-2xl border border-emerald-200/80 bg-emerald-50/40 p-3.5">
          <label className="tl-label">命中后自动打上的客户标签（逗号分隔）</label>
          <input
            value={tagsText}
            onChange={(e) => setTagsText(e.target.value)}
            placeholder="例如：高意向大客户，咨询私有部署"
            className="tl-input bg-white"
          />
        </div>
      )}

      {actionType === 'escalate_human' && (
        <div className="grid grid-cols-1 gap-3 rounded-2xl border border-rose-200/80 bg-rose-50/40 p-3.5 sm:grid-cols-2">
          <div>
            <label className="tl-label">规则专属 Webhook（选填，留空用全局）</label>
            <input
              value={notifyWebhook}
              onChange={(e) => setNotifyWebhook(e.target.value)}
              placeholder="https://..."
              className="tl-input bg-white"
            />
          </div>
          <div>
            <label className="tl-label">规则专属告警邮箱（选填）</label>
            <input
              value={notifyEmail}
              onChange={(e) => setNotifyEmail(e.target.value)}
              placeholder="manager@company.com"
              className="tl-input bg-white"
            />
          </div>
        </div>
      )}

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

function RuleImportModal({
  subscriptionId,
  onClose,
  onImported,
  notify,
}: {
  subscriptionId: string
  onClose: () => void
  onImported: (count: number) => void
  notify: (msg: string) => void
}) {
  const [rawJson, setRawJson] = useState('')
  const [replaceExisting, setReplaceExisting] = useState(false)
  const [busy, setBusy] = useState(false)
  const mountedRef = useRef(true)
  const submitSeqRef = useRef(0)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      submitSeqRef.current += 1
    }
  }, [])

  const handleImport = async () => {
    const seq = ++submitSeqRef.current
    setBusy(true)
    try {
      const parsed = JSON.parse(rawJson)
      const list = Array.isArray(parsed) ? parsed : Array.isArray(parsed?.rules) ? parsed.rules : null
      if (!list || list.length === 0) {
        notify('JSON 格式无效：需要规则数组或包含 rules 数组的对象')
        return
      }
      const res = await api.importWeChatCsRules(list, replaceExisting, subscriptionId)
      if (!mountedRef.current || submitSeqRef.current !== seq) return
      onImported(res.imported_count)
    } catch (e: any) {
      if (!mountedRef.current || submitSeqRef.current !== seq) return
      notify(e.message || '解析或导入 JSON 失败')
    } finally {
      if (mountedRef.current && submitSeqRef.current === seq) {
        setBusy(false)
      }
    }
  }

  return (
    <TlModal
      title="批量导入话术与动作规则"
      subtitle="粘贴之前导出的 JSON 文件内容或规则数组，支持追加或覆盖导入"
      icon={<Upload className="h-4 w-4" />}
      maxWidth="max-w-xl"
      onClose={onClose}
      footer={
        <>
          <button type="button" onClick={onClose} className="tl-btn-secondary rounded-xl px-4 py-2 text-xs">
            取消
          </button>
          <button
            type="button"
            disabled={busy || !rawJson.trim()}
            onClick={handleImport}
            className="tl-btn-brand rounded-xl px-5 py-2 text-xs disabled:opacity-50"
          >
            {busy ? '导入中...' : '确认导入'}
          </button>
        </>
      }
    >
      <div>
        <label className="tl-label">规则 JSON 内容</label>
        <textarea
          rows={8}
          value={rawJson}
          onChange={(e) => setRawJson(e.target.value)}
          placeholder='{"rules":[{"name":"发货说明","trigger_keywords":["发货","快递"],"reply_template":"24小时内顺丰发出"}]}'
          className="tl-textarea font-mono text-xs"
        />
      </div>
      <div className="flex items-center justify-between rounded-2xl border border-slate-200 bg-slate-50 px-4 py-3">
        <div>
          <div className="text-xs font-bold text-slate-900">覆盖现有全部规则</div>
          <div className="text-[11px] text-slate-500">关闭时默认追加到现有规则库中</div>
        </div>
        <TlSwitch size="sm" checked={replaceExisting} onChange={setReplaceExisting} ariaLabel="覆盖现有规则" />
      </div>
    </TlModal>
  )
}

function CustomerEditorModal({
  initial,
  subscriptionId,
  onClose,
  onSaved,
}: {
  initial: WeChatCsCustomer | null
  subscriptionId: string
  onClose: () => void
  onSaved: () => void
}) {
  const [customerName, setCustomerName] = useState(initial?.customer_name || '')
  const [isGroup, setIsGroup] = useState(Boolean(initial?.is_group))
  const [humanTakeover, setHumanTakeover] = useState(initial ? initial.human_takeover : true)
  const [reason, setReason] = useState(initial?.takeover_reason || '')
  const [tagsText, setTagsText] = useState((initial?.tags || []).join('，'))
  const [saving, setSaving] = useState(false)
  const mountedRef = useRef(true)
  const submitSeqRef = useRef(0)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      submitSeqRef.current += 1
    }
  }, [])

  const submit = async () => {
    if (!customerName.trim()) return
    const seq = ++submitSeqRef.current
    setSaving(true)
    try {
      const tags = splitTokens(tagsText)
      if (initial) {
        await api.updateWeChatCsCustomer(initial.id, {
          human_takeover: humanTakeover,
          takeover_reason: reason,
          tags,
        })
      } else {
        await api.upsertWeChatCsCustomer({
          subscription_id: subscriptionId,
          customer_name: customerName.trim(),
          is_group: isGroup,
          human_takeover: humanTakeover,
          takeover_reason: reason,
          tags,
        })
      }
      if (!mountedRef.current || submitSeqRef.current !== seq) return
      onSaved()
    } finally {
      if (mountedRef.current && submitSeqRef.current === seq) {
        setSaving(false)
      }
    }
  }

  return (
    <TlModal
      title={initial ? `编辑客户：${initial.customer_name}` : '手动登记 / 静默客户'}
      subtitle="管理该客户的人工接管静默状态与业务标签"
      icon={<Users className="h-4 w-4" />}
      maxWidth="max-w-md"
      onClose={onClose}
      footer={
        <>
          <button type="button" onClick={onClose} className="tl-btn-secondary rounded-xl px-4 py-2 text-xs">
            取消
          </button>
          <button
            type="button"
            disabled={saving || !customerName.trim()}
            onClick={submit}
            className="tl-btn-brand rounded-xl px-5 py-2 text-xs disabled:opacity-50"
          >
            {saving ? '保存中...' : '保存'}
          </button>
        </>
      }
    >
      {!initial && (
        <>
          <div>
            <label className="tl-label">客户微信备注 / 昵称或群名 *</label>
            <input
              value={customerName}
              onChange={(e) => setCustomerName(e.target.value)}
              placeholder="例如：张总 / 商务VIP群"
              className="tl-input"
            />
          </div>
          <div className="flex items-center justify-between rounded-xl border border-slate-200 bg-slate-50 px-3.5 py-2.5">
            <span className="text-xs font-medium text-slate-700">这是一个微信群聊</span>
            <TlSwitch size="sm" checked={isGroup} onChange={setIsGroup} ariaLabel="是否为群聊" />
          </div>
        </>
      )}

      <div>
        <label className="tl-label">客户标签（逗号分隔）</label>
        <input
          value={tagsText}
          onChange={(e) => setTagsText(e.target.value)}
          placeholder="例如：VIP客户，大额采购，售后优先"
          className="tl-input"
        />
      </div>

      <div className="flex items-center justify-between rounded-xl border border-rose-200/80 bg-rose-50/50 px-3.5 py-2.5">
        <div>
          <div className="text-xs font-bold text-slate-900">人工接管静默（暂停 AI 回复）</div>
          <div className="text-[11px] text-slate-500">开启后自动巡检将跳过此客户</div>
        </div>
        <TlSwitch size="sm" checked={humanTakeover} onChange={setHumanTakeover} ariaLabel="人工接管静默" />
      </div>

      {humanTakeover && (
        <div>
          <label className="tl-label">接管原因 / 备注</label>
          <input
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            placeholder="例如：大客户定制报价，由商务手动沟通"
            className="tl-input"
          />
        </div>
      )}
    </TlModal>
  )
}

function CreateInstanceModal({
  deviceOptions,
  onClose,
  onCreated,
  notify,
}: {
  deviceOptions: TlSelectOption<string>[]
  onClose: () => void
  onCreated: (newSubId: string, newToken: string | null) => void
  notify: (msg: string) => void
}) {
  const [accountLabel, setAccountLabel] = useState('')
  const [wechatAccountName, setWechatAccountName] = useState('')
  const [wechatId, setWechatId] = useState('')
  const [cloneSlot, setCloneSlot] = useState<'primary' | 'clone'>('primary')
  const [deviceId, setDeviceId] = useState('')
  const [mode, setMode] = useState<'hybrid' | 'external_mcp' | 'official_agent'>('external_mcp')
  const [saving, setSaving] = useState(false)
  const mountedRef = useRef(true)
  const submitSeqRef = useRef(0)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      submitSeqRef.current += 1
    }
  }, [])

  const submit = async () => {
    if (!accountLabel.trim() && !wechatAccountName.trim()) {
      notify('请填写实例显示名称或微信客服昵称')
      return
    }
    const seq = ++submitSeqRef.current
    setSaving(true)
    try {
      const res = await api.createWeChatCsInstance({
        account_label: accountLabel.trim(),
        wechat_account_name: wechatAccountName.trim(),
        wechat_id: wechatId.trim(),
        wechat_clone_slot: cloneSlot,
        bound_device_id: deviceId,
        mode,
        external_reply_only: mode === 'external_mcp',
      })
      if (!mountedRef.current || submitSeqRef.current !== seq) return
      onCreated(res.subscription.id, res.new_mcp_token)
    } catch (e: any) {
      if (!mountedRef.current || submitSeqRef.current !== seq) return
      notify(e.message || '创建客服实例失败')
    } finally {
      if (mountedRef.current && submitSeqRef.current === seq) {
        setSaving(false)
      }
    }
  }

  return (
    <TlModal
      title="新增独立微信客服实例"
      subtitle="每个实例拥有独立客服微信号、MCP 密钥、客户隔离状态与 1:1 外部 Agent 名额"
      icon={<Bot className="h-4 w-4" />}
      maxWidth="max-w-lg"
      onClose={onClose}
      footer={
        <>
          <button type="button" onClick={onClose} className="tl-btn-secondary rounded-xl px-4 py-2 text-xs">
            取消
          </button>
          <button
            type="button"
            disabled={saving}
            onClick={submit}
            className="tl-btn-brand rounded-xl px-5 py-2 text-xs disabled:opacity-50"
          >
            {saving ? '创建中...' : '创建客服实例'}
          </button>
        </>
      }
    >
      <div>
        <label className="tl-label">实例名称（例如：北区售后客服）*</label>
        <input
          value={accountLabel}
          onChange={(e) => setAccountLabel(e.target.value)}
          placeholder="例如：北区售后客服"
          className="tl-input"
        />
      </div>
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div>
          <label className="tl-label">微信客服昵称</label>
          <input
            value={wechatAccountName}
            onChange={(e) => setWechatAccountName(e.target.value)}
            placeholder="例如：售后小灵"
            className="tl-input"
          />
        </div>
        <div>
          <label className="tl-label">微信号 (WeChat ID)</label>
          <input
            value={wechatId}
            onChange={(e) => setWechatId(e.target.value)}
            placeholder="例如：cs_after_02"
            className="tl-input"
          />
        </div>
      </div>
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div>
          <label className="tl-label">绑定手机设备</label>
          <TlSelect value={deviceId} onChange={setDeviceId} options={deviceOptions} ariaLabel="绑定手机设备" />
        </div>
        <div>
          <label className="tl-label">微信登录槽位</label>
          <TlSelect value={cloneSlot} onChange={setCloneSlot} options={CLONE_SLOT_OPTIONS} ariaLabel="微信登录槽位" />
        </div>
      </div>
      <div>
        <label className="tl-label">运行模式</label>
        <div className="grid grid-cols-3 gap-2">
          {[
            { id: 'external_mcp' as const, label: '纯外部 Agent' },
            { id: 'hybrid' as const, label: '混合模式' },
            { id: 'official_agent' as const, label: '官方全托管' },
          ].map((m) => (
            <button
              key={m.id}
              type="button"
              onClick={() => setMode(m.id)}
              className={`rounded-xl border px-3 py-2 text-xs font-semibold transition ${
                mode === m.id
                  ? 'border-emerald-500 bg-emerald-50 text-emerald-900'
                  : 'border-slate-200 bg-white text-slate-600'
              }`}
            >
              {m.label}
            </button>
          ))}
        </div>
      </div>
    </TlModal>
  )
}

function normalizeConsentCode(raw: string): string {
  return raw.replace(/[^A-Za-z0-9]/g, '').toUpperCase().slice(0, 8)
}

function SuperBotsConsentModal({
  initialCode,
  defaultSubscriptionId,
  onClose,
  onCompleted,
  notify,
}: {
  initialCode: string
  defaultSubscriptionId: string
  onClose: () => void
  onCompleted: (subscriptionId?: string) => void
  notify: (msg: string) => void
}) {
  const [userCode, setUserCode] = useState(() => normalizeConsentCode(initialCode))
  const [loading, setLoading] = useState(false)
  const [busy, setBusy] = useState(false)
  const [ctx, setCtx] = useState<SuperBotsConsentContext | null>(null)
  const [chosenSubId, setChosenSubId] = useState(defaultSubscriptionId)
  const [errMsg, setErrMsg] = useState('')
  const requestSeqRef = useRef(0)
  const currentCodeRef = useRef(normalizeConsentCode(initialCode))
  const mountedRef = useRef(true)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      requestSeqRef.current += 1
    }
  }, [])

  const handleUserCodeChange = (rawValue: string) => {
    const next = normalizeConsentCode(rawValue)
    if (next === userCode) return
    requestSeqRef.current += 1
    currentCodeRef.current = next
    setUserCode(next)
    setLoading(false)
    setCtx(null)
    setChosenSubId('')
    setErrMsg('')
  }

  const fetchConsent = async (rawCode: string) => {
    const clean = normalizeConsentCode(rawCode)
    const seq = ++requestSeqRef.current
    currentCodeRef.current = clean
    setUserCode(clean)
    if (!clean) {
      setLoading(false)
      setCtx(null)
      setChosenSubId('')
      setErrMsg('')
      return
    }
    setLoading(true)
    setErrMsg('')
    setCtx(null)
    setChosenSubId('')
    try {
      const res = await api.getSuperBotsConsent(clean)
      if (!mountedRef.current || seq !== requestSeqRef.current || currentCodeRef.current !== clean) {
        return
      }
      const responseCode = normalizeConsentCode(res.user_code || '')
      if ((responseCode && responseCode !== clean) || (res.found && responseCode !== clean)) {
        setCtx(null)
        setChosenSubId('')
        setErrMsg('返回的授权核对码与当前输入不一致，请重新核对')
        return
      }
      setCtx(res)
      const preferredId = chosenSubId || defaultSubscriptionId
      const eligibleFirst = res.instances.find((x) => x.eligible)
      const currentOk = res.instances.find((x) => x.id === preferredId && x.eligible)
      if (currentOk) {
        setChosenSubId(currentOk.id)
      } else if (eligibleFirst) {
        setChosenSubId(eligibleFirst.id)
      } else {
        setChosenSubId('')
      }
    } catch (e: any) {
      if (!mountedRef.current || seq !== requestSeqRef.current || currentCodeRef.current !== clean) {
        return
      }
      setCtx(null)
      setChosenSubId('')
      setErrMsg(e.message || '查询授权请求失败')
    } finally {
      if (mountedRef.current && seq === requestSeqRef.current && currentCodeRef.current === clean) {
        setLoading(false)
      }
    }
  }

  useEffect(() => {
    if (initialCode) {
      fetchConsent(initialCode)
    }
  }, [initialCode])

  const normalizedInputCode = normalizeConsentCode(userCode)
  const responseUserCode = normalizeConsentCode(ctx?.user_code || '')
  const ctxMatchesInput = Boolean(
    ctx &&
    normalizedInputCode.length === 8 &&
    (!ctx.found ? !responseUserCode || responseUserCode === normalizedInputCode : responseUserCode === normalizedInputCode)
  )
  const canActOnCtx = Boolean(ctxMatchesInput && ctx?.found && ctx.status === 'pending' && !loading && !busy)
  const selectedInst = ctxMatchesInput ? ctx?.instances.find((x) => x.id === chosenSubId) || null : null
  const canApprove = Boolean(canActOnCtx && selectedInst?.eligible)
  const canDeny = canActOnCtx

  const handleApprove = async () => {
    if (!canApprove || !ctx) return
    const targetCode = normalizeConsentCode(ctx.user_code || '')
    if (!targetCode || targetCode !== normalizeConsentCode(userCode)) return
    const seq = ++requestSeqRef.current
    setBusy(true)
    setErrMsg('')
    try {
      const res = await api.approveSuperBotsConsent(targetCode, chosenSubId)
      if (!mountedRef.current || requestSeqRef.current !== seq || currentCodeRef.current !== targetCode) {
        return
      }
      notify(`已批准 SuperBots 接入「${res.account_label || res.wechat_account_name || '所选客服实例'}」`)
      onCompleted(res.subscription_id)
    } catch (e: any) {
      if (!mountedRef.current || requestSeqRef.current !== seq || currentCodeRef.current !== targetCode) {
        return
      }
      const msg = e.message || '批准授权失败'
      setErrMsg(msg)
      notify(msg)
      if (currentCodeRef.current === targetCode) {
        await fetchConsent(targetCode)
      }
    } finally {
      if (mountedRef.current) {
        setBusy(false)
      }
    }
  }

  const handleDeny = async () => {
    if (!canDeny || !ctx) return
    const targetCode = normalizeConsentCode(ctx.user_code || '')
    if (!targetCode || targetCode !== normalizeConsentCode(userCode)) return
    const seq = ++requestSeqRef.current
    setBusy(true)
    setErrMsg('')
    try {
      await api.denySuperBotsConsent(targetCode)
      if (!mountedRef.current || requestSeqRef.current !== seq || currentCodeRef.current !== targetCode) {
        return
      }
      notify('已拒绝并取消本次 SuperBots 授权')
      onCompleted()
    } catch (e: any) {
      if (!mountedRef.current || requestSeqRef.current !== seq || currentCodeRef.current !== targetCode) {
        return
      }
      const msg = e.message || '取消授权失败'
      setErrMsg(msg)
      notify(msg)
    } finally {
      if (mountedRef.current) {
        setBusy(false)
      }
    }
  }

  const statusText = !ctx || !ctxMatchesInput
    ? ''
    : !ctx.found
    ? '未找到对应授权核对码，请核对后重试或在 SuperBots 重新发起'
    : ctx.status === 'pending'
    ? `待您确认（约 ${Math.max(1, Math.ceil(ctx.expires_in / 60))} 分钟内有效）`
    : ctx.status === 'expired'
    ? '该授权请求已过期，请在 SuperBots 重新发起'
    : ctx.status === 'denied'
    ? '该授权请求已拒绝'
    : '该授权请求已处理完成'

  return (
    <TlModal
      title="确认授权 SuperBots 接入微信客服"
      subtitle="请核对 SuperBots 显示的 8 位核对码、授权权限范围，并选择要授权的微信客服实例"
      icon={<ShieldCheck className="h-4 w-4" />}
      maxWidth="max-w-xl"
      onClose={onClose}
      footer={
        <>
          <button type="button" onClick={onClose} className="tl-btn-secondary rounded-xl px-4 py-2 text-xs">
            关闭
          </button>
          {canDeny && (
            <button
              type="button"
              disabled={!canDeny || busy}
              onClick={handleDeny}
              className="tl-btn-danger rounded-xl px-4 py-2 text-xs disabled:opacity-50"
            >
              拒绝并取消
            </button>
          )}
          <button
            type="button"
            disabled={!canApprove}
            onClick={handleApprove}
            className="tl-btn-brand rounded-xl px-5 py-2 text-xs disabled:opacity-45"
          >
            {busy ? '处理中...' : '确认批准接入'}
          </button>
        </>
      }
    >
      <div className="space-y-4">
        <div className="rounded-2xl border border-slate-200 bg-slate-50/80 p-4">
          <label className="tl-label">8 位授权核对码</label>
          <div className="flex gap-2">
            <input
              value={userCode}
              disabled={busy}
              onChange={(e) => handleUserCodeChange(e.target.value)}
              placeholder="例如：ABCDEFGH"
              className="tl-input bg-white font-mono text-base font-bold tracking-[0.2em]"
            />
            <button
              type="button"
              disabled={loading || busy || userCode.length < 8}
              onClick={() => fetchConsent(userCode)}
              className="tl-btn-secondary shrink-0 rounded-xl px-4 text-xs disabled:opacity-45"
            >
              {loading ? '核对中...' : '核对'}
            </button>
          </div>
          {ctx && ctxMatchesInput && (
            <div className={`mt-2 text-xs font-medium ${ctx.found && ctx.status === 'pending' ? 'text-emerald-700' : 'text-rose-600'}`}>
              {statusText}
            </div>
          )}
        </div>

        {errMsg && (
          <div className="rounded-2xl border border-rose-200 bg-rose-50 px-4 py-2.5 text-xs text-rose-700">
            {errMsg}
          </div>
        )}

        {ctx && ctxMatchesInput && (
          <>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div className="rounded-2xl border border-emerald-200/80 bg-emerald-50/50 p-3.5">
                <div className="text-xs font-bold text-emerald-900">本次授予权限</div>
                <ul className="mt-2 space-y-1 text-[11px] leading-relaxed text-emerald-800">
                  {ctx.permissions.map((p) => (
                    <li key={p}>• {p}</li>
                  ))}
                </ul>
              </div>
              <div className="rounded-2xl border border-slate-200 bg-slate-50/70 p-3.5">
                <div className="text-xs font-bold text-slate-800">明确排除权限</div>
                <ul className="mt-2 space-y-1 text-[11px] leading-relaxed text-slate-600">
                  {ctx.excluded_permissions.map((p) => (
                    <li key={p}>• {p}</li>
                  ))}
                </ul>
              </div>
            </div>

            <div>
              <div className="tl-label">选择授权的客服微信号（仅限资料完整且仅外部接待的空闲实例）</div>
              {ctx.instances.length === 0 ? (
                <div className="rounded-2xl border border-slate-200 bg-slate-50 p-4 text-center text-xs text-slate-500">
                  暂无可管理的微信客服实例，请先新建并绑定手机与微信号。
                </div>
              ) : (
                <div className="max-h-64 space-y-2.5 overflow-y-auto pr-1">
                  {ctx.instances.map((inst) => {
                    const selected = inst.id === chosenSubId
                    return (
                      <button
                        key={inst.id}
                        type="button"
                        disabled={!inst.eligible}
                        onClick={() => setChosenSubId(inst.id)}
                        className={`w-full rounded-2xl border p-3.5 text-left transition ${
                          !inst.eligible
                            ? 'cursor-not-allowed border-slate-200 bg-slate-50/80 opacity-85'
                            : selected
                            ? 'border-emerald-500 bg-emerald-50/80 ring-1 ring-emerald-200'
                            : 'border-slate-200 bg-white hover:border-slate-300'
                        }`}
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <div className="flex flex-wrap items-center gap-2">
                            <span className="text-xs font-bold text-slate-900">
                              {inst.account_label}
                              {inst.wechat_account_name && inst.wechat_account_name !== inst.account_label
                                ? ` · ${inst.wechat_account_name}`
                                : ''}
                            </span>
                            <span className="rounded bg-slate-100 px-1.5 py-0.5 text-[10px] text-slate-600">
                              {inst.wechat_id ? `微信号：${inst.wechat_id}` : '未填写微信号'}
                            </span>
                            <span className="rounded bg-slate-100 px-1.5 py-0.5 text-[10px] text-slate-600">
                              {inst.wechat_clone_slot === 'clone' ? '分身' : '主微信'}
                            </span>
                          </div>
                          <span
                            className={`rounded-full px-2 py-0.5 text-[10px] font-semibold ${
                              inst.eligible
                                ? 'bg-emerald-100 text-emerald-800'
                                : 'bg-rose-100 text-rose-700'
                            }`}
                          >
                            {inst.eligible ? '可授权' : '不可批准'}
                          </span>
                        </div>
                        <div className="mt-1.5 flex flex-wrap gap-2 text-[11px] text-slate-500">
                          <span>
                            手机设备：
                            {inst.bound_device_model
                              ? `${inst.bound_device_model}（${inst.bound_device_online ? '在线' : '离线'}）`
                              : inst.bound_device_id
                              ? `已绑定（${inst.bound_device_online ? '在线' : '离线'}）`
                              : '未绑定'}
                          </span>
                          <span>接待模式：{inst.external_reply_only ? '仅外部接待' : '非仅外部接待'}</span>
                        </div>
                        {!inst.eligible && inst.missing_fields.length > 0 && (
                          <div className="mt-2 rounded-xl border border-rose-200 bg-rose-50 px-2.5 py-1.5 text-[11px] font-medium text-rose-700">
                            请先补充或调整：{inst.missing_fields.join('；')}
                          </div>
                        )}
                      </button>
                    )
                  })}
                </div>
              )}
            </div>
          </>
        )}
      </div>
    </TlModal>
  )
}
