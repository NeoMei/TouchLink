import { useState } from 'react'
import { Upload, Rocket, AlertCircle, FileJson } from 'lucide-react'
import { api, Blueprint, fmtYuan } from '../api'
import { SOURCE_TYPE_LABEL } from '../formatters'
import { TlModal, TlSelect, TlSelectOption, TlSwitch } from './UiPrimitives'

const SAMPLE_DSL = JSON.stringify(
  {
    dsl_version: '1.0',
    meta: { name: '自定义公开信息采集', humanize: 'natural', default_executor: 'auto', fallback: 'esp32' },
    input_schema: {
      keyword: { type: 'string', title: '搜索关键词', default: 'TouchLink' },
    },
    steps: [
      { id: 's1', name: '唤醒屏幕', op: 'wake_screen', wait_after_ms: [300, 500] },
      { id: 's2', name: '提取页面文本与截图', op: 'extract_text', save_to: 'ctx.page_texts' },
    ],
  },
  null,
  2,
)

const SOURCE_TYPE_OPTIONS: TlSelectOption<'uploaded_dsl' | 'agentic_prompt'>[] = [
  { value: 'uploaded_dsl', label: '上传声明式流程包 (Workflow DSL)', description: '按标准 JSON 步骤精确回放' },
  { value: 'agentic_prompt', label: '自然语言 AI 自主探索', description: '由云端视觉大模型动态规划动作' },
]

const CATEGORY_OPTIONS: TlSelectOption<string>[] = [
  { value: 'research', label: '信息采集 / 核验' },
  { value: 'wechat_knowledge', label: '视频号 / 知识归档' },
  { value: 'social_patrol', label: '社媒巡检' },
  { value: 'ecommerce', label: '电商比价' },
  { value: 'general', label: '通用自动化' },
]

const BP_VISIBILITY_OPTIONS: TlSelectOption<'private' | 'tenant' | 'public'>[] = [
  { value: 'private', label: '私有自用', description: '仅本人可见与调用' },
  { value: 'tenant', label: '团队共享', description: '当前企业/团队成员可见' },
  { value: 'public', label: '公开蓝图市场', description: '开放给所有灵指用户复用' },
]

const BOUNTY_VISIBILITY_OPTIONS: TlSelectOption<'private' | 'tenant' | 'public'>[] = [
  { value: 'private', label: '私有自用（隐私隔离）', description: '仅派发给本人绑定的设备' },
  { value: 'tenant', label: '团队内部可见', description: '仅限团队设备池领取执行' },
  { value: 'public', label: '公开悬赏广场', description: '公开上架供全网用户接单赚赏金' },
]

const DISPATCH_MODE_OPTIONS: TlSelectOption<'pull_marketplace' | 'push_managed'>[] = [
  { value: 'pull_marketplace', label: 'App 广场主动领取', description: '用户在 App 端主动抢单执行' },
  { value: 'push_managed', label: 'Server 自动托管派单', description: '中枢自动下发至在线托管设备' },
]

const VERIFY_MODE_OPTIONS: TlSelectOption<'auto' | 'manual'>[] = [
  { value: 'auto', label: '自动验真秒结', description: '提交结果通过规则校验后即时发放赏金' },
  { value: 'manual', label: '人工复核放款', description: '在成果验收台人工审核通过后放款' },
]

