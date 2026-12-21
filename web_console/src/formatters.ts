export const STATUS_META: Record<string, { label: string; dot: string; pill: string }> = {
  published: { label: '已上架', dot: 'bg-emerald-500', pill: 'bg-emerald-50 text-emerald-700 border-emerald-200' },
  succeeded: { label: '已完成', dot: 'bg-emerald-500', pill: 'bg-emerald-50 text-emerald-700 border-emerald-200' },
  approved: { label: '已验收', dot: 'bg-emerald-500', pill: 'bg-emerald-50 text-emerald-700 border-emerald-200' },
  idle: { label: '在线待命', dot: 'bg-emerald-500', pill: 'bg-emerald-50 text-emerald-700 border-emerald-200' },
  busy: { label: '执行中', dot: 'bg-cyan-500', pill: 'bg-cyan-50 text-cyan-700 border-cyan-200' },
  running: { label: '执行中', dot: 'bg-cyan-500', pill: 'bg-cyan-50 text-cyan-700 border-cyan-200' },
  queued: { label: '排队待派发', dot: 'bg-sky-500', pill: 'bg-sky-50 text-sky-700 border-sky-200' },
  claimed: { label: '已领取', dot: 'bg-cyan-500', pill: 'bg-cyan-50 text-cyan-700 border-cyan-200' },
  await_submit: { label: '待确认反馈', dot: 'bg-amber-500', pill: 'bg-amber-50 text-amber-800 border-amber-200' },
  pending: { label: '待人工审核', dot: 'bg-amber-500', pill: 'bg-amber-50 text-amber-800 border-amber-200' },
  human_intervention: { label: '需人工介入', dot: 'bg-amber-500', pill: 'bg-amber-100 text-amber-900 border-amber-300' },
  paused: { label: '已暂停', dot: 'bg-slate-400', pill: 'bg-slate-100 text-slate-600 border-slate-200' },
  draft: { label: '草稿', dot: 'bg-slate-400', pill: 'bg-slate-100 text-slate-600 border-slate-200' },
  completed: { label: '名额已满', dot: 'bg-teal-500', pill: 'bg-teal-50 text-teal-700 border-teal-200' },
  failed: { label: '执行失败', dot: 'bg-rose-500', pill: 'bg-rose-50 text-rose-700 border-rose-200' },
  rejected: { label: '已驳回', dot: 'bg-rose-500', pill: 'bg-rose-50 text-rose-700 border-rose-200' },
  cancelled: { label: '已取消', dot: 'bg-slate-400', pill: 'bg-slate-100 text-slate-500 border-slate-200' },
  offline: { label: '离线', dot: 'bg-slate-300', pill: 'bg-slate-100 text-slate-500 border-slate-200' },
}

export const SOURCE_TYPE_LABEL: Record<string, { label: string; tone: string }> = {
  builtin_handler: { label: '官方内置引擎', tone: 'bg-emerald-50 text-emerald-700 border-emerald-200' },
  recorded_dsl: { label: 'App 示教录制', tone: 'bg-cyan-50 text-cyan-700 border-cyan-200' },
  uploaded_dsl: { label: 'DSL 流程包', tone: 'bg-violet-50 text-violet-700 border-violet-200' },
  agentic_prompt: { label: 'AI 自主探索', tone: 'bg-amber-50 text-amber-800 border-amber-200' },
}

export const VISIBILITY_LABEL: Record<string, string> = {
  private: '私有自用',
  tenant: '团队共享',
  public: '公开广场',
}

export const DISPATCH_LABEL: Record<string, string> = {
  pull_marketplace: 'App 主动领单',
  push_managed: 'Server 自动派发',
}

export const VERIFY_LABEL: Record<string, string> = {
  auto: '自动验真秒结',
  vlm_assisted: '视觉 AI 复核',
  manual: '人工验收放款',
}

