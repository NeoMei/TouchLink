import { useEffect, useState } from 'react'
import QRCode from 'qrcode'
import {
  Bot,
  Check,
  CheckCircle2,
  Cpu,
  Package,
  QrCode,
  Rocket,
  ShieldCheck,
  Sparkles,
  X,
} from 'lucide-react'
import { api, fmtTokens, fmtYuan, getUniHubToken, StoreCategory, StoreOrder, StoreSku } from '../api'
import { fmtTime } from '../formatters'

type CategoryId = 'service_sub' | 'bounty_fund' | 'ai_token' | 'hardware'

const CATEGORY_ICON: Record<CategoryId, any> = {
  service_sub: Bot,
  bounty_fund: Rocket,
  ai_token: Sparkles,
  hardware: Cpu,
}

const CATEGORY_LABEL: Record<CategoryId, string> = {
  service_sub: '官方服务订阅',
  bounty_fund: '任务悬赏金',
  ai_token: 'AI Token 算力',
  hardware: '官方 ESP32 硬件',
}

export function StorePanel({
  initialTab = 'bounty_fund',
  onPaidSuccess,
  notify,
}: {
  initialTab?: CategoryId
  onPaidSuccess: () => void
  notify: (msg: string) => void
}) {
  const [categories, setCategories] = useState<StoreCategory[]>([])
  const [items, setItems] = useState<StoreSku[]>([])
  const [orders, setOrders] = useState<StoreOrder[]>([])
  const [activeTab, setActiveTab] = useState<CategoryId>(initialTab)
  const [customYuan, setCustomYuan] = useState('100')
  const [checkoutSku, setCheckoutSku] = useState<StoreSku | null>(null)
  const [customCheckoutCents, setCustomCheckoutCents] = useState<number | null>(null)

  const loadStore = async () => {
    try {
      const [cat, ord] = await Promise.all([api.storeCatalog(), api.listStoreOrders()])
      setCategories(cat.categories)
      setItems(cat.items)
      setOrders(ord.items)
    } catch {
      // ignore initial error
    }
  }

  useEffect(() => {
    setActiveTab(initialTab)
  }, [initialTab])

  useEffect(() => {
    loadStore()
  }, [])

  const visibleItems = items.filter((it) => it.category === activeTab)
  const activeCat = categories.find((c) => c.id === activeTab)

  return (
    <div className="space-y-6">
      {/* 3-Category Storefront Card Section */}
      <div className="tl-card rounded-3xl p-6">
        <div className="flex flex-wrap items-end justify-between gap-4 border-b border-slate-100 pb-5">
          <div>
            <div className="inline-flex items-center gap-1.5 rounded-full bg-emerald-50 px-3 py-1 text-[11px] font-semibold text-emerald-700 ring-1 ring-emerald-200/70">
              <ShieldCheck className="h-3.5 w-3.5" /> 站内直购 · 微信 / 支付宝扫码即时入账
            </div>
            <h2 className="mt-2.5 text-lg font-bold text-slate-900">灵指官方商城与充值中心</h2>
            <p className="mt-0.5 text-xs text-slate-500">
              {activeCat?.subtitle || '按需选购发任务悬赏金、云端 AI 推理 Token 或官方 ESP32-S3 物理执行器，全程站内结算不跳转'}
            </p>
          </div>

          <div className="flex flex-wrap gap-1.5 rounded-2xl bg-slate-100 p-1">
            {(['service_sub', 'bounty_fund', 'ai_token', 'hardware'] as CategoryId[]).map((cid) => {
              const Icon = CATEGORY_ICON[cid]
              const active = activeTab === cid
              return (
                <button
                  key={cid}
                  onClick={() => setActiveTab(cid)}
                  className={`flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold whitespace-nowrap transition ${
                    active
                      ? 'bg-white text-slate-900 shadow-xs ring-1 ring-slate-200/80'
                      : 'text-slate-500 hover:text-slate-800'
                  }`}
                >
                  <Icon className={`h-3.5 w-3.5 ${active ? 'text-emerald-600' : 'text-slate-400'}`} />
                  {CATEGORY_LABEL[cid]}
                </button>
              )
            })}
          </div>
        </div>

        {/* Product Cards Grid */}
        <div className="mt-5 grid grid-cols-1 gap-4 md:grid-cols-2 xl:grid-cols-3">
          {visibleItems.map((sku) => {
            const isRecommended = sku.badge === '推荐' || sku.badge === '热销'
            const hasDiscount = sku.original_price_cents > sku.price_cents
            return (
              <div
                key={sku.sku_id}
                className={`relative flex flex-col justify-between rounded-2xl border p-5 transition hover:-translate-y-0.5 hover:shadow-md ${
                  isRecommended
                    ? 'border-emerald-300 bg-gradient-to-b from-emerald-50/50 via-white to-white shadow-sm'
                    : 'border-slate-200/90 bg-white'
                }`}
              >
                <div>
                  <div className="flex items-start justify-between gap-2">
                    <div>
                      <h3 className="text-[15px] font-bold text-slate-900">{sku.name}</h3>
                      <div className="mt-1 text-xs font-semibold text-emerald-700">{sku.highlight}</div>
                    </div>
                    {sku.badge && (
                      <span
                        className={`shrink-0 rounded-full px-2.5 py-0.5 text-[11px] font-bold ${
                          isRecommended
                            ? 'bg-emerald-600 text-white'
                            : 'bg-slate-100 text-slate-600 ring-1 ring-slate-200'
                        }`}
                      >
                        {sku.badge}
                      </span>
                    )}
                  </div>

                  <div className="mt-4 flex items-baseline gap-2">
                    <span className="text-2xl font-extrabold tracking-tight tabular-nums text-slate-900">
                      {fmtYuan(sku.price_cents)}
                    </span>
                    {hasDiscount && (
                      <span className="text-xs text-slate-400 line-through tabular-nums">
                        {fmtYuan(sku.original_price_cents)}
                      </span>
                    )}
                  </div>

                  <p className="mt-2.5 text-xs leading-relaxed text-slate-500">{sku.description}</p>

                  <ul className="mt-3.5 space-y-1.5 border-t border-slate-100 pt-3.5 text-xs text-slate-600">
                    {sku.features.map((f) => (
                      <li key={f} className="flex items-center gap-1.5">
                        <Check className="h-3.5 w-3.5 shrink-0 text-emerald-600" />
                        <span>{f}</span>
                      </li>
                    ))}
                  </ul>
                </div>

                <button
                  onClick={() => {
                    setCustomCheckoutCents(null)
                    setCheckoutSku(sku)
                  }}
                  className={`mt-5 w-full rounded-xl py-2.5 text-xs font-semibold transition ${
                    isRecommended
                      ? 'tl-btn-brand'
                      : 'border border-slate-200 bg-slate-50 text-slate-800 hover:border-emerald-300 hover:bg-emerald-50 hover:text-emerald-800'
                  }`}
                >
                  {sku.requires_shipping ? '填写地址并站内下单 →' : '立即站内扫码购买 →'}
                </button>
              </div>
            )
          })}

          {/* Custom Bounty Amount Card (in bounty_fund tab) */}
          {activeTab === 'bounty_fund' && (
            <div className="flex flex-col justify-between rounded-2xl border border-dashed border-slate-300 bg-slate-50/60 p-5">
              <div>
                <div className="flex items-center justify-between">
                  <h3 className="text-[15px] font-bold text-slate-900">自定义任务悬赏金</h3>
                  <span className="rounded-full bg-white px-2.5 py-0.5 text-[11px] font-semibold text-slate-500 ring-1 ring-slate-200">
                    按需充值
                  </span>
                </div>
                <p className="mt-1.5 text-xs text-slate-500">
                  自由输入本次预算金额（¥10 起充），1:1 实时充入任务托管余额，随时可用于发单。
                </p>
                <div className="mt-4">
                  <label className="mb-1.5 block text-xs font-medium text-slate-600">充值金额（人民币元）</label>
                  <input
                    type="number"
                    min={10}
                    max={50000}
                    step={10}
                    value={customYuan}
                    onChange={(e) => setCustomYuan(e.target.value)}
                    className="w-full rounded-xl border border-slate-200 bg-white px-3.5 py-2.5 text-base font-bold tabular-nums text-slate-900 outline-none focus:border-emerald-500"
                  />
                </div>
              </div>
              <button
                onClick={() => {
                  const cents = Math.round(Number(customYuan || 0) * 100)
                  if (cents < 1000) {
                    notify('自定义任务金最少 ¥10.00')
                    return
                  }
                  setCustomCheckoutCents(cents)
                  setCheckoutSku({
                    sku_id: 'tl_bounty_custom',
                    category: 'bounty_fund',
                    name: `自定义任务悬赏金 (${fmtYuan(cents)})`,
                    badge: '自定义',
                    price_cents: cents,
                    original_price_cents: cents,
                    grant_bounty_cents: cents,
                    grant_tokens: 0,
                    highlight: `到账 ${fmtYuan(cents)} 任务托管金`,
                    description: '1:1 充入任务托管余额，未成交预算随时可退回。',
                    features: [],
                    requires_shipping: false,
                  })
                }}
                className="mt-5 w-full rounded-xl border border-emerald-300 bg-white py-2.5 text-xs font-semibold text-emerald-700 hover:bg-emerald-50"
              >
                生成自定义金额支付码 →
              </button>
            </div>
          )}
        </div>
      </div>

      {/* Store Orders History */}
      {orders.length > 0 && (
        <div className="tl-card overflow-hidden rounded-3xl">
          <div className="flex items-center justify-between border-b border-slate-100 px-6 py-4">
            <div className="flex items-center gap-2 text-sm font-bold text-slate-900">
              <Package className="h-4 w-4 text-emerald-600" /> 我的商品与硬件订单
            </div>
            <span className="text-xs text-slate-400">共 {orders.length} 笔</span>
          </div>
          <div className="overflow-x-auto">
            <table className="w-full text-left text-xs">
              <thead className="border-b border-slate-100 bg-slate-50/80 text-slate-500">
                <tr>
                  <th className="px-6 py-3 font-semibold">订单号 / 商品</th>
                  <th className="px-4 py-3 font-semibold">类型</th>
                  <th className="px-4 py-3 font-semibold">金额</th>
                  <th className="px-4 py-3 font-semibold">状态与履约</th>
                  <th className="px-6 py-3 text-right font-semibold">下单时间</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {orders.map((o) => (
                  <tr key={o.id} className="hover:bg-slate-50/70">
                    <td className="px-6 py-3">
                      <div className="font-semibold text-slate-900">
                        {o.title} {o.quantity > 1 ? `×${o.quantity}` : ''}
                      </div>
                      <div className="mt-0.5 font-mono text-[11px] text-slate-400">{o.order_no}</div>
                      {o.shipping?.address && (
                        <div className="mt-0.5 text-[11px] text-slate-500">
                          收货：{o.shipping.name} · {o.shipping.phone} · {o.shipping.address}
                        </div>
                      )}
                    </td>
                    <td className="px-4 py-3">
                      <span className="rounded-full bg-slate-100 px-2.5 py-0.5 text-[11px] font-medium text-slate-700">
                        {CATEGORY_LABEL[o.category]}
                      </span>
                    </td>
                    <td className="px-4 py-3 font-bold tabular-nums text-slate-900">{fmtYuan(o.total_cents)}</td>
                    <td className="px-4 py-3">
                      {o.status === 'paid' ? (
                        <span className="inline-flex items-center gap-1 rounded-full bg-emerald-50 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-700 ring-1 ring-emerald-200">
                          <CheckCircle2 className="h-3 w-3" />
                          {o.fulfillment_status === 'preparing_shipment' ? '已支付 · 待发货' : '已支付 · 已入账'}
                        </span>
                      ) : (
                        <span className="rounded-full bg-amber-50 px-2.5 py-0.5 text-[11px] font-semibold text-amber-700 ring-1 ring-amber-200">
                          待支付 ({o.provider === 'alipay' ? '支付宝' : '微信'})
                        </span>
                      )}
                    </td>
                    <td className="px-6 py-3 text-right text-slate-400">{fmtTime(o.created_at)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* Embedded In-App Checkout Modal (Never redirects to UniHub!) */}
      {checkoutSku && (
        <StoreCheckoutModal
          sku={checkoutSku}
          customAmountCents={customCheckoutCents}
          onClose={() => {
            setCheckoutSku(null)
            setCustomCheckoutCents(null)
          }}
          onPaid={() => {
            notify(`「${checkoutSku.name}」支付成功，已实时入账！`)
            setCheckoutSku(null)
            setCustomCheckoutCents(null)
            loadStore()
            onPaidSuccess()
          }}
        />
      )}
    </div>
  )
}

function StoreCheckoutModal({
  sku,
  customAmountCents,
  onClose,
  onPaid,
}: {
  sku: StoreSku
  customAmountCents: number | null
  onClose: () => void
  onPaid: () => void
}) {
  const [provider, setProvider] = useState<'wechat' | 'alipay'>('wechat')
  const [quantity, setQuantity] = useState(1)
  const [shipName, setShipName] = useState('')
  const [shipPhone, setShipPhone] = useState('')
  const [shipAddress, setShipAddress] = useState('')
  const [shipNote, setShipNote] = useState('')

  const [creating, setCreating] = useState(false)
  const [err, setErr] = useState('')
  const [order, setOrder] = useState<StoreOrder | null>(null)
  const [canDevComplete, setCanDevComplete] = useState(false)
  const [qrDataUrl, setQrDataUrl] = useState('')
  const [pollHint, setPollHint] = useState('')

  const totalCents = customAmountCents ?? sku.price_cents * quantity

  useEffect(() => {
    if (!order || order.status === 'paid') return
    const timer = setInterval(async () => {
      try {
        const res = await api.pollStoreOrder(order.id, getUniHubToken())
        if (res.paid) {
          clearInterval(timer)
          onPaid()
        }
      } catch {
        // ignore transient poll errors
      }
    }, 2500)
    return () => clearInterval(timer)
  }, [order, onPaid])

  const createOrder = async () => {
    setErr('')
    if (sku.requires_shipping && (!shipName.trim() || !shipPhone.trim() || !shipAddress.trim())) {
      setErr('请完整填写收货人姓名、手机号与详细收货地址')
      return
    }
    setCreating(true)
    try {
      const res = await api.createStoreOrder({
        sku_id: sku.sku_id,
        quantity: customAmountCents ? 1 : quantity,
        provider,
        custom_amount_cents: customAmountCents ?? undefined,
        shipping: sku.requires_shipping
          ? { name: shipName.trim(), phone: shipPhone.trim(), address: shipAddress.trim(), note: shipNote.trim() }
          : undefined,
        unihub_access_token: getUniHubToken(),
      })
      setOrder(res.order)
      setCanDevComplete(res.payment.can_dev_complete)
      if (res.payment.code_url) {
        const pngUrl = await QRCode.toDataURL(res.payment.code_url, { width: 220, margin: 1 })
        setQrDataUrl(pngUrl)
      }
      setPollHint(
        provider === 'wechat'
          ? '请使用微信扫一扫上方二维码完成支付，支付成功后本页自动入账'
          : '请使用支付宝扫一扫上方二维码完成支付，支付成功后本页自动入账',
      )
    } catch (e: any) {
      setErr(e.message || '创建订单失败')
    } finally {
      setCreating(false)
    }
  }

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/50 p-4 backdrop-blur-sm">
      <div className="w-full max-w-lg overflow-hidden rounded-3xl border border-slate-200 bg-white shadow-2xl">
        <div className="flex items-center justify-between border-b border-slate-100 bg-slate-50/80 px-6 py-4">
          <div>
            <h3 className="text-base font-bold text-slate-900">灵指站内收银台</h3>
            <p className="text-xs text-slate-500">全程灵指站内结算 · 支付完成实时到账</p>
          </div>
          <button onClick={onClose} className="rounded-xl p-1.5 text-slate-400 hover:bg-slate-200/60 hover:text-slate-700">
            <X className="h-5 w-5" />
          </button>
        </div>

        <div className="max-h-[78vh] space-y-4 overflow-y-auto px-6 py-5 text-sm">
          {/* Selected SKU summary */}
          <div className="rounded-2xl border border-emerald-200/80 bg-emerald-50/50 p-4">
            <div className="flex items-start justify-between gap-3">
              <div>
                <div className="font-bold text-slate-900">{sku.name}</div>
                <div className="mt-0.5 text-xs text-emerald-700">{sku.highlight}</div>
                {sku.grant_tokens > 0 && (
                  <div className="mt-1 text-[11px] text-slate-600">
                    包含 AI 推理额度：{fmtTokens(sku.grant_tokens * (customAmountCents ? 1 : quantity))} Token
                  </div>
                )}
              </div>
              <div className="text-right">
                <div className="text-xl font-extrabold tabular-nums text-slate-900">{fmtYuan(totalCents)}</div>
                {!customAmountCents && (
                  <div className="mt-1 inline-flex items-center gap-1.5 rounded-lg bg-white px-2 py-0.5 text-xs ring-1 ring-slate-200">
                    <button
                      disabled={Boolean(order) || quantity <= 1}
                      onClick={() => setQuantity((q) => Math.max(1, q - 1))}
                      className="px-1 font-bold text-slate-600 disabled:opacity-40"
                    >
                      −
                    </button>
                    <span className="tabular-nums font-semibold">{quantity}</span>
                    <button
                      disabled={Boolean(order) || quantity >= 20}
                      onClick={() => setQuantity((q) => Math.min(20, q + 1))}
                      className="px-1 font-bold text-slate-600 disabled:opacity-40"
                    >
                      +
                    </button>
                  </div>
                )}
              </div>
            </div>
          </div>

          {!order ? (
            <>
              {/* Shipping address for hardware orders */}
              {sku.requires_shipping && (
                <div className="space-y-2.5 rounded-2xl border border-slate-200 bg-slate-50/60 p-4">
                  <div className="text-xs font-bold text-slate-700">硬件快递收货信息（顺丰包邮）</div>
                  <div className="grid grid-cols-2 gap-2.5">
                    <input
                      value={shipName}
                      onChange={(e) => setShipName(e.target.value)}
                      placeholder="收货人姓名 *"
                      className="rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs outline-none focus:border-emerald-500"
                    />
                    <input
                      value={shipPhone}
                      onChange={(e) => setShipPhone(e.target.value)}
                      placeholder="联系手机号 *"
                      className="rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs outline-none focus:border-emerald-500"
                    />
                  </div>
                  <input
                    value={shipAddress}
                    onChange={(e) => setShipAddress(e.target.value)}
                    placeholder="省市区及详细收货地址 *"
                    className="w-full rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs outline-none focus:border-emerald-500"
                  />
                  <input
                    value={shipNote}
                    onChange={(e) => setShipNote(e.target.value)}
                    placeholder="备注（如需要开票抬头、多台分组等，选填）"
                    className="w-full rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs outline-none focus:border-emerald-500"
                  />
                </div>
              )}

              {/* Payment Provider Picker */}
              <div>
                <div className="mb-2 text-xs font-semibold text-slate-600">选择支付方式</div>
                <div className="grid grid-cols-2 gap-2.5">
                  {[
                    { id: 'wechat' as const, name: '微信支付', desc: '推荐 · 扫码秒到账' },
                    { id: 'alipay' as const, name: '支付宝', desc: '扫码快速付款' },
                  ].map((p) => (
                    <button
                      key={p.id}
                      onClick={() => setProvider(p.id)}
                      className={`rounded-2xl border px-3.5 py-3 text-left transition ${
                        provider === p.id
                          ? 'border-emerald-500 bg-emerald-50/70 ring-1 ring-emerald-200'
                          : 'border-slate-200 bg-white hover:border-slate-300'
                      }`}
                    >
                      <div className="text-xs font-bold text-slate-900">{p.name}</div>
                      <div className="mt-0.5 text-[11px] text-slate-500">{p.desc}</div>
                    </button>
                  ))}
                </div>
              </div>

              {err && <div className="rounded-xl bg-rose-50 px-3.5 py-2.5 text-xs text-rose-700 ring-1 ring-rose-200">{err}</div>}

              <button
                disabled={creating}
                onClick={createOrder}
                className="tl-btn-brand flex w-full items-center justify-center gap-2 rounded-xl py-3 text-sm font-semibold disabled:opacity-50"
              >
                <QrCode className="h-4 w-4" />
                {creating ? '正在生成站内支付二维码...' : `立即支付 ${fmtYuan(totalCents)}`}
              </button>
            </>
          ) : (
            <div className="flex flex-col items-center space-y-3 py-2 text-center">
              <div className="text-xs font-medium text-slate-500">订单号：{order.order_no}</div>
              {qrDataUrl ? (
                <div className="rounded-2xl border border-slate-200 bg-white p-3 shadow-sm">
                  <img src={qrDataUrl} alt="支付二维码" className="h-52 w-52" />
                </div>
              ) : (
                <div className="rounded-xl bg-slate-50 p-4 text-xs text-slate-500">
                  支付链接：<code className="break-all">{order.code_url}</code>
                </div>
              )}
              <div className="max-w-xs text-xs text-slate-600">{pollHint}</div>
              <div className="flex w-full gap-2 pt-2">
                <button
                  onClick={async () => {
                    const res = await api.pollStoreOrder(order.id, getUniHubToken())
                    if (res.paid) onPaid()
                    else setPollHint('暂未收到支付回调，请完成扫码后稍候或再次点击检测')
                  }}
                  className="flex-1 rounded-xl border border-slate-200 bg-white py-2.5 text-xs font-semibold text-slate-700 hover:bg-slate-50"
                >
                  我已完成支付 · 立即刷新
                </button>
                {canDevComplete && (
                  <button
                    onClick={async () => {
                      await api.devCompleteStoreOrder(order.id)
                      onPaid()
                    }}
                    className="tl-btn-brand flex-1 rounded-xl py-2.5 text-xs font-semibold"
                  >
                    模拟支付成功 (Dev)
                  </button>
                )}
              </div>
            </div>
          )}
        </div>
      </div>
    </div>
  )
}
