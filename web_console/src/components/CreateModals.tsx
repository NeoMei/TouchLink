import { useState } from 'react'
import { X, Upload, Rocket, AlertCircle, FileJson } from 'lucide-react'
import { api, Blueprint, fmtYuan } from '../api'
import { SOURCE_TYPE_LABEL } from '../formatters'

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
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/45 p-4 backdrop-blur-sm">
      <div className="w-full max-w-2xl overflow-hidden rounded-3xl border border-slate-200 bg-white shadow-2xl">
        <div className="flex items-center justify-between border-b border-slate-100 bg-slate-50/70 px-6 py-4">
          <div className="flex items-center gap-2.5">
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-emerald-50 text-emerald-600 ring-1 ring-emerald-200">
              <Upload className="h-4 w-4" />
            </div>
            <div>
              <h3 className="text-base font-semibold text-slate-900">建立 / 上传任务蓝图</h3>
              <p className="text-xs text-slate-500">导入标准 Workflow DSL JSON 或新建 AI 自主任务模板</p>
            </div>
          </div>
          <button onClick={onClose} className="rounded-xl p-1.5 text-slate-400 hover:bg-slate-100 hover:text-slate-700">
            <X className="h-5 w-5" />
          </button>
        </div>

        <div className="max-h-[70vh] space-y-4 overflow-y-auto px-6 py-5 text-sm">
          <div className="grid grid-cols-2 gap-3.5">
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">蓝图名称 *</label>
              <input
                value={name}
                onChange={(e) => setName(e.target.value)}
                placeholder="例如：电商公开价格核验任务"
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3.5 py-2.5 text-slate-900 outline-none focus:border-emerald-500 focus:bg-white"
              />
            </div>
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">执行引擎类型</label>
              <select
                value={sourceType}
                onChange={(e) => setSourceType(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3.5 py-2.5 text-slate-900 outline-none focus:border-emerald-500 focus:bg-white"
              >
                <option value="uploaded_dsl">上传声明式流程包 (Workflow DSL)</option>
                <option value="agentic_prompt">自然语言 AI 自主探索</option>
              </select>
            </div>
          </div>

          <div>
            <label className="mb-1.5 block text-xs font-medium text-slate-600">任务说明</label>
            <input
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="简要描述执行目标与产出结构"
              className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3.5 py-2.5 text-slate-900 outline-none focus:border-emerald-500 focus:bg-white"
            />
          </div>

          <div className="grid grid-cols-3 gap-3">
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">业务分类</label>
              <select
                value={category}
                onChange={(e) => setCategory(e.target.value)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900"
              >
                <option value="research">信息采集 / 核验</option>
                <option value="wechat_knowledge">视频号 / 知识归档</option>
                <option value="social_patrol">社媒巡检</option>
                <option value="ecommerce">电商比价</option>
                <option value="general">通用自动化</option>
              </select>
            </div>
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">可见范围</label>
              <select
                value={visibility}
                onChange={(e) => setVisibility(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900"
              >
                <option value="private">私有自用</option>
                <option value="tenant">团队共享</option>
                <option value="public">公开蓝图市场</option>
              </select>
            </div>
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">目标包名 (可选)</label>
              <input
                value={targetPackages}
                onChange={(e) => setTargetPackages(e.target.value)}
                placeholder="如 com.example.app"
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900"
              />
            </div>
          </div>

          {sourceType === 'uploaded_dsl' && (
            <div>
              <div className="mb-1.5 flex items-center justify-between">
                <label className="flex items-center gap-1.5 text-xs font-medium text-slate-600">
                  <FileJson className="h-3.5 w-3.5 text-emerald-600" /> Workflow DSL JSON
                </label>
                <label className="cursor-pointer rounded-lg border border-emerald-200 bg-emerald-50 px-2.5 py-1 text-xs font-medium text-emerald-700 hover:bg-emerald-100">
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
                className="w-full rounded-2xl border border-slate-200 bg-slate-900 p-3.5 font-mono text-xs leading-relaxed text-emerald-300 outline-none focus:border-emerald-500"
              />
            </div>
          )}

          {err && (
            <div className="flex items-center gap-2 rounded-xl border border-rose-200 bg-rose-50 p-3 text-xs text-rose-700">
              <AlertCircle className="h-4 w-4 shrink-0" /> {err}
            </div>
          )}
        </div>

        <div className="flex justify-end gap-2.5 border-t border-slate-100 bg-slate-50/70 px-6 py-4">
          <button onClick={onClose} className="rounded-xl border border-slate-200 bg-white px-4 py-2 text-sm font-medium text-slate-600 hover:bg-slate-50">
            取消
          </button>
          <button
            disabled={saving}
            onClick={submit}
            className="tl-btn-brand rounded-xl px-5 py-2 text-sm disabled:opacity-50"
          >
            {saving ? '上传入库中...' : '保存并入库'}
          </button>
        </div>
      </div>
    </div>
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
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/45 p-4 backdrop-blur-sm">
      <div className="w-full max-w-2xl overflow-hidden rounded-3xl border border-slate-200 bg-white shadow-2xl">
        <div className="flex items-center justify-between border-b border-slate-100 bg-slate-50/70 px-6 py-4">
          <div className="flex items-center gap-2.5">
            <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-cyan-50 text-cyan-700 ring-1 ring-cyan-200">
              <Rocket className="h-4 w-4" />
            </div>
            <div>
              <h3 className="text-base font-semibold text-slate-900">建立并发布任务 / 悬赏单</h3>
              <p className="text-xs text-slate-500">支持私有自用自动调度，或托管奖励金上架至公开任务广场</p>
            </div>
          </div>
          <button onClick={onClose} className="rounded-xl p-1.5 text-slate-400 hover:bg-slate-100 hover:text-slate-700">
            <X className="h-5 w-5" />
          </button>
        </div>

        <div className="max-h-[72vh] space-y-4 overflow-y-auto px-6 py-5 text-sm">
          <div>
            <label className="mb-1.5 block text-xs font-medium text-slate-600">选择任务蓝图 *</label>
            <select
              value={blueprintId}
              onChange={(e) => handleBpChange(e.target.value)}
              className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3.5 py-2.5 text-slate-900"
            >
              {blueprints.map((bp) => (
                <option key={bp.id} value={bp.id}>
                  [{SOURCE_TYPE_LABEL[bp.source_type]?.label || bp.source_type}] {bp.name}
                </option>
              ))}
            </select>
          </div>

          <div>
            <label className="mb-1.5 block text-xs font-medium text-slate-600">任务发布标题 *</label>
            <input
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3.5 py-2.5 text-slate-900 outline-none focus:border-emerald-500 focus:bg-white"
            />
          </div>

          <div className="grid grid-cols-3 gap-3">
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">可见范围</label>
              <select
                value={visibility}
                onChange={(e) => setVisibility(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900"
              >
                <option value="private">私有自用（隐私隔离）</option>
                <option value="tenant">团队内部可见</option>
                <option value="public">公开悬赏广场</option>
              </select>
            </div>
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">分发模式</label>
              <select
                value={dispatchMode}
                onChange={(e) => setDispatchMode(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900"
              >
                <option value="pull_marketplace">App 广场主动领取</option>
                <option value="push_managed">Server 自动托管派单</option>
              </select>
            </div>
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">验收模式</label>
              <select
                value={verifyMode}
                onChange={(e) => setVerifyMode(e.target.value as any)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900"
              >
                <option value="auto">自动验真秒结</option>
                <option value="manual">人工复核放款</option>
              </select>
            </div>
          </div>

          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">名额 / 份数</label>
              <input
                type="number"
                min={1}
                max={500}
                value={quotaTotal}
                onChange={(e) => setQuotaTotal(Number(e.target.value || 1))}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900 tabular-nums"
              />
            </div>
            <div>
              <label className="mb-1.5 block text-xs font-medium text-slate-600">单份奖励金 (元)</label>
              <input
                type="number"
                step="0.5"
                min={0}
                value={rewardYuan}
                onChange={(e) => setRewardYuan(e.target.value)}
                className="w-full rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2.5 text-slate-900 tabular-nums"
              />
            </div>
          </div>

          {dispatchMode === 'push_managed' && (
            <label className="flex items-center gap-2 rounded-xl border border-cyan-200 bg-cyan-50/60 px-3.5 py-2.5 text-xs font-medium text-cyan-800">
              <input
                type="checkbox"
                checked={autoTriggerPush}
                onChange={(e) => setAutoTriggerPush(e.target.checked)}
                className="accent-emerald-600"
              />
              发布后立即派发到当前在线托管设备执行
            </label>
          )}

          <div>
            <label className="mb-1.5 block text-xs font-medium text-slate-600">运行参数 (JSON)</label>
            <textarea
              rows={4}
              value={payloadText}
              onChange={(e) => setPayloadText(e.target.value)}
              className="w-full rounded-2xl border border-slate-200 bg-slate-900 p-3.5 font-mono text-xs text-cyan-300"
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
        </div>

        <div className="flex justify-end gap-2.5 border-t border-slate-100 bg-slate-50/70 px-6 py-4">
          <button onClick={onClose} className="rounded-xl border border-slate-200 bg-white px-4 py-2 text-sm font-medium text-slate-600 hover:bg-slate-50">
            取消
          </button>
          <button
            disabled={saving}
            onClick={submit}
            className="tl-btn-brand rounded-xl px-5 py-2 text-sm disabled:opacity-50"
          >
            {saving ? '发布中...' : '确认发布'}
          </button>
        </div>
      </div>
    </div>
  )
}
