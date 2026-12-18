import { ReactNode, useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { Check, ChevronDown, X } from 'lucide-react'

/* ============================================================================
 * TlSelect — Unified Porcelain-Light Portal Dropdown (replaces native <select>)
 * ============================================================================ */

export interface TlSelectOption<T extends string = string> {
  value: T
  label: string
  description?: string
  badge?: string
  badgeTone?: 'emerald' | 'cyan' | 'amber' | 'slate'
  dot?: 'online' | 'offline'
}

const BADGE_TONE_CLASS: Record<NonNullable<TlSelectOption['badgeTone']>, string> = {
  emerald: 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200/80',
  cyan: 'bg-cyan-50 text-cyan-700 ring-1 ring-cyan-200/80',
  amber: 'bg-amber-50 text-amber-700 ring-1 ring-amber-200/80',
  slate: 'bg-slate-100 text-slate-600 ring-1 ring-slate-200/80',
}

export function TlSelect<T extends string = string>({
  value,
  onChange,
  options,
  placeholder = '请选择',
  disabled = false,
  className = '',
  ariaLabel,
}: {
  value: T
  onChange: (value: T) => void
  options: TlSelectOption<T>[]
  placeholder?: string
  disabled?: boolean
  className?: string
  ariaLabel?: string
}) {
  const [open, setOpen] = useState(false)
  const [activeIdx, setActiveIdx] = useState(-1)
  const [menuPos, setMenuPos] = useState<{
    top: number
    left: number
    width: number
    maxHeight: number
    placement: 'bottom' | 'top'
  } | null>(null)

  const triggerRef = useRef<HTMLButtonElement | null>(null)
  const menuRef = useRef<HTMLDivElement | null>(null)

  const selectedIdx = options.findIndex((o) => o.value === value)
  const selected = selectedIdx >= 0 ? options[selectedIdx] : null

  const updatePosition = useCallback(() => {
    const el = triggerRef.current
    if (!el) return
    const rect = el.getBoundingClientRect()
    const viewportW = window.innerWidth
    const viewportH = window.innerHeight
    const gap = 6
    const margin = 12
    const estimatedHeight = Math.min(272, Math.max(56, options.length * 46 + 14))
    const spaceBelow = viewportH - rect.bottom - margin
    const spaceAbove = rect.top - margin
    const openUp = spaceBelow < Math.min(estimatedHeight, 180) && spaceAbove > spaceBelow
    const maxHeight = Math.max(120, Math.min(280, (openUp ? spaceAbove : spaceBelow) - gap))
    const hasDescriptions = options.some((o) => Boolean(o.description))
    const minMenuWidth = hasDescriptions ? 276 : 204
    const width = Math.min(Math.max(rect.width, minMenuWidth), viewportW - margin * 2)
    const left = Math.max(margin, Math.min(rect.left, viewportW - width - margin))
    const top = openUp ? Math.max(margin, rect.top - gap) : rect.bottom + gap
    setMenuPos({
      top,
      left,
      width,
      maxHeight,
      placement: openUp ? 'top' : 'bottom',
    })
  }, [options.length])

  useLayoutEffect(() => {
    if (!open) return
    updatePosition()
  }, [open, updatePosition])

  useEffect(() => {
    if (!open) return
    const onResizeOrScroll = () => updatePosition()
    const onMouseDown = (e: MouseEvent) => {
      const target = e.target as Node
      if (triggerRef.current?.contains(target) || menuRef.current?.contains(target)) return
      setOpen(false)
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault()
        e.stopPropagation()
        e.stopImmediatePropagation()
        setOpen(false)
        triggerRef.current?.focus()
      } else if (e.key === 'ArrowDown') {
        e.preventDefault()
        setActiveIdx((i) => (options.length ? (i + 1 + options.length) % options.length : -1))
      } else if (e.key === 'ArrowUp') {
        e.preventDefault()
        setActiveIdx((i) => (options.length ? (i - 1 + options.length) % options.length : -1))
      } else if (e.key === 'Enter') {
        if (activeIdx >= 0 && options[activeIdx]) {
          e.preventDefault()
          onChange(options[activeIdx].value)
          setOpen(false)
          triggerRef.current?.focus()
        }
      } else if (e.key === 'Tab') {
        setOpen(false)
      }
    }
    window.addEventListener('resize', onResizeOrScroll)
    window.addEventListener('scroll', onResizeOrScroll, true)
    document.addEventListener('mousedown', onMouseDown)
    document.addEventListener('keydown', onKeyDown, true)
    return () => {
      window.removeEventListener('resize', onResizeOrScroll)
      window.removeEventListener('scroll', onResizeOrScroll, true)
      document.removeEventListener('mousedown', onMouseDown)
      document.removeEventListener('keydown', onKeyDown, true)
    }
  }, [open, activeIdx, options, onChange, updatePosition])

  const toggleOpen = () => {
    if (disabled) return
    setOpen((prev) => {
      const next = !prev
      if (next) {
        setActiveIdx(selectedIdx >= 0 ? selectedIdx : 0)
      }
      return next
    })
  }

  return (
    <>
      <button
        ref={triggerRef}
        type="button"
        role="combobox"
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        data-open={open ? 'true' : 'false'}
        disabled={disabled}
        onClick={toggleOpen}
        onKeyDown={(e) => {
          if (!open && (e.key === 'ArrowDown' || e.key === 'ArrowUp' || e.key === 'Enter' || e.key === ' ')) {
            e.preventDefault()
            setActiveIdx(selectedIdx >= 0 ? selectedIdx : 0)
            setOpen(true)
          }
        }}
        className={`tl-select-trigger flex items-center justify-between gap-2 text-left ${className}`}
      >
        <span className="flex min-w-0 flex-1 items-center gap-2">
          {selected?.dot && (
            <span
              className={`h-2 w-2 shrink-0 rounded-full ${
                selected.dot === 'online' ? 'bg-emerald-500' : 'bg-slate-300'
              }`}
            />
          )}
          <span className={`truncate ${selected ? 'font-medium text-slate-900' : 'text-slate-400'}`}>
            {selected ? selected.label : placeholder}
          </span>
          {selected?.badge && (
            <span
              className={`shrink-0 rounded-md px-1.5 py-0.5 text-[10px] font-semibold ${
                BADGE_TONE_CLASS[selected.badgeTone || 'slate']
              }`}
            >
              {selected.badge}
            </span>
          )}
        </span>
        <ChevronDown
          className={`h-4 w-4 shrink-0 text-slate-400 transition-transform duration-150 ${
            open ? 'rotate-180 text-emerald-600' : ''
          }`}
        />
      </button>

      {open &&
        menuPos &&
        createPortal(
          <div
            ref={menuRef}
            role="listbox"
            style={{
              position: 'fixed',
              top: menuPos.placement === 'top' ? undefined : menuPos.top,
              bottom: menuPos.placement === 'top' ? window.innerHeight - menuPos.top : undefined,
              left: menuPos.left,
              width: menuPos.width,
              maxHeight: menuPos.maxHeight,
              zIndex: 90,
            }}
            className="tl-popover-panel overflow-y-auto rounded-2xl border border-slate-200/90 bg-white p-1.5"
          >
            {options.length === 0 ? (
              <div className="px-3 py-2.5 text-center text-xs text-slate-400">暂无可选项</div>
            ) : (
              <div className="space-y-0.5">
                {options.map((opt, idx) => {
                  const isSelected = opt.value === value
                  const isFocused = idx === activeIdx
                  return (
                    <button
                      key={opt.value}
                      type="button"
                      role="option"
                      aria-selected={isSelected}
                      onMouseEnter={() => setActiveIdx(idx)}
                      onClick={() => {
                        onChange(opt.value)
                        setOpen(false)
                        triggerRef.current?.focus()
                      }}
                      className={`flex w-full items-center justify-between gap-2.5 rounded-xl px-3 py-2 text-left transition ${
                        isSelected
                          ? 'bg-emerald-50/90 text-emerald-900'
                          : isFocused
                          ? 'bg-slate-50 text-slate-900'
                          : 'text-slate-700 hover:bg-slate-50'
                      }`}
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2">
                          {opt.dot && (
                            <span
                              className={`h-2 w-2 shrink-0 rounded-full ${
                                opt.dot === 'online' ? 'bg-emerald-500' : 'bg-slate-300'
                              }`}
                            />
                          )}
                          <span className={`truncate text-[13px] ${isSelected ? 'font-semibold' : 'font-medium'}`}>
                            {opt.label}
                          </span>
                          {opt.badge && (
                            <span
                              className={`shrink-0 rounded-md px-1.5 py-0.5 text-[10px] font-semibold ${
                                BADGE_TONE_CLASS[opt.badgeTone || 'slate']
                              }`}
                            >
                              {opt.badge}
                            </span>
                          )}
                        </div>
                        {opt.description && (
                          <div className="mt-0.5 text-[11px] leading-snug text-slate-400">{opt.description}</div>
                        )}
                      </div>
                      <span className="flex h-4 w-4 shrink-0 items-center justify-center">
                        {isSelected && <Check className="h-4 w-4 text-emerald-600" />}
                      </span>
                    </button>
                  )
                })}
              </div>
            )}
          </div>,
          document.body,
        )}
    </>
  )
}

