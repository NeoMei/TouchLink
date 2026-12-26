import { useEffect, useState } from 'react'
import {
  Activity,
  ArrowUpRight,
  Award,
  BatteryCharging,
  Bot,
  CheckCircle2,
  Cpu,
  Layers,
  LogOut,
  Pause,
  Play,
  Plus,
  RefreshCw,
  Rocket,
  ShieldCheck,
  Smartphone,
  Sparkles,
  Upload,
  Video,
  Wallet as WalletIcon,
  Wifi,
  XCircle,
} from 'lucide-react'
import {
  api,
  AuthConfig,
  Blueprint,
  Bounty,
  DeviceItem,
  ExecutionSummary,
  fmtTokens,
  fmtYuan,
  getToken,
  getUniHubToken,
  setToken,
  setUniHubToken,
  Submission,
  UserInfo,
  WalletInfo,
} from './api'
import {
  BUCKET_LABEL,
  DISPATCH_LABEL,
  fmtTime,
  LEDGER_TYPE_LABEL,
  ROLE_LABEL,
  formatLedgerMemo,
  sanitizeUserMessage,
  SOURCE_TYPE_LABEL,
  VERIFY_LABEL,
  VISIBILITY_LABEL,
} from './formatters'
import { ReplayModal, StatusBadge } from './components/ReplayModal'
import { PublishBountyModal, UploadBlueprintModal } from './components/CreateModals'
import { StorePanel } from './components/StorePanel'
import { WeChatCsPanel } from './components/WeChatCsPanel'
import { TlSegmentedTabs } from './components/UiPrimitives'

type Section = 'dashboard' | 'wechat_cs' | 'blueprints' | 'bounties' | 'executions' | 'reviews' | 'devices' | 'wallet'

const LOGO_URL = '/console/touchlink-logo.svg'
const SUPERBOTS_CODE_STORAGE_KEY = 'tl_superbots_code'

function normalizeSuperBotsCode(raw: string | null): string {
  return (raw || '').replace(/[^A-Za-z0-9]/g, '').toUpperCase().slice(0, 8)
}