export const LEDGER_TYPE_LABEL: Record<string, string> = {
  unihub_sync: '余额充值同步',
  store_service_sub: '官方服务订阅',
  store_bounty_topup: '任务悬赏金充值',
  store_token_pack: 'AI Token 算力包',
  store_hardware_order: '官方 ESP32 硬件购买',
  dev_topup: '演示充值',
  escrow_freeze: '发单冻结托管',
  escrow_refund: '下架退回托管',
  reward_grant: '验收发放赏金',
  reward_claim: '领取奖励金入账',
  royalty_earn: '蓝图分成收益',
  platform_fee: '平台技术服务费',
  withdraw: '余额提现',
}

export const BUCKET_LABEL: Record<string, string> = {
  available: '任务悬赏余额',
  frozen_escrow: '托管冻结',
  pending_claim: '待领赏金',
  token_credits: 'AI Token 算力',
  hardware_order: '硬件订单',
  service_sub: '官方服务订阅',
}

export const ROLE_LABEL: Record<string, string> = {
  admin: '管理员',
  tenant_ops: '运营',
  user: '用户',
}

export function fmtTime(iso: string | null | undefined): string {
  if (!iso) return '—'
  try {
    const d = new Date(iso)
    const pad = (n: number) => String(n).padStart(2, '0')
    return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
  } catch {
    return iso.slice(0, 16).replace('T', ' ')
  }
}

const SENSITIVE_ERROR_KEYS = new Set([
  'input',
  'token',
  'access_token',
  'unihub_access_token',
  'refresh_token',
  'secret',
  'password',
  'authorization',
  'cookie',
  'headers',
  'stack',
  'trace',
])

const ERROR_CODE_FALLBACKS: Array<[RegExp, string]> = [
  [/auth_expired|token_expired|expired_token|session_expired|unauthorized|invalid_token/i, '登录状态已过期，请重新登录'],
  [/insufficient_credits|insufficient_balance|balance_insufficient|quota_exceeded/i, '账户余额不足，请先充值'],
  [/invalid_credentials|wrong_password|bad_credentials/i, '账号或密码错误，请核对后重试'],
  [/code_expired|verification_expired/i, '验证码已过期，请重新获取'],
  [/invalid_code|code_invalid|wrong_code/i, '验证码错误，请核对后重试'],
  [/rate_limited|too_many_requests/i, '请求过于频繁，请稍后重试'],
  [/mfa_required/i, '该账号开启了两步验证，请使用验证码或网页完成验证'],
  [/account_required/i, '请确认个人账号后重试登录'],
  [/config_missing|not_configured/i, '灵指账号服务暂未就绪，请联系管理员'],
  [/user_not_found|account_not_found/i, '账号不存在，请检查后重试'],
]

function extractErrorText(raw: unknown, depth = 0): string {
  if (raw == null || depth > 4) return ''
  if (typeof raw === 'string') return raw
  if (typeof raw === 'number' || typeof raw === 'boolean') return String(raw)
  if (Array.isArray(raw)) {
    return raw
      .map((item) => extractErrorText(item, depth + 1).trim())
      .filter(Boolean)
      .join('；')
  }
  if (typeof raw === 'object') {
    const rec = raw as Record<string, unknown>
    for (const key of ['message', 'detail', 'msg', 'error_description', 'error']) {
      if (key in rec && !SENSITIVE_ERROR_KEYS.has(key.toLowerCase())) {
        const extracted = extractErrorText(rec[key], depth + 1).trim()
        if (extracted) return extracted
      }
    }
    return ''
  }
  return ''
}