export function UploadBlueprintModal({
  onClose,
  onCreated,
}: {
  onClose: () => void
  onCreated: () => void
}) {
  const [name, setName] = useState('')
  const [description, setDescription] = useState('')
  const [category, setCategory] = useState('research')
  const [visibility, setVisibility] = useState<'private' | 'tenant' | 'public'>('private')
  const [sourceType, setSourceType] = useState<'uploaded_dsl' | 'agentic_prompt'>('uploaded_dsl')
  const [targetPackages, setTargetPackages] = useState('')
  const [dslText, setDslText] = useState(SAMPLE_DSL)
  const [saving, setSaving] = useState(false)
  const [err, setErr] = useState('')

  const handleFile = async (file: File) => {
    const text = await file.text()
    setDslText(text)
    try {
      const parsed = JSON.parse(text)
      if (!name && parsed?.meta?.name) setName(parsed.meta.name)
      if (!targetPackages && Array.isArray(parsed?.meta?.target_packages)) {
        setTargetPackages(parsed.meta.target_packages.join(', '))
      }
    } catch {
      // let user fix syntax
    }
  }

  const submit = async () => {
    setErr('')
    if (!name.trim()) {
      setErr('请填写任务蓝图名称')
      return
    }
    let parsedDsl: Record<string, any> = {}
    if (sourceType === 'uploaded_dsl') {
      try {
        parsedDsl = JSON.parse(dslText)
      } catch {
        setErr('Workflow DSL JSON 格式不正确，请检查语法')
        return
      }
    }
    setSaving(true)
    try {
      await api.uploadBlueprint({
        name: name.trim(),
        description: description.trim(),
        category,
        source_type: sourceType,
        visibility,
        target_packages: targetPackages
          .split(',')
          .map((s) => s.trim())
          .filter(Boolean),
        dsl_json: parsedDsl,
      })
      onCreated()
      onClose()
    } catch (e: any) {
      setErr(e.message || '上传失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <TlModal
      title="建立 / 上传任务蓝图"
      subtitle="导入标准 Workflow DSL JSON 或新建 AI 自主任务模板"
      icon={<Upload className="h-4 w-4" />}
      iconTone="bg-emerald-50 text-emerald-600 ring-1 ring-emerald-200/80"
      maxWidth="max-w-2xl"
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
            {saving ? '上传入库中...' : '保存并入库'}
          </button>
        </>
      }
    >
      <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
        <div>
          <label className="tl-label">蓝图名称 *</label>
          <input
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="例如：电商公开价格核验任务"
            className="tl-input"
          />
        </div>
        <div>
          <label className="tl-label">执行引擎类型</label>
          <TlSelect value={sourceType} onChange={setSourceType} options={SOURCE_TYPE_OPTIONS} ariaLabel="执行引擎类型" />
        </div>
      </div>

      <div>
        <label className="tl-label">任务说明</label>
        <input
          value={description}
          onChange={(e) => setDescription(e.target.value)}
          placeholder="简要描述执行目标与产出结构"
          className="tl-input"
        />
      </div>

      <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-3">
        <div>
          <label className="tl-label">业务分类</label>
          <TlSelect value={category} onChange={setCategory} options={CATEGORY_OPTIONS} ariaLabel="业务分类" />
        </div>
        <div>
          <label className="tl-label">可见范围</label>
          <TlSelect value={visibility} onChange={setVisibility} options={BP_VISIBILITY_OPTIONS} ariaLabel="可见范围" />
        </div>
        <div>
          <label className="tl-label">目标包名 (可选)</label>
          <input
            value={targetPackages}
            onChange={(e) => setTargetPackages(e.target.value)}
            placeholder="如 com.example.app"
            className="tl-input"
          />
        </div>
      </div>

      {sourceType === 'uploaded_dsl' && (
        <div>
          <div className="mb-1.5 flex items-center justify-between">
            <label className="flex items-center gap-1.5 text-xs font-semibold text-slate-600">
              <FileJson className="h-3.5 w-3.5 text-emerald-600" /> Workflow DSL JSON
            </label>
            <label className="tl-btn-soft cursor-pointer rounded-lg px-2.5 py-1 text-xs">
              从本地导入 .json 文件
              <input
                type="file"
                accept=".json,application/json"
                className="hidden"
                onChange={(e) => {
                  const f = e.target.files?.[0]
                  if (f) handleFile(f)
                }}
              />
            </label>
          </div>
          <textarea
            rows={9}
            value={dslText}
            onChange={(e) => setDslText(e.target.value)}
            className="tl-code-textarea"
          />
        </div>
      )}

      {err && (
        <div className="flex items-center gap-2 rounded-xl border border-rose-200 bg-rose-50 p-3 text-xs text-rose-700">
          <AlertCircle className="h-4 w-4 shrink-0" /> {err}
        </div>
      )}
    </TlModal>
  )
}

export function PublishBountyModal({
  blueprints,
  initialBlueprint,
  onClose,
  onPublished,
}: {
  blueprints: Blueprint[]
  initialBlueprint?: Blueprint | null
  onClose: () => void
  onPublished: () => void
}) {
  const firstBp = initialBlueprint || blueprints[0]
  const [blueprintId, setBlueprintId] = useState(firstBp?.id || '')
  const selectedBp = blueprints.find((b) => b.id === blueprintId) || firstBp
  const [title, setTitle] = useState(firstBp ? `${firstBp.name} · 发布单` : '')
  const [description, setDescription] = useState(firstBp?.description || '')
  const [visibility, setVisibility] = useState<'private' | 'tenant' | 'public'>(
    firstBp?.visibility === 'public' ? 'public' : 'private',
  )
  const [dispatchMode, setDispatchMode] = useState<'pull_marketplace' | 'push_managed'>('pull_marketplace')
  const [quotaTotal, setQuotaTotal] = useState(1)
  const [rewardYuan, setRewardYuan] = useState(visibility === 'public' ? '3.00' : '0')
  const [verifyMode, setVerifyMode] = useState<'auto' | 'manual'>('auto')
  const [payloadText, setPayloadText] = useState(() => {
    const defaults: Record<string, any> = {}
    Object.entries(firstBp?.input_schema_json || {}).forEach(([k, v]: [string, any]) => {
      if (v && typeof v === 'object' && 'default' in v) defaults[k] = v.default
    })
    return JSON.stringify(defaults, null, 2)
  })
  const [autoTriggerPush, setAutoTriggerPush] = useState(true)
  const [saving, setSaving] = useState(false)
  const [err, setErr] = useState('')

  const rewardCents = Math.max(0, Math.round(Number(rewardYuan || 0) * 100))
  const unitBase = rewardCents
  const feeUnit = Math.floor((unitBase * 500) / 10000)
  const royaltyUnit = Math.floor((unitBase * (selectedBp?.royalty_bps || 0)) / 10000)
  const estimatedEscrow = (unitBase + feeUnit + royaltyUnit) * Math.max(1, quotaTotal)

  const handleBpChange = (id: string) => {
    setBlueprintId(id)
    const bp = blueprints.find((b) => b.id === id)
    if (bp) {
      setTitle(`${bp.name} · 任务单`)
      setDescription(bp.description)
      const defaults: Record<string, any> = {}
      Object.entries(bp.input_schema_json || {}).forEach(([k, v]: [string, any]) => {
        if (v && typeof v === 'object' && 'default' in v) defaults[k] = v.default
      })
      setPayloadText(JSON.stringify(defaults, null, 2))
    }
  }

  const blueprintOptions: TlSelectOption<string>[] = blueprints.map((bp) => ({
    value: bp.id,
    label: bp.name,
    description: bp.description || bp.code,
    badge: SOURCE_TYPE_LABEL[bp.source_type]?.label || bp.source_type,
    badgeTone: bp.source_type === 'builtin_handler' ? 'emerald' : 'cyan',
  }))

  const submit = async () => {
    setErr('')
    if (!blueprintId || !title.trim()) {
      setErr('请选择任务蓝图并填写发布标题')
      return
    }
    let parsedPayload: Record<string, any> = {}
    try {
      parsedPayload = payloadText.trim() ? JSON.parse(payloadText) : {}
    } catch {
      setErr('输入参数 JSON 格式不正确')
      return
    }
    setSaving(true)
    try {
      await api.createBounty({
        blueprint_id: blueprintId,
        title: title.trim(),
        description: description.trim(),
        visibility,
        dispatch_mode: dispatchMode,
        input_payload: parsedPayload,
        quota_total: Math.max(1, quotaTotal),
        reward_cents: rewardCents,
        hw_bonus_cents: 0,
        verify_mode: verifyMode,
        publish_immediately: true,
        auto_trigger_push_task: dispatchMode === 'push_managed' && autoTriggerPush,
      })
      onPublished()
      onClose()
    } catch (e: any) {
      setErr(e.message || '发布失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <TlModal
      title="建立并发布任务 / 悬赏单"
      subtitle="支持私有自用自动调度，或托管奖励金上架至公开任务广场"
      icon={<Rocket className="h-4 w-4" />}
      iconTone="bg-cyan-50 text-cyan-700 ring-1 ring-cyan-200/80"
      maxWidth="max-w-2xl"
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
            {saving ? '发布中...' : '确认发布'}
          </button>
        </>
      }
    >
      <div>
        <label className="tl-label">选择任务蓝图 *</label>
        <TlSelect
          value={blueprintId}
          onChange={handleBpChange}
          options={blueprintOptions}
          placeholder="请选择一个任务蓝图"
          ariaLabel="选择任务蓝图"
        />
      </div>

      <div>
        <label className="tl-label">任务发布标题 *</label>
        <input
          value={title}
          onChange={(e) => setTitle(e.target.value)}
          placeholder="填写清晰的任务标题"
          className="tl-input"
        />
      </div>

      <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-3">
        <div>
          <label className="tl-label">可见范围</label>
          <TlSelect value={visibility} onChange={setVisibility} options={BOUNTY_VISIBILITY_OPTIONS} ariaLabel="可见范围" />
        </div>
        <div>
          <label className="tl-label">分发模式</label>
          <TlSelect value={dispatchMode} onChange={setDispatchMode} options={DISPATCH_MODE_OPTIONS} ariaLabel="分发模式" />
        </div>
        <div>
          <label className="tl-label">验收模式</label>
          <TlSelect value={verifyMode} onChange={setVerifyMode} options={VERIFY_MODE_OPTIONS} ariaLabel="验收模式" />
        </div>
      </div>

      <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
        <div>
          <label className="tl-label">名额 / 份数</label>
          <input
            type="number"
            min={1}
            max={500}
            value={quotaTotal}
            onChange={(e) => setQuotaTotal(Number(e.target.value || 1))}
            className="tl-input tabular-nums"
          />
        </div>
        <div>
          <label className="tl-label">单份奖励金 (元)</label>
          <input
            type="number"
            step="0.5"
            min={0}
            value={rewardYuan}
            onChange={(e) => setRewardYuan(e.target.value)}
            className="tl-input tabular-nums"
          />
        </div>
      </div>

      {dispatchMode === 'push_managed' && (
        <div className="flex items-center justify-between gap-3 rounded-2xl border border-cyan-200 bg-cyan-50/60 px-4 py-3 text-xs font-medium text-cyan-900">
          <span>发布后立即派发到当前在线托管设备执行</span>
          <TlSwitch size="sm" checked={autoTriggerPush} onChange={setAutoTriggerPush} ariaLabel="发布后立即派发" />
        </div>
      )}

      <div>
        <label className="tl-label">运行参数 (JSON)</label>
        <textarea
          rows={4}
          value={payloadText}
          onChange={(e) => setPayloadText(e.target.value)}
          className="tl-code-textarea !text-cyan-300"
        />
      </div>

      {estimatedEscrow > 0 && (
        <div className="rounded-2xl border border-amber-200 bg-amber-50 p-3.5 text-xs text-amber-900">
          发布时将冻结托管预算：<strong className="text-base tabular-nums text-amber-700">{fmtYuan(estimatedEscrow)}</strong>
          （含单份赏金 {fmtYuan(unitBase)} + 平台服务费 {fmtYuan(feeUnit)}
          {royaltyUnit > 0 ? ` + 作者分成 ${fmtYuan(royaltyUnit)}` : ''} × {quotaTotal} 份；未完成部分下架秒退回可用余额）
        </div>
      )}

      {err && (
        <div className="flex items-center gap-2 rounded-xl border border-rose-200 bg-rose-50 p-3 text-xs text-rose-700">
          <AlertCircle className="h-4 w-4 shrink-0" /> {err}
        </div>
      )}
    </TlModal>
  )
}