/* ============================================================================
 * TlSwitch — Unified Porcelain-Light Toggle Switch (replaces raw checkboxes)
 * ============================================================================ */

export function TlSwitch({
  checked,
  onChange,
  disabled = false,
  size = 'md',
  ariaLabel,
}: {
  checked: boolean
  onChange: (checked: boolean) => void
  disabled?: boolean
  size?: 'sm' | 'md'
  ariaLabel?: string
}) {
  const trackClass = size === 'sm' ? 'h-5 w-9' : 'h-6 w-11'
  const thumbClass =
    size === 'sm'
      ? checked
        ? 'h-3.5 w-3.5 translate-x-4'
        : 'h-3.5 w-3.5 translate-x-0.5'
      : checked
      ? 'h-4.5 w-4.5 translate-x-5'
      : 'h-4.5 w-4.5 translate-x-0.5'

  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={ariaLabel}
      disabled={disabled}
      onClick={() => !disabled && onChange(!checked)}
      className={`relative inline-flex shrink-0 cursor-pointer items-center rounded-full transition-colors duration-200 focus:outline-none focus-visible:ring-4 focus-visible:ring-emerald-500/20 disabled:cursor-not-allowed disabled:opacity-50 ${trackClass} ${
        checked ? 'bg-gradient-to-r from-emerald-500 to-cyan-500' : 'bg-slate-200 hover:bg-slate-300/90'
      }`}
    >
      <span
        className={`pointer-events-none inline-block transform rounded-full bg-white shadow-sm ring-1 ring-slate-900/5 transition-transform duration-200 ${thumbClass}`}
      />
    </button>
  )
}

