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

export function sanitizeUserMessage(raw: string | null | undefined): string {
  const msg = (raw || '').trim()
  if (!msg) return ''
  if (/not configured|credentials missing|UNIHUB_[A-Z0-9_]+/i.test(msg)) {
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
  return msg
    .replace(/https?:\/\/[^\s]*unihub[^\s]*/gi, '灵指账号服务')
    .replace(/归一\s*[（(]?\s*UniHub\s*[）)]?/gi, '灵指账号')
    .replace(/unihub(?:\.[a-z0-9.-]+)*/gi, '灵指账号')
    .replace(/归一/g, '灵指')
    .trim()
}