export function sanitizeUserMessage(raw: unknown): string {
  let msg = extractErrorText(raw).trim()
  if (!msg) return ''
  if (
    /not configured|credentials missing|unihub_not_configured|unihub_origin|unihub_app_id|unihub_client_secret/i.test(
      msg,
    )
  ) {
    return '灵指账号服务暂未就绪，请稍后重试或联系管理员'
  }
  if (/token does not match current TouchLink user/i.test(msg)) {
    return '当前账号会话已变更，请重新登录灵指账号'
  }
  if (/device session missing user\.id|exchange response missing userId/i.test(msg)) {
    return '账号会话校验失败，请重新登录灵指账号'
  }
  if (/Invalid or expired.*login state/i.test(msg)) {
    return '登录状态已失效，请重新登录'
  }
  if (/dev-topup is disabled in prod/i.test(msg)) {
    return '生产环境不支持演示充值，请在灵指商城完成扫码支付'
  }
  if (/请使用\s*TouchLink\s*重新登录\s*UniHub/i.test(msg)) {
    return '请重新登录灵指账号'
  }

  // Replace ASCII URLs containing UniHub variants while preserving trailing Chinese/fullwidth text
  msg = msg.replace(
    /https?:\/\/[A-Za-z0-9._~:/?#[\]@!$&'()*+,;=%-]*uni[ ._-]*hub[A-Za-z0-9._~:/?#[\]@!$&'()*+,;=%-]*/gi,
    (m) => {
      const trailing = m.match(/[:,.;!?]+$/)?.[0] || ''
      return `灵指账号服务${trailing}`
    },
  )

  // Handle upstream error code prefix like "UNIHUB_AUTH_EXPIRED: 请重新登录"
  const prefixMatch = msg.match(/^([A-Za-z][A-Za-z0-9_]{2,})\s*[:：\-]\s*(.+)$/)
  if (prefixMatch && prefixMatch[1].includes('_')) {
    const code = prefixMatch[1]
    const rest = prefixMatch[2].trim()
    if (rest && !/^[A-Za-z0-9_]+$/.test(rest)) {
      msg = rest
    } else {
      for (const [re, mapped] of ERROR_CODE_FALLBACKS) {
        if (re.test(code) || re.test(rest)) return mapped
      }
      return '灵指账号服务请求失败，请稍后重试'
    }
  } else if (/^[A-Za-z][A-Za-z0-9_]+$/.test(msg) && msg.includes('_')) {
    for (const [re, mapped] of ERROR_CODE_FALLBACKS) {
      if (re.test(msg)) return mapped
    }
    return '灵指账号服务请求失败，请稍后重试'
  }

  // Remove any remaining embedded uppercase/snake_case error codes (e.g. UNIHUB_FOO)
  msg = msg.replace(/\b[A-Za-z0-9]+_[A-Za-z0-9_]+\b/g, '').trim()

  msg = msg
    .replace(/归一\s*[（(]?\s*uni[ ._-]*hub\s*[）)]?/gi, '灵指账号')
    .replace(/uni[ ._-]*hub(?:\.[a-z0-9.-]+)*/gi, '灵指账号')
    .replace(/归一/g, '灵指')
    .replace(/^[:：\-\s]+/, '')
    .replace(/\s{2,}/g, ' ')
    .trim()

  return msg || '灵指账号服务请求失败，请稍后重试'
}

export function formatLedgerMemo(memo: string | null | undefined): string {
  const raw = typeof memo === 'string' ? memo.trim() : ''
  if (!raw) return ''
  const topupMatch = raw.match(/^UniHub\s*扫码充值同步入账\s*\(([^)]+)\)$/i)
  if (topupMatch) {
    const rawChannel = topupMatch[1].trim()
    const channel = /unihub/i.test(rawChannel) ? 'TouchLink' : rawChannel
    return `灵指站内充值同步入账 (${channel})`
  }
  const orderMatch = raw.match(/^UniHub\s*悬赏预算包订单同步\s*\(([^)]+)\)$/i)
  if (orderMatch) {
    return `悬赏预算包订单同步 (${orderMatch[1].trim()})`
  }
  if (/^初始化演示管理员余额[（(]接入\s*UniHub\s*后由真实充值同步[）)]$/i.test(raw)) {
    return '初始化演示管理员余额（后续由站内充值同步）'
  }
  if (/^开发环境模拟\s*UniHub\s*充值$/i.test(raw)) {
    return '开发环境模拟充值'
  }
  return raw
}