/* ============================================================================
 * TlSegmentedTabs — Unified Segmented Control across all Console Sections
 * ============================================================================ */

export interface TlTabItem<T extends string = string> {
  id: T
  label: string
  icon?: any
  count?: number
}

export function TlSegmentedTabs<T extends string = string>({
  items,
  value,
  onChange,
  fullWidth = false,
  className = '',
}: {
  items: TlTabItem<T>[]
  value: T
  onChange: (id: T) => void
  fullWidth?: boolean
  className?: string
}) {
  return (
    <div
      className={`inline-flex flex-wrap items-center gap-1 rounded-2xl border border-slate-200/80 bg-slate-100/85 p-1 ${
        fullWidth ? 'w-full' : ''
      } ${className}`}
    >
      {items.map((item) => {
        const Icon = item.icon
        const active = value === item.id
        return (
          <button
            key={item.id}
            type="button"
            onClick={() => onChange(item.id)}
            className={`flex items-center justify-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold whitespace-nowrap transition ${
              fullWidth ? 'flex-1' : ''
            } ${
              active
                ? 'bg-white text-slate-900 shadow-xs ring-1 ring-slate-200/80'
                : 'text-slate-500 hover:text-slate-800'
            }`}
          >
            {Icon && <Icon className={`h-3.5 w-3.5 ${active ? 'text-emerald-600' : 'text-slate-400'}`} />}
            <span>{item.label}</span>
            {typeof item.count === 'number' && (
              <span
                className={`rounded-full px-1.5 py-0.25 text-[10px] tabular-nums ${
                  active ? 'bg-emerald-50 text-emerald-700' : 'bg-slate-200/80 text-slate-500'
                }`}
              >
                {item.count}
              </span>
            )}
          </button>
        )
      })}
    </div>
  )
}

/* ============================================================================
 * TlModal — Unified Porcelain-Light Modal Shell
 * ============================================================================ */

export function TlModal({
  title,
  subtitle,
  icon,
  iconTone = 'bg-emerald-50 text-emerald-600 ring-1 ring-emerald-200/80',
  maxWidth = 'max-w-2xl',
  onClose,
  footer,
  children,
}: {
  title: string
  subtitle?: string
  icon?: ReactNode
  iconTone?: string
  maxWidth?: 'max-w-md' | 'max-w-lg' | 'max-w-xl' | 'max-w-2xl'
  onClose: () => void
  footer?: ReactNode
  children: ReactNode
}) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [onClose])

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/45 p-4 backdrop-blur-sm"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose()
      }}
    >
      <div
        className={`w-full ${maxWidth} overflow-hidden rounded-3xl border border-slate-200 bg-white shadow-2xl`}
        onMouseDown={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between gap-3 border-b border-slate-100 bg-slate-50/75 px-6 py-4">
          <div className="flex min-w-0 items-center gap-3">
            {icon && (
              <div className={`flex h-9 w-9 shrink-0 items-center justify-center rounded-xl ${iconTone}`}>
                {icon}
              </div>
            )}
            <div className="min-w-0">
              <h3 className="truncate text-base font-bold text-slate-900">{title}</h3>
              {subtitle && <p className="mt-0.5 truncate text-xs text-slate-500">{subtitle}</p>}
            </div>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭"
            className="shrink-0 rounded-xl p-1.5 text-slate-400 transition hover:bg-slate-200/60 hover:text-slate-700"
          >
            <X className="h-5 w-5" />
          </button>
        </div>

        <div className="max-h-[72vh] space-y-4 overflow-y-auto px-6 py-5 text-sm">{children}</div>

        {footer && (
          <div className="flex items-center justify-end gap-2.5 border-t border-slate-100 bg-slate-50/75 px-6 py-4">
            {footer}
          </div>
        )}
      </div>
    </div>
  )
}