export default function App() {
  const [authCfg, setAuthCfg] = useState<AuthConfig | null>(null)
  const [user, setUser] = useState<UserInfo | null>(null)
  const [wallet, setWallet] = useState<WalletInfo | null>(null)
  const [booting, setBooting] = useState(true)
  const [loginErr, setLoginErr] = useState('')
  const [uhMode, setUhMode] = useState<'code' | 'password' | 'register'>('code')
  const [uhIdType, setUhIdType] = useState<'email' | 'phone'>('email')
  const [uhIdentifier, setUhIdentifier] = useState('')
  const [uhPassword, setUhPassword] = useState('')
  const [uhVerifId, setUhVerifId] = useState('')
  const [uhSentKey, setUhSentKey] = useState('')
  const [uhCooldown, setUhCooldown] = useState(0)
  const [uhCode, setUhCode] = useState('')
  const [uhBusy, setUhBusy] = useState(false)

  const [superbotsCode, setSuperbotsCode] = useState<string>(() => {
    const fromUrl = normalizeSuperBotsCode(new URLSearchParams(window.location.search).get('superbots_code'))
    if (fromUrl) {
      sessionStorage.setItem(SUPERBOTS_CODE_STORAGE_KEY, fromUrl)
      return fromUrl
    }
    return normalizeSuperBotsCode(sessionStorage.getItem(SUPERBOTS_CODE_STORAGE_KEY))
  })
  const [managerSubscriptionId, setManagerSubscriptionId] = useState<string>(() => {
    return (new URLSearchParams(window.location.search).get('manager_subscription') || '').trim()
  })
  const [section, setSection] = useState<Section>(() => {
    const sp = new URLSearchParams(window.location.search)
    if (
      normalizeSuperBotsCode(sp.get('superbots_code')) ||
      normalizeSuperBotsCode(sessionStorage.getItem(SUPERBOTS_CODE_STORAGE_KEY)) ||
      (sp.get('manager_subscription') || '').trim()
    ) {
      return 'wechat_cs'
    }
    const p = sp.get('section')
    if (p && ['dashboard', 'wechat_cs', 'blueprints', 'bounties', 'executions', 'reviews', 'devices', 'wallet'].includes(p)) {
      return p as Section
    }
    return 'dashboard'
  })
  const [storeTab, setStoreTab] = useState<'service_sub' | 'bounty_fund' | 'ai_token' | 'hardware'>(() => {
    const t = new URLSearchParams(window.location.search).get('tab')
    if (t === 'service_sub' || t === 'ai_token' || t === 'hardware' || t === 'bounty_fund') return t
    return 'service_sub'
  })
  const [overview, setOverview] = useState<{ metrics: Record<string, number>; recent_executions: any[] } | null>(null)
  const [blueprints, setBlueprints] = useState<Blueprint[]>([])
  const [bounties, setBounties] = useState<Bounty[]>([])
  const [bountyScope, setBountyScope] = useState<'all' | 'private' | 'marketplace'>('all')
  const [executions, setExecutions] = useState<ExecutionSummary[]>([])
  const [submissions, setSubmissions] = useState<Submission[]>([])
  const [devices, setDevices] = useState<DeviceItem[]>([])
  const [deviceFilter, setDeviceFilter] = useState<'all' | 'phone' | 'esp32'>('all')
  const [walletDetail, setWalletDetail] = useState<{
    wallet: WalletInfo
    claimable_submissions: any[]
    ledger: any[]
  } | null>(null)

  const [replayTaskId, setReplayTaskId] = useState<string | null>(null)
  const [showUploadBp, setShowUploadBp] = useState(false)
  const [publishForBp, setPublishForBp] = useState<Blueprint | null | undefined>(undefined)
  const [toast, setToast] = useState('')

  const notify = (msg: string) => {
    setToast(msg)
    setTimeout(() => setToast(''), 3800)
  }

  const clearSuperBotsCode = () => {
    setSuperbotsCode('')
    sessionStorage.removeItem(SUPERBOTS_CODE_STORAGE_KEY)
    const params = new URLSearchParams(window.location.search)
    if (params.has('superbots_code')) {
      params.delete('superbots_code')
      const qs = params.toString()
      window.history.replaceState({}, '', qs ? `${window.location.pathname}?${qs}` : window.location.pathname)
    }
  }

  const updateManagerSubscriptionUrl = (subId: string) => {
    const clean = (subId || '').trim()
    setManagerSubscriptionId(clean)
    const params = new URLSearchParams(window.location.search)
    if (clean) {
      params.set('section', 'wechat_cs')
      params.set('manager_subscription', clean)
    } else {
      params.delete('manager_subscription')
    }
    const qs = params.toString()
    window.history.replaceState({}, '', qs ? `${window.location.pathname}?${qs}` : window.location.pathname)
  }

  useEffect(() => {
    const syncFromUrl = () => {
      const sp = new URLSearchParams(window.location.search)
      const mgrSub = (sp.get('manager_subscription') || '').trim()
      setManagerSubscriptionId(mgrSub)
      if (mgrSub) {
        setSection('wechat_cs')
      } else {
        const sec = sp.get('section')
        if (sec && ['dashboard', 'wechat_cs', 'blueprints', 'bounties', 'executions', 'reviews', 'devices', 'wallet'].includes(sec)) {
          setSection(sec as Section)
        }
      }
    }
    window.addEventListener('popstate', syncFromUrl)
    return () => window.removeEventListener('popstate', syncFromUrl)
  }, [])

  useEffect(() => {
    const params = new URLSearchParams(window.location.search)
    const cbToken = params.get('token')
    const urlCode = normalizeSuperBotsCode(params.get('superbots_code'))
    const urlMgrSub = (params.get('manager_subscription') || '').trim()
    if (urlCode) {
      setSuperbotsCode(urlCode)
      sessionStorage.setItem(SUPERBOTS_CODE_STORAGE_KEY, urlCode)
      setSection('wechat_cs')
    } else if (normalizeSuperBotsCode(sessionStorage.getItem(SUPERBOTS_CODE_STORAGE_KEY))) {
      setSection('wechat_cs')
    }
    if (urlMgrSub) {
      setManagerSubscriptionId(urlMgrSub)
      setSection('wechat_cs')
    }
    let urlDirty = false
    for (const k of ['device_code', 'channel_token', 'mcp_token']) {
      if (params.has(k)) {
        params.delete(k)
        urlDirty = true
      }
    }
    if (cbToken) {
      setToken(cbToken)
      params.delete('token')
      urlDirty = true
    }
    if (urlDirty) {
      const qs = params.toString()
      window.history.replaceState({}, '', qs ? `${window.location.pathname}?${qs}` : window.location.pathname)
    }

    ;(async () => {
      try {
        const cfg = await api.authConfig()
        setAuthCfg(cfg)
        if (getToken()) {
          const me = await api.me()
          setUser(me.user)
          setWallet(me.wallet)
        }
      } catch {
        setToken('')
      } finally {
        setBooting(false)
      }
    })()
  }, [])

  const loadSectionData = async (sec: Section = section, scope = bountyScope) => {
    if (!getToken()) return
    try {
      const [me, devs] = await Promise.all([api.me(), api.listDevices()])
      setUser(me.user)
      setWallet(me.wallet)
      setDevices(devs)

      if (sec === 'dashboard') {
        const [ov, bnts, bps] = await Promise.all([api.overview(), api.listBounties('all'), api.listBlueprints()])
        setOverview(ov)
        setBounties(bnts)
        setBlueprints(bps)
      } else if (sec === 'blueprints') {
        setBlueprints(await api.listBlueprints())
      } else if (sec === 'bounties') {
        const [bps, bnts] = await Promise.all([api.listBlueprints(), api.listBounties(scope)])
        setBlueprints(bps)
        setBounties(bnts)
      } else if (sec === 'executions') {
        setExecutions(await api.listExecutions())
      } else if (sec === 'reviews') {
        setSubmissions(await api.listSubmissions())
      } else if (sec === 'wallet') {
        setWalletDetail(await api.wallet())
      }
    } catch (e: any) {
      notify(`数据刷新失败: ${e.message}`)
    }
  }

  useEffect(() => {
    if (user) {
      loadSectionData(section, bountyScope)
    }
  }, [user?.id, section, bountyScope])

  useEffect(() => {
    if (uhCooldown <= 0) return
    const timer = window.setTimeout(() => setUhCooldown((c) => Math.max(0, c - 1)), 1000)
    return () => window.clearTimeout(timer)
  }, [uhCooldown])

  const handleUniHubNativeLogin = async () => {
    setLoginErr('')
    setUhBusy(true)
    try {
      const res =
        uhMode === 'password'
          ? await api.unihubNativeLogin(uhIdType, uhIdentifier, uhPassword)
          : await api.unihubVerifyCode(uhVerifId, uhCode, uhMode === 'register' ? uhPassword : '')
      setToken(res.access_token)
      setUniHubToken(res.unihub_access_token)
      setUser(res.user)
      setWallet(res.wallet)
    } catch (e: any) {
      setLoginErr(sanitizeUserMessage(e.message) || '灵指登录失败，请检查账号或验证码')
    } finally {
      setUhBusy(false)
    }
  }

  const handleUniHubSendCode = async () => {
    setLoginErr('')
    setUhBusy(true)
    const intent = uhMode === 'register' ? 'register' : 'login'
    const targetKey = `${intent}:${uhIdType}:${uhIdentifier.trim().toLowerCase()}`
    try {
      if (uhVerifId && uhSentKey === targetKey) {
        const res = await api.unihubResendCode(uhVerifId)
        setUhCooldown(Math.max(15, Number(res.resendAfter || 60)))
      } else {
        const res = await api.unihubSendCode(uhIdType, uhIdentifier, intent)
        setUhVerifId(res.verificationId)
        setUhSentKey(targetKey)
        setUhCooldown(Math.max(15, Number(res.resendAfter || 60)))
      }
      notify('验证码已发送，请查收')
    } catch (e: any) {
      setLoginErr(sanitizeUserMessage(e.message) || '发送验证码失败')
    } finally {
      setUhBusy(false)
    }
  }

  const handleDevLogin = async () => {
    setLoginErr('')
    try {
      const res = await api.devLogin('demo_admin', 'admin')
      setToken(res.access_token)
      setUser(res.user)
      setWallet(res.wallet)
    } catch (e: any) {
      setLoginErr(sanitizeUserMessage(e.message) || '演示登录失败')
    }
  }

  if (booting) {
    return (
      <div className="flex min-h-screen flex-col items-center justify-center gap-3 bg-[#F5F7FA] text-slate-500">
        <img src={LOGO_URL} alt="TouchLink" className="h-12 w-12 rounded-2xl bg-white p-2 shadow-sm ring-1 ring-slate-200/80" />
        <span className="text-sm font-medium">正在连接灵指中枢...</span>
      </div>
    )
  }

  // ==================== SPLIT-SCREEN LIGHT BRAND LOGIN ====================
  if (!user) {
    return (
      <div className="grid min-h-screen grid-cols-1 lg:grid-cols-12 bg-white">
        {/* Left Brand Showcase */}
        <div className="tl-login-mesh relative hidden flex-col justify-between overflow-hidden border-r border-slate-200/70 p-12 lg:col-span-7 lg:flex">
          {/* Decorative touch ripple rings */}
          <div className="pointer-events-none absolute -right-24 -bottom-24 h-[420px] w-[420px] rounded-full border border-emerald-400/20" />
          <div className="pointer-events-none absolute -right-10 -bottom-10 h-[280px] w-[280px] rounded-full border border-cyan-400/25" />

          <div className="flex items-center justify-between gap-3.5">
            <a href="/" className="flex items-center gap-3.5 group">
              <img src={LOGO_URL} alt="TouchLink 灵指" className="h-11 w-11 rounded-2xl bg-white p-1.5 shadow-sm ring-1 ring-slate-200/80 transition group-hover:ring-emerald-300" />
              <div>
                <div className="text-lg font-bold tracking-tight text-slate-900">TouchLink · 灵指</div>
                <div className="text-xs text-slate-500">软硬双驱移动端 Agent 与悬赏任务平台</div>
              </div>
            </a>
            <a
              href="/"
              className="rounded-xl border border-slate-200 bg-white/80 px-3 py-1.5 text-xs font-medium text-slate-600 shadow-2xs transition hover:border-emerald-300 hover:text-emerald-700"
            >
              ← 返回产品主页
            </a>
          </div>

          <div className="max-w-lg space-y-6">
            <div className="inline-flex items-center gap-2 rounded-full border border-emerald-200 bg-white/80 px-3.5 py-1.5 text-xs font-medium text-emerald-700 shadow-xs backdrop-blur">
              <span className="h-2 w-2 rounded-full bg-emerald-500" />
              Server 中枢已就绪 · 统一账号与托管结算
            </div>
            <h1 className="text-4xl font-bold leading-tight tracking-tight text-slate-900">
              把每一次手机操作，
              <br />
              沉淀为可复用、可悬赏的
              <span className="bg-gradient-to-r from-emerald-600 to-cyan-600 bg-clip-text text-transparent">
                智能任务资产
              </span>
            </h1>
            <p className="text-sm leading-relaxed text-slate-600">
              L1 原生直达 + L2 语义树 + L3 ESP32-S3 物理蓝牙触控三层协同。支持 App 示教录制上传、Server 可视化编排发布、微信视频号自动归档与全链路步骤截图回放。
            </p>
            <div className="grid grid-cols-3 gap-3 pt-2">
              {[
                { title: '软硬双驱防风控', desc: 'ESP32 物理触控兜底' },
                { title: '示教录制即蓝图', desc: '操作一遍自动编译' },
                { title: '双式托管结算', desc: '复式记账秒领赏金' },
              ].map((f) => (
                <div key={f.title} className="rounded-2xl border border-white/80 bg-white/75 p-3.5 shadow-xs backdrop-blur">
                  <div className="text-xs font-semibold text-slate-900">{f.title}</div>
                  <div className="mt-1 text-[11px] text-slate-500">{f.desc}</div>
                </div>
              ))}
            </div>
          </div>

          <div className="text-xs text-slate-400">TouchLink Console v0.5 · Hybrid Soft + Hardware HID Mobile Agent Platform</div>
        </div>

        {/* Right Clean White Auth Panel */}
        <div className="flex items-center justify-center bg-[#F8FAFC] p-6 lg:col-span-5">
          <div className="w-full max-w-md rounded-3xl border border-slate-200/90 bg-white p-8 shadow-xl shadow-slate-200/60">
            <div className="mb-6 flex items-center gap-3 lg:hidden">
              <img src={LOGO_URL} alt="TouchLink" className="h-10 w-10 rounded-xl shadow" />
              <div className="text-lg font-bold text-slate-900">TouchLink · 灵指中枢</div>
            </div>

            <div className="mb-6">
              <h2 className="text-xl font-bold text-slate-900">欢迎回到灵指控制台</h2>
              <p className="mt-1 text-xs text-slate-500">登录灵指账号，自动同步钱包余额与设备池</p>
              {superbotsCode && (
                <div className="mt-3 rounded-2xl border border-emerald-200 bg-emerald-50/80 px-3.5 py-2.5 text-xs text-emerald-900">
                  正在进行 SuperBots 微信客服授权（核对码 <code className="font-mono font-bold">{superbotsCode}</code>），登录后将自动进入确认界面。
                </div>
              )}
            </div>

            {authCfg?.unihub_enabled && (
              <div className="space-y-3.5">
                <TlSegmentedTabs
                  fullWidth
                  value={uhMode}
                  onChange={(m) => {
                    setUhMode(m)
                    setLoginErr('')
                    setUhVerifId('')
                    setUhCode('')
                  }}
                  items={[
                    { id: 'code', label: '验证码登录' },
                    { id: 'password', label: '密码登录' },
                    { id: 'register', label: '注册账号' },
                  ]}
                />

                <div className="flex gap-2 text-xs">
                  {(['email', 'phone'] as const).map((t) => (
                    <button
                      key={t}
                      onClick={() => {
                        setUhIdType(t)
                        setLoginErr('')
                        setUhVerifId('')
                      }}
                      className={`rounded-xl border px-3 py-1.5 font-semibold transition ${
                        uhIdType === t
                          ? 'border-emerald-300 bg-emerald-50 text-emerald-700'
                          : 'border-slate-200 bg-white text-slate-500 hover:bg-slate-50'
                      }`}
                    >
                      {t === 'email' ? '邮箱账号' : '手机号'}
                    </button>
                  ))}
                </div>

                <div>
                  <label className="tl-label">
                    {uhIdType === 'email' ? '邮箱账号' : '手机号'}
                  </label>
                  <input
                    value={uhIdentifier}
                    onChange={(e) => {
                      const v = e.target.value
                      setUhIdentifier(v)
                      if (v.includes('@') && uhIdType === 'phone') setUhIdType('email')
                    }}
                    placeholder={uhIdType === 'email' ? 'name@example.com' : '13800138000'}
                    className="tl-input"
                  />
                </div>

                {(uhMode === 'code' || uhMode === 'register') && (
                  <div>
                    <label className="tl-label">动态验证码</label>
                    <div className="flex gap-2">
                      <input
                        value={uhCode}
                        onChange={(e) => setUhCode(e.target.value.replace(/\D/g, '').slice(0, 8))}
                        placeholder="6 位验证码"
                        className="tl-input flex-1"
                      />
                      <button
                        disabled={uhBusy || !uhIdentifier.trim() || uhCooldown > 0}
                        onClick={handleUniHubSendCode}
                        className="tl-btn-soft shrink-0 rounded-xl px-3.5 text-xs disabled:opacity-40"
                      >
                        {uhCooldown > 0
                          ? `${uhCooldown}s 后重发`
                          : uhVerifId && uhSentKey === `${uhMode === 'register' ? 'register' : 'login'}:${uhIdType}:${uhIdentifier.trim().toLowerCase()}`
                            ? '重新发送'
                            : '获取验证码'}
                      </button>
                    </div>
                  </div>
                )}

                {(uhMode === 'password' || uhMode === 'register') && (
                  <div>
                    <div className="flex items-center justify-between">
                      <label className="tl-label">{uhMode === 'register' ? '设置密码（至少 8 位）' : '密码'}</label>
                      {uhMode === 'password' && (
                        <button
                          type="button"
                          onClick={() => {
                            setUhMode('code')
                            setLoginErr('')
                          }}
                          className="text-[11px] font-semibold text-emerald-700 hover:underline"
                        >
                          忘记密码？改用验证码免密登录
                        </button>
                      )}
                    </div>
                    <input
                      type="password"
                      value={uhPassword}
                      onChange={(e) => setUhPassword(e.target.value)}
                      placeholder={uhMode === 'register' ? '请设置至少 8 位登录密码' : '请输入登录密码'}
                      className="tl-input"
                    />
                  </div>
                )}

                <button
                  disabled={
                    uhBusy ||
                    !uhIdentifier.trim() ||
                    (uhMode === 'password'
                      ? !uhPassword
                      : uhMode === 'register'
                        ? !uhCode || !uhVerifId || uhPassword.length < 8
                        : !uhCode || !uhVerifId)
                  }
                  onClick={handleUniHubNativeLogin}
                  className="tl-btn-brand flex w-full items-center justify-center gap-2 rounded-xl py-3 text-sm disabled:opacity-40"
                >
                  <ShieldCheck className="h-4 w-4" />
                  {uhBusy
                    ? '正在验证身份...'
                    : uhMode === 'register'
                      ? '注册并登录灵指'
                      : uhMode === 'code'
                        ? '验证码登录灵指账号'
                        : '登录灵指账号'}
                </button>
              </div>
            )}

            {authCfg?.dev_login_enabled && (
              <div className="mt-5 border-t border-slate-100 pt-4">
                <button
                  onClick={handleDevLogin}
                  className="flex w-full items-center justify-center gap-2 rounded-xl border border-slate-200 bg-slate-50 py-2.5 text-xs font-semibold text-slate-700 transition hover:border-emerald-300 hover:bg-emerald-50/60 hover:text-emerald-800"
                >
                  <Sparkles className="h-3.5 w-3.5 text-emerald-600" />
                  本地一键快速进入（demo_admin 体验模式）
                </button>
              </div>
            )}

            {loginErr && (
              <div className="mt-3 rounded-xl border border-rose-200 bg-rose-50 p-3 text-xs text-rose-700">{loginErr}</div>
            )}
          </div>
        </div>
      </div>
    )
  }

  // ==================== MAIN LIGHT CONSOLE SHELL ====================
  const navGroups: Array<{ title: string; items: Array<{ id: Section; label: string; icon: any; badge?: number }> }> = [
    {
      title: '工作台',
      items: [{ id: 'dashboard', label: '总览大盘', icon: Activity }],
    },
    {
      title: '任务与悬赏',
      items: [
        { id: 'blueprints', label: '任务蓝图库', icon: Layers },
        { id: 'bounties', label: '任务与悬赏中心', icon: Rocket },
        { id: 'executions', label: '执行监控与回放', icon: Play },
        { id: 'reviews', label: '成果验收台', icon: CheckCircle2, badge: overview?.metrics?.pending_reviews || undefined },
      ],
    },
    {
      title: '官方服务订阅',
      items: [
        { id: 'wechat_cs', label: '微信智能客服 (MCP/托管)', icon: Bot },
      ],
    },
    {
      title: '节点与商城',
      items: [
        { id: 'devices', label: '设备与硬件池', icon: Smartphone, badge: devices.filter((d) => d.ws_connected).length || undefined },
        { id: 'wallet', label: '商城与钱包充值', icon: WalletIcon },
      ],
    },
  ]

  const isEsp32Device = (d: Pick<DeviceItem, 'id' | 'device_type' | 'model_name' | 'android_api' | 'capabilities' | 'pool_name'>) => {
    if (d.device_type === 'esp32') return true
    if (d.device_type === 'phone') return false
    const caps = d.capabilities || []
    if (caps.includes('standalone_hw')) return true
    if ((d.android_api || 0) > 0 || caps.includes('a11y') || caps.includes('screencap')) return false
    const m = (d.model_name || '').toLowerCase()
    const id = (d.id || '').toLowerCase()
    return m.includes('esp32') || id.includes('esp32') || id.includes('esp-') || id.includes('esp_') || d.pool_name === 'clean_hw'
  }

  const activeNav = navGroups.flatMap((g) => g.items).find((i) => i.id === section)
  const onlineDevices = devices.filter((d) => d.ws_connected)
  const onlinePhones = onlineDevices.filter((d) => !isEsp32Device(d))
  const onlineEsp32 = onlineDevices.filter((d) => isEsp32Device(d))
  const totalPhones = devices.filter((d) => !isEsp32Device(d)).length
  const totalEsp32 = devices.filter((d) => isEsp32Device(d)).length
  const onlineSummaryText =
    onlineDevices.length === 0
      ? '暂无在线设备'
      : onlinePhones.length > 0 && onlineEsp32.length > 0
        ? `${onlinePhones.length} 手机 · ${onlineEsp32.length} ESP32 在线`
        : onlinePhones.length > 0
          ? `${onlinePhones.length} 台手机在线就绪`
          : `${onlineEsp32.length} 台 ESP32 在线就绪`
  const filteredDevices = devices.filter((d) => {
    if (deviceFilter === 'esp32') return isEsp32Device(d)
    if (deviceFilter === 'phone') return !isEsp32Device(d)
    return true
  })
  const videoBounty = bounties.find((b) => b.blueprint_code === 'wechat_video_archive')

  return (
    <div className="tl-canvas flex min-h-screen text-slate-900">
      {/* Crisp White Sidebar */}
      <aside className="flex w-64 shrink-0 flex-col border-r border-slate-200/80 bg-white">
        <a
          href="/"
          title="返回灵指产品主页"
          className="flex items-center gap-3 border-b border-slate-100 px-5 py-4 transition hover:bg-slate-50/80"
        >
          <img src={LOGO_URL} alt="TouchLink" className="h-9 w-9 rounded-xl bg-slate-50 p-1.5 ring-1 ring-slate-200/80" />
          <div>
            <div className="text-[15px] font-bold tracking-tight text-slate-900">灵指 · TouchLink</div>
            <div className="text-[11px] text-slate-400">任务与悬赏管理中枢</div>
          </div>
        </a>

        {/* Live Hardware Pulse Pill */}
        <div className="px-4 pt-4">
          <button
            onClick={() => setSection('devices')}
            className={`flex w-full items-center justify-between rounded-2xl border px-3.5 py-2.5 text-left text-xs transition ${
              onlineDevices.length > 0
                ? 'border-emerald-200 bg-emerald-50/70 text-emerald-800 hover:bg-emerald-50'
                : 'border-slate-200 bg-slate-50 text-slate-500 hover:bg-slate-100'
            }`}
          >
            <span className="flex items-center gap-2 font-medium">
              <span
                className={`h-2 w-2 rounded-full ${
                  onlineDevices.length > 0 ? 'bg-emerald-500 shadow-[0_0_0_3px_rgba(16,185,129,0.2)]' : 'bg-slate-300'
                }`}
              />
              <span className="truncate">{onlineSummaryText}</span>
            </span>
            <ArrowUpRight className="h-3.5 w-3.5 opacity-60" />
          </button>
        </div>

        <nav className="flex-1 space-y-5 overflow-y-auto px-3 py-4">
          {navGroups.map((group) => (
            <div key={group.title}>
              <div className="mb-1.5 px-3 text-[11px] font-semibold uppercase tracking-wider text-slate-400">
                {group.title}
              </div>
              <div className="space-y-0.5">
                {group.items.map((it) => {
                  const Icon = it.icon
                  const active = section === it.id
                  return (
                    <button
                      key={it.id}
                      onClick={() => {
                        setSection(it.id)
                        if (it.id !== 'wechat_cs' && managerSubscriptionId) {
                          updateManagerSubscriptionUrl('')
                        }
                      }}
                      className={`flex w-full items-center justify-between rounded-xl px-3 py-2.5 text-[13px] font-medium transition ${
                        active
                          ? 'bg-emerald-50 text-emerald-800 shadow-[inset_0_0_0_1px_rgba(16,185,129,0.22)]'
                          : 'text-slate-600 hover:bg-slate-50 hover:text-slate-900'
                      }`}
                    >
                      <span className="flex items-center gap-2.5">
                        <Icon className={`h-4 w-4 ${active ? 'text-emerald-600' : 'text-slate-400'}`} />
                        {it.label}
                      </span>
                      {it.badge ? (
                        <span className="rounded-full bg-emerald-500/15 px-2 py-0.5 text-[10px] font-semibold tabular-nums text-emerald-700">
                          {it.badge}
                        </span>
                      ) : null}
                    </button>
                  )
                })}
              </div>
            </div>
          ))}
        </nav>

        {/* Compact User + Wallet Footer */}
        <div className="border-t border-slate-100 p-4">
          <div className="rounded-2xl border border-slate-200/80 bg-slate-50/70 p-3 text-xs">
            <div className="flex items-center justify-between">
              <span className="truncate font-semibold text-slate-900">{user.display_name}</span>
              <span className="rounded-md bg-white px-1.5 py-0.5 text-[10px] font-medium text-emerald-700 ring-1 ring-slate-200">
                {ROLE_LABEL[user.role] || user.role}
              </span>
            </div>
            <div className="mt-2 flex items-center justify-between text-slate-500">
              <span>可用余额</span>
              <span className="font-bold tabular-nums text-emerald-700">{fmtYuan(wallet?.available_cents)}</span>
            </div>
            <button
              onClick={() => {
                setToken('')
                setUser(null)
              }}
              className="mt-2.5 flex w-full items-center justify-center gap-1.5 rounded-lg border border-slate-200 bg-white py-1.5 text-[11px] font-medium text-slate-600 hover:bg-slate-100"
            >
              <LogOut className="h-3 w-3" /> 退出账号
            </button>
          </div>
        </div>
      </aside>

      {/* Main Workspace */}
      <main className="flex-1 overflow-y-auto">
        <header className="sticky top-0 z-20 flex items-center justify-between gap-4 border-b border-slate-200/70 bg-white/85 px-8 py-4 backdrop-blur-md">
          <div className="min-w-0">
            <h2 className="text-lg font-bold tracking-tight text-slate-900">{activeNav?.label}</h2>
            <p className="truncate text-xs text-slate-400">
              软硬双驱任务调度中枢 · 实时同步灵指账号与托管账本
            </p>
          </div>
          <div className="flex shrink-0 items-center gap-2.5">
            <button
              onClick={() => setShowUploadBp(true)}
              className="flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-xl border border-slate-200 bg-white px-3.5 py-2 text-xs font-semibold text-slate-700 shadow-xs transition hover:border-slate-300 hover:bg-slate-50"
            >
              <Upload className="h-3.5 w-3.5 text-emerald-600" /> 上传任务蓝图
            </button>
            <button
              onClick={async () => {
                const bps = blueprints.length ? blueprints : await api.listBlueprints()
                setBlueprints(bps)
                setPublishForBp(null)
              }}
              className="tl-btn-brand flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-xl px-4 py-2 text-xs"
            >
              <Plus className="h-3.5 w-3.5" /> 建立并发布任务
            </button>
            <button
              onClick={() => loadSectionData()}
              className="shrink-0 rounded-xl border border-slate-200 bg-white p-2 text-slate-500 shadow-xs hover:bg-slate-50 hover:text-slate-800"
              title="刷新数据"
            >
              <RefreshCw className="h-4 w-4" />
            </button>
          </div>
        </header>

        {toast && (
          <div className="fixed right-6 top-20 z-50 flex items-center gap-2 rounded-2xl border border-emerald-200 bg-white px-4 py-3 text-sm font-medium text-slate-800 shadow-xl shadow-emerald-900/10">
            <span className="h-2 w-2 rounded-full bg-emerald-500" />
            {toast}
          </div>
        )}

        <div className="mx-auto max-w-7xl space-y-6 p-8">
          {/* ==================== 1. DASHBOARD ==================== */}
          {section === 'dashboard' && overview && (
            <>
              {/* Hero Command Strip: Live Device + Featured WeChat Video Archive */}
              <div className="tl-hero-strip grid grid-cols-1 gap-5 rounded-3xl p-6 lg:grid-cols-12">
                <div className="flex items-center gap-4 lg:col-span-7">
                  <img src={LOGO_URL} alt="TouchLink" className="h-14 w-14 shrink-0 rounded-2xl bg-white p-2 shadow-sm ring-1 ring-emerald-200/80" />
                  <div>
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="text-base font-bold text-slate-900">灵指执行网络实时就绪</span>
                      <StatusBadge status={onlineDevices.length > 0 ? 'idle' : 'offline'} />
                    </div>
                    <p className="mt-1 text-xs leading-relaxed text-slate-600">
                      {onlineDevices.length > 0
                        ? `当前在线节点：${onlineDevices
                            .map((d) => {
                              const esp = isEsp32Device(d)
                              const tag = esp ? '[ESP32]' : '[手机]'
                              const sub = esp
                                ? d.esp32_touch_ready || d.esp32_ready
                                  ? ' (BLE HID 已连)'
                                  : ' (BLE 待配对)'
                                : d.esp32_ready
                                  ? ' (已配 ESP32 触控)'
                                  : ''
                              return `${tag} ${d.model_name || d.id}${sub}`
                            })
                            .join(' · ')}`
                        : '打开手机 TouchLink App 或接入 ESP32-S3 硬件节点，即可承接任务并查看执行状态。'}
                    </p>
                  </div>
                </div>
                <div className="flex flex-wrap items-center justify-end gap-2.5 lg:col-span-5">
                  {videoBounty && (
                    <button
                      onClick={async () => {
                        const res = await api.claimBounty(videoBounty.id, true)
                        notify(`已启动「微信视频号归档」任务 (${res.task_id})`)
                        setReplayTaskId(res.task_id)
                        loadSectionData()
                      }}
                      className="tl-btn-brand flex items-center gap-2 rounded-xl px-4 py-2.5 text-xs"
                    >
                      <Video className="h-4 w-4" /> 一键运行：微信视频号归档
                    </button>
                  )}
                  <button
                    onClick={() => setSection('bounties')}
                    className="rounded-xl border border-slate-200 bg-white px-4 py-2.5 text-xs font-semibold text-slate-700 hover:bg-slate-50"
                  >
                    进入悬赏广场
                  </button>
                </div>
              </div>

              {/* 4 Clean Bento KPI Cards */}
              <div className="grid grid-cols-2 gap-4 lg:grid-cols-4">
                <StatCard
                  icon={Smartphone}
                  iconTone="bg-emerald-50 text-emerald-600"
                  label="在线设备 / 设备总数"
                  value={`${overview.metrics.online_devices} / ${overview.metrics.total_devices}`}
                  sub={`手机 ${overview.metrics.online_phones ?? onlinePhones.length}/${overview.metrics.total_phones ?? totalPhones} · ESP32 ${overview.metrics.online_esp32 ?? onlineEsp32.length}/${overview.metrics.total_esp32 ?? totalEsp32}`}
                />
                <StatCard
                  icon={Layers}
                  iconTone="bg-cyan-50 text-cyan-600"
                  label="蓝图模板 / 已上架任务"
                  value={`${overview.metrics.total_blueprints} / ${overview.metrics.published_bounties}`}
                  sub="含视频号归档与公开悬赏"
                />
                <StatCard
                  icon={Activity}
                  iconTone="bg-sky-50 text-sky-600"
                  label="累计执行 / 成功完成"
                  value={`${overview.metrics.total_tasks} / ${overview.metrics.succeeded_tasks}`}
                  sub={`运行中 ${overview.metrics.running_tasks} · 待验收 ${overview.metrics.pending_reviews}`}
                />
                <StatCard
                  icon={Award}
                  iconTone="bg-amber-50 text-amber-600"
                  label="悬赏托管资金池"
                  value={fmtYuan(overview.metrics.total_escrow_cents)}
                  sub={`累计发放奖励金 ${fmtYuan(overview.metrics.total_rewards_earned_cents)}`}
                  highlightValue="text-amber-600"
                />
              </div>

              {/* Lower 2-Column Activity + Active Bounties */}
              <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
                <div className="tl-card rounded-3xl p-6 lg:col-span-7">
                  <div className="mb-4 flex items-center justify-between">
                    <div>
                      <h3 className="text-sm font-bold text-slate-900">最近执行轨迹</h3>
                      <p className="text-xs text-slate-400">点击任意记录可打开手机画面步骤回放器</p>
                    </div>
                    <button onClick={() => setSection('executions')} className="text-xs font-semibold text-emerald-700 hover:underline">
                      全部记录 →
                    </button>
                  </div>
                  <div className="divide-y divide-slate-100">
                    {overview.recent_executions.slice(0, 7).map((ex) => (
                      <div
                        key={ex.id}
                        onClick={() => setReplayTaskId(ex.id)}
                        className="flex cursor-pointer items-center justify-between rounded-xl px-2.5 py-3 transition hover:bg-slate-50"
                      >
                        <div className="min-w-0 pr-3">
                          <div className="truncate text-sm font-medium text-slate-900">{ex.title}</div>
                          <div className="mt-0.5 text-xs text-slate-400">
                            <span className="font-mono text-slate-500">{ex.id}</span> ·{' '}
                            {ex.assigned_device_id || '待分配设备'} · {ex.step_count} 步 · {fmtTime(ex.created_at)}
                          </div>
                        </div>
                        <StatusBadge status={ex.status} />
                      </div>
                    ))}
                  </div>
                </div>

                <div className="tl-card rounded-3xl p-6 lg:col-span-5">
                  <div className="mb-4 flex items-center justify-between">
                    <div>
                      <h3 className="text-sm font-bold text-slate-900">当前上架任务与悬赏</h3>
                      <p className="text-xs text-slate-400">可直接触发执行或管理上下架</p>
                    </div>
                    <button onClick={() => setSection('bounties')} className="text-xs font-semibold text-emerald-700 hover:underline">
                      管理全部 →
                    </button>
                  </div>
                  <div className="space-y-3">
                    {bounties.slice(0, 4).map((b) => (
                      <div key={b.id} className="rounded-2xl border border-slate-100 bg-slate-50/70 p-4">
                        <div className="flex items-start justify-between gap-2">
                          <div className="text-sm font-semibold text-slate-900">{b.title}</div>
                          <span className="shrink-0 font-bold tabular-nums text-amber-600">
                            {b.reward_cents > 0 ? fmtYuan(b.reward_cents) : '私有'}
                          </span>
                        </div>
                        <div className="mt-1.5 flex items-center justify-between text-xs text-slate-500">
                          <span>{VISIBILITY_LABEL[b.visibility] || b.visibility} · 剩余 {b.remaining_quota}/{b.quota_total}</span>
                          <button
                            onClick={async () => {
                              const res = await api.claimBounty(b.id, true)
                              notify(`已触发任务 ${res.task_id}`)
                              setReplayTaskId(res.task_id)
                              loadSectionData()
                            }}
                            className="font-semibold text-emerald-700 hover:underline"
                          >
                            立即运行 →
                          </button>
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              </div>
            </>
          )}

          {/* ==================== OFFICIAL WECHAT CUSTOMER SERVICE ==================== */}
          {section === 'wechat_cs' && (
            <WeChatCsPanel
              onGoSubscribe={() => {
                setStoreTab('service_sub')
                setSection('wallet')
              }}
              onOpenReplay={(tid) => setReplayTaskId(tid)}
              notify={notify}
              userId={user?.id || ''}
              superbotsCode={superbotsCode}
              onClearSuperBotsCode={clearSuperBotsCode}
              managerSubscriptionId={managerSubscriptionId}
              onSelectManagerSubscription={(nextSubId) => {
                if (managerSubscriptionId) {
                  updateManagerSubscriptionUrl(nextSubId)
                }
              }}
            />
          )}

          {/* ==================== 2. BLUEPRINTS ==================== */}
          {section === 'blueprints' && (
            <div className="grid grid-cols-1 gap-5 md:grid-cols-2">
              {blueprints.map((bp) => {
                const src = SOURCE_TYPE_LABEL[bp.source_type] || {
                  label: bp.source_type,
                  tone: 'bg-slate-100 text-slate-600 border-slate-200',
                }
                return (
                  <div key={bp.id} className="tl-card tl-card-hover flex flex-col justify-between rounded-3xl p-6">
                    <div>
                      <div className="flex items-start justify-between gap-3">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className={`rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${src.tone}`}>
                            {src.label}
                          </span>
                          <span className="rounded-full bg-slate-100 px-2.5 py-0.5 text-[11px] font-medium text-slate-600">
                            {VISIBILITY_LABEL[bp.visibility] || bp.visibility}
                          </span>
                        </div>
                        <span className="font-mono text-xs text-slate-400">v{bp.version}</span>
                      </div>
                      <h3 className="mt-3 text-base font-bold text-slate-900">{bp.name}</h3>
                      <p className="mt-1.5 text-xs leading-relaxed text-slate-500">{bp.description || '暂无详细说明'}</p>

                      <div className="mt-4 flex flex-wrap gap-1.5 text-[11px]">
                        <span className="rounded-lg bg-slate-100 px-2.5 py-1 font-mono text-slate-600">{bp.code}</span>
                        {bp.target_packages.map((p) => (
                          <span key={p} className="rounded-lg bg-cyan-50 px-2.5 py-1 font-mono text-cyan-700">
                            {p}
                          </span>
                        ))}
                      </div>

                      <div className="mt-4 flex items-center gap-3 text-xs text-slate-500">
                        <span className="tabular-nums">累计运行 {bp.run_count} 次</span>
                        <div className="h-1.5 flex-1 overflow-hidden rounded-full bg-slate-100">
                          <div
                            className="h-full rounded-full bg-gradient-to-r from-emerald-500 to-cyan-500"
                            style={{ width: `${Math.max(8, bp.success_rate)}%` }}
                          />
                        </div>
                        <span className="font-semibold tabular-nums text-emerald-700">{bp.success_rate}%</span>
                      </div>
                    </div>

                    <div className="mt-5 flex items-center gap-2.5 border-t border-slate-100 pt-4">
                      <button
                        onClick={async () => {
                          const defaults: Record<string, any> = {}
                          Object.entries(bp.input_schema_json || {}).forEach(([k, v]: [string, any]) => {
                            if (v && typeof v === 'object' && 'default' in v) defaults[k] = v.default
                          })
                          const res = await api.dryRunBlueprint(bp.id, defaults)
                          notify(res.message)
                          setReplayTaskId(res.task_id)
                        }}
                        className="flex items-center gap-1.5 rounded-xl border border-emerald-200 bg-emerald-50 px-3.5 py-2 text-xs font-semibold text-emerald-700 hover:bg-emerald-100"
                      >
                        <Play className="h-3.5 w-3.5" /> 一键试跑
                      </button>
                      <button
                        onClick={() => setPublishForBp(bp)}
                        className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs"
                      >
                        <Rocket className="h-3.5 w-3.5" /> 发布任务 / 悬赏
                      </button>
                    </div>
                  </div>
                )
              })}
            </div>
          )}

          {/* ==================== 3. BOUNTIES ==================== */}
          {section === 'bounties' && (
            <div className="space-y-5">
              <TlSegmentedTabs
                value={bountyScope}
                onChange={setBountyScope}
                items={[
                  { id: 'all', label: '全部任务单' },
                  { id: 'private', label: '私有任务（含视频号归档）' },
                  { id: 'marketplace', label: '公开悬赏广场' },
                ]}
              />

              <div className="grid grid-cols-1 gap-5 md:grid-cols-2">
                {bounties.map((b) => {
                  const pct = b.quota_total > 0 ? Math.min(100, Math.round((b.quota_claimed / b.quota_total) * 100)) : 0
                  return (
                    <div key={b.id} className="tl-card tl-card-hover flex flex-col justify-between rounded-3xl p-6">
                      <div>
                        <div className="flex items-start justify-between gap-4">
                          <div>
                            <div className="flex flex-wrap items-center gap-1.5">
                              <StatusBadge status={b.status} />
                              <span className="rounded-full bg-slate-100 px-2.5 py-0.5 text-[11px] font-medium text-slate-600">
                                {VISIBILITY_LABEL[b.visibility] || b.visibility}
                              </span>
                              <span className="rounded-full bg-cyan-50 px-2.5 py-0.5 text-[11px] font-medium text-cyan-700">
                                {DISPATCH_LABEL[b.dispatch_mode] || b.dispatch_mode}
                              </span>
                            </div>
                            <h3 className="mt-3 text-base font-bold text-slate-900">{b.title}</h3>
                            <p className="mt-1 text-xs leading-relaxed text-slate-500">{b.description}</p>
                          </div>

                          <div className="shrink-0 rounded-2xl border border-amber-200/80 bg-amber-50/70 px-3.5 py-2 text-right">
                            <div className="text-lg font-bold tabular-nums text-amber-700">
                              {b.reward_cents > 0 ? fmtYuan(b.reward_cents) : '私有免赏'}
                            </div>
                          </div>
                        </div>

                        <div className="mt-4 space-y-2 rounded-2xl bg-slate-50 p-3.5 text-xs text-slate-600">
                          <div className="flex items-center justify-between gap-2">
                            <span className="whitespace-nowrap tabular-nums">
                              名额：已完成 {b.quota_completed} / 已领 {b.quota_claimed} / 总 {b.quota_total}
                            </span>
                            <span className="shrink-0 whitespace-nowrap font-semibold text-slate-700">
                              {VERIFY_LABEL[b.verify_mode] || b.verify_mode}
                            </span>
                          </div>
                          <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-200/80">
                            <div
                              className="h-full rounded-full bg-gradient-to-r from-emerald-500 to-cyan-500"
                              style={{ width: `${Math.max(4, pct)}%` }}
                            />
                          </div>
                          {b.escrow_remaining_cents > 0 && (
                            <div className="text-[11px] text-amber-700">
                              剩余托管金：<strong className="tabular-nums">{fmtYuan(b.escrow_remaining_cents)}</strong>
                            </div>
                          )}
                        </div>
                      </div>

                      <div className="mt-5 flex items-center gap-2 border-t border-slate-100 pt-4">
                        {b.status === 'published' && (
                          <>
                            <button
                              onClick={async () => {
                                const res = await api.claimBounty(b.id, true)
                                notify(`已领取并启动任务 ${res.task_id}`)
                                setReplayTaskId(res.task_id)
                                loadSectionData()
                              }}
                              className="tl-btn-brand flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-xl px-3.5 py-2 text-xs"
                            >
                              <Play className="h-3.5 w-3.5" /> 立即领取运行
                            </button>
                            <button
                              onClick={async () => {
                                await api.pauseBounty(b.id)
                                notify('已暂停接单')
                                loadSectionData()
                              }}
                              className="flex shrink-0 items-center gap-1 whitespace-nowrap rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs font-medium text-slate-600 hover:bg-slate-50"
                            >
                              <Pause className="h-3.5 w-3.5" /> 暂停
                            </button>
                          </>
                        )}
                        {b.status === 'paused' && (
                          <button
                            onClick={async () => {
                              await api.publishBounty(b.id)
                              notify('已恢复上架')
                              loadSectionData()
                            }}
                            className="tl-btn-brand shrink-0 whitespace-nowrap rounded-xl px-4 py-2 text-xs"
                          >
                            恢复发布
                          </button>
                        )}
                        {['published', 'paused', 'draft'].includes(b.status) && (
                          <button
                            onClick={async () => {
                              await api.cancelBounty(b.id)
                              notify('已下架并退回剩余托管金')
                              loadSectionData()
                            }}
                            className="shrink-0 whitespace-nowrap rounded-xl border border-rose-200 bg-rose-50 px-3 py-2 text-xs font-medium text-rose-700 hover:bg-rose-100"
                          >
                            下架退费
                          </button>
                        )}
                      </div>
                    </div>
                  )
                })}
              </div>
            </div>
          )}

          {/* ==================== 4. EXECUTIONS ==================== */}
          {section === 'executions' && (
            <div className="tl-card overflow-hidden rounded-3xl">
              <table className="w-full text-left text-xs">
                <thead className="border-b border-slate-100 bg-slate-50/80 text-slate-500">
                  <tr>
                    <th className="px-6 py-3.5 font-semibold">任务名称 / 任务号</th>
                    <th className="px-4 py-3.5 font-semibold">状态</th>
                    <th className="px-4 py-3.5 font-semibold">执行设备</th>
                    <th className="px-4 py-3.5 font-semibold">步数</th>
                    <th className="px-4 py-3.5 font-semibold">悬赏</th>
                    <th className="px-4 py-3.5 font-semibold">创建时间</th>
                    <th className="px-6 py-3.5 text-right font-semibold">操作</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {executions.map((ex) => (
                    <tr key={ex.id} className="transition hover:bg-slate-50/80">
                      <td className="px-6 py-3.5">
                        <div className="font-semibold text-slate-900">{ex.bounty_title}</div>
                        <div className="mt-0.5 font-mono text-[11px] text-slate-400">{ex.id}</div>
                      </td>
                      <td className="px-4 py-3.5">
                        <StatusBadge status={ex.status} />
                      </td>
                      <td className="px-4 py-3.5 font-medium text-cyan-700">{ex.assigned_device_id || '待分配'}</td>
                      <td className="px-4 py-3.5 tabular-nums text-slate-600">
                        {ex.step_count}/{ex.max_steps}
                      </td>
                      <td className="px-4 py-3.5 font-semibold tabular-nums text-amber-600">
                        {ex.reward_cents > 0 ? fmtYuan(ex.reward_cents) : '—'}
                      </td>
                      <td className="px-4 py-3.5 text-slate-400">{fmtTime(ex.created_at)}</td>
                      <td className="px-6 py-3.5 text-right">
                        <button
                          onClick={() => setReplayTaskId(ex.id)}
                          className="rounded-xl border border-emerald-200 bg-emerald-50 px-3 py-1.5 font-semibold text-emerald-700 hover:bg-emerald-100"
                        >
                          回放步骤与结果
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          {/* ==================== 5. REVIEWS ==================== */}
          {section === 'reviews' && (
            <div className="space-y-4">
              {submissions.length === 0 ? (
                <div className="tl-card rounded-3xl p-12 text-center text-sm text-slate-400">
                  暂无任务结果反馈提交记录
                </div>
              ) : (
                submissions.map((s) => (
                  <div key={s.id} className="tl-card space-y-3 rounded-3xl p-6">
                    <div className="flex items-center justify-between">
                      <div className="flex items-center gap-2.5">
                        <StatusBadge status={s.review_status} />
                        <span className="font-mono text-xs text-slate-400">{s.id}</span>
                        <span className="rounded-full bg-emerald-50 px-2.5 py-0.5 text-xs font-semibold text-emerald-700">
                          自动验真分 {s.auto_verify_score}/100
                        </span>
                      </div>
                      <button
                        onClick={() => setReplayTaskId(s.task_id)}
                        className="text-xs font-semibold text-cyan-700 hover:underline"
                      >
                        查看完整步骤证据 →
                      </button>
                    </div>
                    <pre className="max-h-44 overflow-auto rounded-2xl bg-slate-900 p-4 font-mono text-xs text-emerald-300">
                      {JSON.stringify(s.result_payload, null, 2)}
                    </pre>
                    {s.worker_note && <div className="text-xs text-slate-600">执行者备注：{s.worker_note}</div>}
                    {s.review_status === 'pending' && (
                      <div className="flex items-center gap-2.5 pt-1">
                        <button
                          onClick={async () => {
                            await api.reviewSubmission(s.id, 'approve', '管理台验收通过')
                            notify('已通过验收并释放奖励金')
                            loadSectionData()
                          }}
                          className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs"
                        >
                          <CheckCircle2 className="h-3.5 w-3.5" /> 通过并放款
                        </button>
                        <button
                          onClick={async () => {
                            await api.reviewSubmission(s.id, 'reject', '结果未满足要求')
                            notify('已驳回并释放名额')
                            loadSectionData()
                          }}
                          className="flex items-center gap-1.5 rounded-xl border border-rose-200 bg-rose-50 px-4 py-2 text-xs font-semibold text-rose-700 hover:bg-rose-100"
                        >
                          <XCircle className="h-3.5 w-3.5" /> 驳回重做
                        </button>
                      </div>
                    )}
                  </div>
                ))
              )}
            </div>
          )}

          {/* ==================== 6. DEVICES ==================== */}
          {section === 'devices' && (
            <div className="space-y-5">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <TlSegmentedTabs
                  value={deviceFilter}
                  onChange={setDeviceFilter}
                  items={[
                    { id: 'all', label: '全部设备', count: devices.length },
                    { id: 'phone', label: '手机节点', count: totalPhones, icon: Smartphone },
                    { id: 'esp32', label: 'ESP32 硬件', count: totalEsp32, icon: Cpu },
                  ]}
                />
                <div className="text-xs text-slate-500">
                  在线统计：<span className="font-semibold text-emerald-700">{onlinePhones.length} 台手机</span> ·{' '}
                  <span className="font-semibold text-cyan-700">{onlineEsp32.length} 台 ESP32</span>
                </div>
              </div>

              <div className="grid grid-cols-1 gap-5 md:grid-cols-3">
                {filteredDevices.map((d) => {
                  const esp = isEsp32Device(d)
                  return (
                    <div key={d.id} className="tl-card tl-card-hover space-y-4 rounded-3xl p-6 text-xs">
                      <div className="flex items-start justify-between gap-2">
                        <div className="flex items-center gap-3">
                          <div
                            className={`flex h-10 w-10 shrink-0 items-center justify-center rounded-2xl ${
                              d.ws_connected
                                ? esp
                                  ? 'bg-cyan-50 text-cyan-600'
                                  : 'bg-emerald-50 text-emerald-600'
                                : 'bg-slate-100 text-slate-400'
                            }`}
                          >
                            {esp ? <Cpu className="h-5 w-5" /> : <Smartphone className="h-5 w-5" />}
                          </div>
                          <div className="min-w-0">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span className="truncate font-bold text-slate-900">{d.model_name || d.id}</span>
                              <span
                                className={`rounded-md px-1.5 py-0.5 text-[10px] font-semibold ${
                                  esp
                                    ? 'bg-cyan-50 text-cyan-700 ring-1 ring-cyan-200/80'
                                    : 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200/80'
                                }`}
                              >
                                {esp ? 'ESP32 硬件' : 'Android 手机'}
                              </span>
                            </div>
                            <div className="font-mono text-[11px] text-slate-400">{d.id}</div>
                          </div>
                        </div>
                        <StatusBadge status={d.ws_connected ? d.status : 'offline'} />
                      </div>

                      <div className="grid grid-cols-2 gap-2 rounded-2xl bg-slate-50 p-3">
                        <div>
                          <div className="text-[10px] text-slate-400">归属设备池</div>
                          <div className="mt-0.5 font-semibold text-slate-700">
                            {d.pool_name === 'clean_hw' ? '纯净硬件池' : '标准混合池'}
                          </div>
                        </div>
                        <div>
                          <div className="text-[10px] text-slate-400">{esp ? 'BLE HID 通道' : '外接 ESP32 HID'}</div>
                          <div
                            className={`mt-0.5 flex items-center gap-1 font-semibold ${
                              d.esp32_touch_ready || d.esp32_ready ? 'text-emerald-700' : 'text-slate-500'
                            }`}
                          >
                            <Cpu className="h-3.5 w-3.5" />
                            {esp
                              ? d.esp32_touch_ready || d.esp32_ready
                                ? '已配对手机'
                                : '待机广播'
                              : d.esp32_touch_ready || d.esp32_ready
                                ? `就绪 (${d.esp32_battery >= 0 ? `${d.esp32_battery}%` : '已连'})`
                                : '未连接'}
                          </div>
                        </div>
                      </div>

                      <div className="flex items-center justify-between text-[11px] text-slate-500">
                        <span className="flex items-center gap-1">
                          <Wifi className="h-3.5 w-3.5 text-cyan-600" /> {d.ws_connected ? 'WS 长连接正常' : '已离线'}
                        </span>
                        {esp ? (
                          d.esp32_battery >= 0 && (
                            <span className="flex items-center gap-1 tabular-nums">
                              <BatteryCharging className="h-3.5 w-3.5 text-cyan-600" /> ESP32 {d.esp32_battery}%
                            </span>
                          )
                        ) : (
                          d.phone_battery >= 0 && (
                            <span className="flex items-center gap-1 tabular-nums">
                              <BatteryCharging className="h-3.5 w-3.5 text-emerald-600" /> 手机 {d.phone_battery}%
                            </span>
                          )
                        )}
                      </div>

                      <div className="flex flex-wrap gap-1.5">
                        {d.capabilities.map((c) => (
                          <span key={c} className="rounded-lg bg-slate-100 px-2 py-0.5 font-mono text-[10px] text-slate-600">
                            {c}
                          </span>
                        ))}
                      </div>
                    </div>
                  )
                })}
              </div>
            </div>
          )}

          {/* ==================== 7. WALLET & STORE RECHARGE ==================== */}
          {section === 'wallet' && walletDetail && (
            <div className="space-y-6">
              {/* Executive Obsidian-Mint Jewel Asset Card on Light Canvas */}
              <div className="tl-wallet-hero rounded-3xl p-7 text-white">
                <div className="flex flex-wrap items-center justify-between gap-4">
                  <div className="flex items-center gap-3">
                    <img src={LOGO_URL} alt="TouchLink" className="h-10 w-10 rounded-xl bg-white/95 p-1.5 shadow-sm" />
                    <div>
                      <div className="text-xs text-emerald-300">灵指资产账户 · 任务金 / AI Token / 硬件订单</div>
                      <div className="text-sm font-semibold text-white">{user.display_name}</div>
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-2">
                    <button
                      onClick={() => setStoreTab('bounty_fund')}
                      className="tl-btn-brand rounded-xl px-3.5 py-2 text-xs"
                    >
                      充任务金
                    </button>
                    <button
                      onClick={() => setStoreTab('ai_token')}
                      className="rounded-xl border border-white/20 bg-white/10 px-3.5 py-2 text-xs font-medium text-white hover:bg-white/15"
                    >
                      买 AI Token
                    </button>
                    <button
                      onClick={() => setStoreTab('hardware')}
                      className="rounded-xl border border-white/20 bg-white/10 px-3.5 py-2 text-xs font-medium text-white hover:bg-white/15"
                    >
                      购官方硬件
                    </button>
                    {getUniHubToken() && (
                      <button
                        onClick={async () => {
                          try {
                            const res = await api.unihubSyncWallet(getUniHubToken())
                            notify(
                              res.synced_count > 0
                                ? `已同步 ${res.synced_count} 笔，共 ${fmtYuan(res.synced_total_cents)}`
                                : '资产已是最新状态',
                            )
                            loadSectionData()
                          } catch (e: any) {
                            notify(e.message)
                          }
                        }}
                        className="rounded-xl border border-white/15 bg-white/5 px-3 py-2 text-xs font-medium text-slate-200 hover:bg-white/10"
                      >
                        刷新对账
                      </button>
                    )}
                  </div>
                </div>

                <div className="mt-7 grid grid-cols-2 gap-6 border-t border-white/10 pt-6 lg:grid-cols-4">
                  <div>
                    <div className="text-xs text-slate-300">可用任务金（可发悬赏）</div>
                    <div className="mt-1.5 text-3xl font-bold tabular-nums text-[#34F0AA]">
                      {fmtYuan(walletDetail.wallet.available_cents)}
                    </div>
                  </div>
                  <div>
                    <div className="text-xs text-slate-300">AI 推理 Token 额度</div>
                    <div className="mt-1.5 text-2xl font-bold tabular-nums text-cyan-300">
                      {fmtTokens(walletDetail.wallet.token_credits || 0)}
                    </div>
                  </div>
                  <div>
                    <div className="text-xs text-slate-300">发单冻结托管中</div>
                    <div className="mt-1.5 text-2xl font-bold tabular-nums text-amber-300">
                      {fmtYuan(walletDetail.wallet.frozen_escrow_cents)}
                    </div>
                  </div>
                  <div>
                    <div className="text-xs text-slate-300">待领取 / 累计赚取</div>
                    <div className="mt-1.5 text-2xl font-bold tabular-nums text-white">
                      {fmtYuan(walletDetail.wallet.pending_claim_cents)}
                      <span className="ml-2 text-xs font-normal text-slate-300">
                        / 累计 {fmtYuan(walletDetail.wallet.total_earned_cents)}
                      </span>
                    </div>
                  </div>
                </div>

                {walletDetail.wallet.pending_claim_cents > 0 && (
                  <div className="mt-5 flex items-center justify-between rounded-2xl bg-emerald-400/15 px-4 py-3 ring-1 ring-emerald-400/30">
                    <span className="text-xs font-medium text-emerald-200">
                      你有 {walletDetail.claimable_submissions.length} 笔已验收奖励金等待领取入账
                    </span>
                    <button
                      onClick={async () => {
                        const res = await api.claimRewards()
                        notify(`成功领取 ${res.claimed_count} 笔奖励金，共 ${fmtYuan(res.claimed_total_cents)}`)
                        loadSectionData()
                      }}
                      className="tl-btn-brand flex items-center gap-1.5 rounded-xl px-4 py-2 text-xs"
                    >
                      <Award className="h-3.5 w-3.5" /> 一键领取 {fmtYuan(walletDetail.wallet.pending_claim_cents)}
                    </button>
                  </div>
                )}
              </div>

              {/* TouchLink Native 3-Category Product Cards & In-App Checkout */}
              <StorePanel
                initialTab={storeTab}
                onPaidSuccess={() => loadSectionData()}
                notify={notify}
              />

              {/* Clean Ledger Table */}
              <div className="tl-card overflow-hidden rounded-3xl">
                <div className="border-b border-slate-100 px-6 py-4 text-sm font-bold text-slate-900">
                  复式记账资金流水
                </div>
                <table className="w-full text-left text-xs">
                  <thead className="border-b border-slate-100 bg-slate-50/80 text-slate-500">
                    <tr>
                      <th className="px-6 py-3 font-semibold">业务类型</th>
                      <th className="px-4 py-3 font-semibold">资金账户</th>
                      <th className="px-4 py-3 font-semibold">变动金额</th>
                      <th className="px-4 py-3 font-semibold">摘要说明</th>
                      <th className="px-6 py-3 text-right font-semibold">时间</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100">
                    {walletDetail.ledger.map((e) => (
                      <tr key={e.id} className="hover:bg-slate-50/70">
                        <td className="px-6 py-3 font-medium text-slate-900">
                          {LEDGER_TYPE_LABEL[e.entry_type] || e.entry_type}
                        </td>
                        <td className="px-4 py-3 text-slate-500">{BUCKET_LABEL[e.balance_bucket] || e.balance_bucket}</td>
                        <td className={`px-4 py-3 font-bold tabular-nums ${e.amount_cents >= 0 ? 'text-emerald-600' : 'text-rose-600'}`}>
                          {e.amount_cents >= 0 ? '+' : ''}
                          {fmtYuan(e.amount_cents)}
                        </td>
                        <td className="px-4 py-3 text-slate-600">{formatLedgerMemo(e.memo)}</td>
                        <td className="px-6 py-3 text-right text-slate-400">{fmtTime(e.created_at)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </div>
      </main>

      {replayTaskId && (
        <ReplayModal taskId={replayTaskId} onClose={() => setReplayTaskId(null)} onRefresh={() => loadSectionData()} />
      )}
      {showUploadBp && (
        <UploadBlueprintModal
          onClose={() => setShowUploadBp(false)}
          onCreated={() => {
            notify('蓝图已上传并入库')
            loadSectionData()
          }}
        />
      )}
      {publishForBp !== undefined && (
        <PublishBountyModal
          blueprints={blueprints}
          initialBlueprint={publishForBp}
          onClose={() => setPublishForBp(undefined)}
          onPublished={() => {
            notify('任务 / 悬赏单已发布上架')
            loadSectionData()
          }}
        />
      )}
    </div>
  )
}

function StatCard({
  icon: Icon,
  iconTone,
  label,
  value,
  sub,
  highlightValue,
}: {
  icon: any
  iconTone: string
  label: string
  value: string
  sub: string
  highlightValue?: string
}) {
  return (
    <div className="tl-card rounded-3xl p-5">
      <div className="flex items-center justify-between">
        <span className="text-xs font-medium text-slate-500">{label}</span>
        <div className={`flex h-9 w-9 items-center justify-center rounded-2xl ${iconTone}`}>
          <Icon className="h-4 w-4" />
        </div>
      </div>
      <div className={`mt-3 text-2xl font-bold tracking-tight tabular-nums ${highlightValue || 'text-slate-900'}`}>
        {value}
      </div>
      <div className="mt-1 text-[11px] text-slate-400">{sub}</div>
    </div>
  )
}
