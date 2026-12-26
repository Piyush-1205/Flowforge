import { Check, Copy, LoaderCircle, RotateCcw, TriangleAlert, X, type LucideIcon } from 'lucide-react'
import { Component, useEffect, useEffectEvent, useId, useRef, useState, type ButtonHTMLAttributes, type ReactNode } from 'react'
import type { TaskStatus, WorkflowStatus } from '../api'
import { cn, formatAbsolute, formatRelative, TASK_STATUS, TONES, WORKFLOW_STATUS, type StatusMeta } from '../lib'

type ButtonProps = ButtonHTMLAttributes<HTMLButtonElement> & {
  variant?: 'primary' | 'secondary' | 'ghost' | 'danger'
  size?: 'sm' | 'md'
  icon?: LucideIcon
  loading?: boolean
}

const buttonBase =
  'inline-flex items-center justify-center gap-2 rounded-lg font-medium whitespace-nowrap transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-indigo-500 disabled:pointer-events-none disabled:opacity-50'
const secondary =
  'border border-zinc-200 bg-white text-zinc-800 shadow-xs hover:bg-zinc-50 dark:border-zinc-800 dark:bg-zinc-900 dark:text-zinc-200 dark:hover:bg-zinc-800'
/** Secondary-button styling for links that leave the console. */
export const linkButtonClass = `${buttonBase} ${secondary} h-9 px-4 text-sm`

export function Button({ variant = 'secondary', size = 'md', icon: Icon, loading, className, children, disabled, ...props }: ButtonProps) {
  return (
    <button
      {...props}
      disabled={disabled || loading}
      className={cn(
        buttonBase,
        size === 'sm' ? 'h-8 px-3 text-xs' : 'h-9 px-4 text-sm',
        variant === 'primary' && 'bg-indigo-600 text-white shadow-sm shadow-indigo-600/20 hover:bg-indigo-500',
        variant === 'secondary' && secondary,
        variant === 'ghost' && 'text-zinc-600 hover:bg-zinc-100 hover:text-zinc-900 dark:text-zinc-400 dark:hover:bg-zinc-800/70 dark:hover:text-zinc-100',
        variant === 'danger' && 'bg-rose-600 text-white shadow-sm shadow-rose-600/20 hover:bg-rose-500',
        className,
      )}
    >
      {loading ? <LoaderCircle className="size-4 animate-spin" /> : Icon && <Icon className="size-4" />}
      {children}
    </button>
  )
}

export function Card({
  title,
  description,
  actions,
  children,
  className,
  bodyClassName,
}: {
  title?: ReactNode
  description?: ReactNode
  actions?: ReactNode
  children: ReactNode
  className?: string
  bodyClassName?: string
}) {
  return (
    <section
      className={cn(
        'overflow-hidden rounded-xl border border-zinc-200 bg-white shadow-xs dark:border-zinc-800/80 dark:bg-zinc-900/60',
        className,
      )}
    >
      {(title || actions) && (
        <header className="flex items-center justify-between gap-4 border-b border-zinc-200 px-5 py-3.5 dark:border-zinc-800/80">
          <div className="min-w-0">
            <h2 className="text-sm font-semibold text-zinc-900 dark:text-zinc-100">{title}</h2>
            {description && <p className="mt-0.5 text-xs text-zinc-500">{description}</p>}
          </div>
          {actions && <div className="flex shrink-0 items-center gap-2">{actions}</div>}
        </header>
      )}
      <div className={bodyClassName}>{children}</div>
    </section>
  )
}

export function PageHeader({ title, description, actions }: { title: ReactNode; description?: ReactNode; actions?: ReactNode }) {
  return (
    <div className="mb-6 flex flex-wrap items-end justify-between gap-4">
      <div className="min-w-0">
        <h1 className="text-2xl font-semibold tracking-tight text-zinc-900 dark:text-white">{title}</h1>
        {description && <p className="mt-1 text-sm text-zinc-500 dark:text-zinc-400">{description}</p>}
      </div>
      {actions && <div className="flex items-center gap-2">{actions}</div>}
    </div>
  )
}

export function StatusBadge({ meta, size = 'md' }: { meta: StatusMeta; size?: 'sm' | 'md' }) {
  const tone = TONES[meta.tone]
  const Icon = meta.icon
  return (
    <span
      title={meta.description}
      className={cn(
        'inline-flex items-center gap-1.5 rounded-full font-medium whitespace-nowrap ring-1 ring-inset',
        size === 'sm' ? 'px-2 py-0.5 text-[11px]' : 'px-2.5 py-1 text-xs',
        tone.badge,
      )}
    >
      <Icon className={cn(size === 'sm' ? 'size-3' : 'size-3.5', Icon === LoaderCircle && 'animate-spin')} />
      {meta.label}
    </span>
  )
}

export const TaskStatusBadge = ({ status, size }: { status: TaskStatus; size?: 'sm' | 'md' }) => (
  <StatusBadge meta={TASK_STATUS[status]} size={size} />
)

export const WorkflowStatusBadge = ({ status, size }: { status: WorkflowStatus; size?: 'sm' | 'md' }) => (
  <StatusBadge meta={WORKFLOW_STATUS[status]} size={size} />
)

/** Stacked bar of succeeded / failed / active / remaining tasks. */
export function TaskProgress({ total, succeeded, failed, active }: { total: number; succeeded: number; failed: number; active: number }) {
  const pct = (n: number) => `${total === 0 ? 0 : (n / total) * 100}%`
  return (
    <div className="flex items-center gap-3">
      <div className="flex h-1.5 w-28 overflow-hidden rounded-full bg-zinc-200 dark:bg-zinc-800">
        <div className="bg-emerald-500 transition-all duration-500" style={{ width: pct(succeeded) }} />
        <div className="bg-rose-500 transition-all duration-500" style={{ width: pct(failed) }} />
        <div className="animate-pulse bg-blue-500 transition-all duration-500" style={{ width: pct(active) }} />
      </div>
      <span className="text-xs text-zinc-500 tabular-nums">
        {succeeded}/{total}
      </span>
    </div>
  )
}

export function Skeleton({ className }: { className?: string }) {
  return <div className={cn('animate-pulse rounded-md bg-zinc-200/80 dark:bg-zinc-800/80', className)} />
}

export function EmptyState({ icon: Icon, title, description, action }: { icon: LucideIcon; title: string; description?: ReactNode; action?: ReactNode }) {
  return (
    <div className="flex flex-col items-center justify-center px-6 py-14 text-center">
      <div className="mb-4 rounded-xl border border-zinc-200 bg-zinc-50 p-3 dark:border-zinc-800 dark:bg-zinc-900">
        <Icon className="size-6 text-zinc-400" />
      </div>
      <p className="text-sm font-medium text-zinc-900 dark:text-zinc-100">{title}</p>
      {description && <p className="mt-1 max-w-sm text-sm text-zinc-500">{description}</p>}
      {action && <div className="mt-5">{action}</div>}
    </div>
  )
}

export function CopyButton({ value, className }: { value: string; className?: string }) {
  const [copied, setCopied] = useState(false)
  return (
    <button
      type="button"
      title="Copy"
      onClick={(event) => {
        event.stopPropagation()
        event.preventDefault()
        void navigator.clipboard.writeText(value).then(() => {
          setCopied(true)
          setTimeout(() => setCopied(false), 1200)
        })
      }}
      className={cn('rounded p-1 text-zinc-400 transition-colors hover:bg-zinc-100 hover:text-zinc-700 dark:hover:bg-zinc-800 dark:hover:text-zinc-200', className)}
    >
      {copied ? <Check className="size-3.5 text-emerald-500" /> : <Copy className="size-3.5" />}
    </button>
  )
}

export function IdChip({ id, full }: { id: string; full?: boolean }) {
  return (
    <span className="inline-flex items-center gap-0.5 font-mono text-xs text-zinc-500 dark:text-zinc-400">
      <span title={id}>{full ? id : id.slice(0, 8)}</span>
      <CopyButton value={id} />
    </span>
  )
}

export function RelativeTime({ value, now }: { value: string; now: number }) {
  return (
    <time dateTime={value} title={formatAbsolute(value)} className="whitespace-nowrap tabular-nums">
      {formatRelative(value, now)}
    </time>
  )
}

const JSON_TOKEN = /("(?:\\.|[^"\\])*"(?:\s*:)?|\b(?:true|false|null)\b|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)/g

/** Pretty-printed JSON with lightweight syntax colouring. */
export function JsonView({ value, className }: { value: unknown; className?: string }) {
  const text = JSON.stringify(value, null, 2) ?? 'null'
  const parts = text.split(JSON_TOKEN)
  return (
    <div className={cn('group relative', className)}>
      <CopyButton value={text} className="absolute top-2 right-2 opacity-0 group-hover:opacity-100" />
      <pre className="max-h-96 overflow-auto rounded-lg border border-zinc-200 bg-zinc-50 p-4 font-mono text-xs leading-relaxed dark:border-zinc-800 dark:bg-zinc-950/70">
        {parts.map((part, index) => {
          if (index % 2 === 0) return <span key={index} className="text-zinc-500">{part}</span>
          const color = part.endsWith(':')
            ? 'text-indigo-600 dark:text-indigo-300'
            : part.startsWith('"')
              ? 'text-emerald-700 dark:text-emerald-300'
              : /^(true|false|null)$/.test(part)
                ? 'text-fuchsia-600 dark:text-fuchsia-300'
                : 'text-amber-700 dark:text-amber-300'
          return <span key={index} className={color}>{part}</span>
        })}
      </pre>
    </div>
  )
}

export function Modal({
  open,
  onClose,
  title,
  description,
  children,
  footer,
  wide,
}: {
  open: boolean
  onClose: () => void
  title: ReactNode
  description?: ReactNode
  children: ReactNode
  footer?: ReactNode
  wide?: boolean | 'xl'
}) {
  const dialog = useRef<HTMLDivElement>(null)
  const titleId = useId()
  const close = useEffectEvent(onClose)

  // Moves focus into the dialog, keeps Tab inside it, and gives focus back to the opener when it closes.
  useEffect(() => {
    if (!open) return
    const opener = document.activeElement as HTMLElement | null
    const focusable = () =>
      [...(dialog.current?.querySelectorAll<HTMLElement>('a[href],button:not([disabled]),input,select,textarea,[tabindex]:not([tabindex="-1"])') ?? [])]
    ;(dialog.current?.querySelector<HTMLElement>('[autofocus]') ?? focusable()[1] ?? focusable()[0])?.focus()
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') close()
      if (event.key !== 'Tab') return
      const items = focusable()
      if (items.length === 0) return
      const first = items[0]
      const last = items[items.length - 1]
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault()
        last.focus()
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault()
        first.focus()
      }
    }
    window.addEventListener('keydown', onKey)
    return () => {
      window.removeEventListener('keydown', onKey)
      opener?.focus()
    }
  }, [open])

  if (!open) return null
  return (
    <div className="fixed inset-0 z-50 flex items-start justify-center overflow-y-auto p-4 pt-[10vh]">
      <div className="animate-fade-in fixed inset-0 bg-zinc-950/60 backdrop-blur-sm" onClick={onClose} />
      <div
        ref={dialog}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        className={cn(
          'animate-pop-in relative w-full rounded-2xl border border-zinc-200 bg-white shadow-2xl shadow-zinc-950/20 dark:border-zinc-700/70 dark:bg-zinc-900 dark:shadow-black/50',
          wide === 'xl' ? 'max-w-6xl' : wide ? 'max-w-3xl' : 'max-w-lg',
        )}
      >
        <div className="flex items-start justify-between gap-4 border-b border-zinc-200 px-6 py-4 dark:border-zinc-800">
          <div>
            <h2 id={titleId} className="text-base font-semibold">{title}</h2>
            {description && <p className="mt-1 text-sm text-zinc-500">{description}</p>}
          </div>
          <button onClick={onClose} className="rounded-md p-1 text-zinc-400 hover:bg-zinc-100 hover:text-zinc-700 dark:hover:bg-zinc-800" aria-label="Close">
            <X className="size-4" />
          </button>
        </div>
        <div className="px-6 py-5">{children}</div>
        {footer && <div className="flex justify-end gap-2 border-t border-zinc-200 px-6 py-4 dark:border-zinc-800">{footer}</div>}
      </div>
    </div>
  )
}

export const inputClass =
  'h-9 w-full rounded-lg border border-zinc-200 bg-white px-3 text-sm shadow-xs outline-none transition placeholder:text-zinc-400 focus:border-indigo-500 focus:ring-2 focus:ring-indigo-500/20 dark:border-zinc-800 dark:bg-zinc-950'

export const textareaClass =
  'w-full rounded-lg border border-zinc-200 bg-zinc-50 p-3 font-mono text-xs leading-relaxed shadow-xs outline-none transition focus:border-indigo-500 focus:ring-2 focus:ring-indigo-500/20 dark:border-zinc-800 dark:bg-zinc-950'

export function Field({ label, hint, children }: { label: string; hint?: ReactNode; children: ReactNode }) {
  return (
    <label className="block">
      <span className="mb-1.5 block text-xs font-medium text-zinc-700 dark:text-zinc-300">{label}</span>
      {children}
      {hint && <span className="mt-1.5 block text-xs text-zinc-500">{hint}</span>}
    </label>
  )
}

export function Pagination({
  offset,
  limit,
  count,
  onChange,
}: {
  offset: number
  limit: number
  count: number
  onChange: (offset: number) => void
}) {
  return (
    <div className="flex items-center justify-between border-t border-zinc-200 px-5 py-3 text-xs text-zinc-500 dark:border-zinc-800/80">
      <span className="tabular-nums">{count === 0 ? 'No results' : `Showing ${offset + 1}–${offset + count}`}</span>
      <div className="flex gap-2">
        <Button size="sm" disabled={offset === 0} onClick={() => onChange(Math.max(0, offset - limit))}>
          Previous
        </Button>
        <Button size="sm" disabled={count < limit} onClick={() => onChange(offset + limit)}>
          Next
        </Button>
      </div>
    </div>
  )
}

export function Segmented<T extends string>({
  value,
  options,
  onChange,
  label,
}: {
  value: T
  options: { value: T; label: ReactNode; disabled?: boolean }[]
  onChange: (value: T) => void
  label: string
}) {
  return (
    <div role="radiogroup" aria-label={label} className="inline-flex rounded-lg bg-zinc-100 p-0.5 dark:bg-zinc-800/80">
      {options.map((option) => (
        <button
          key={option.value}
          type="button"
          role="radio"
          aria-checked={value === option.value}
          disabled={option.disabled}
          onClick={() => onChange(option.value)}
          className={cn(
            'rounded-md px-3 py-1 text-xs font-medium transition disabled:opacity-40',
            value === option.value
              ? 'bg-white text-zinc-900 shadow-xs dark:bg-zinc-700 dark:text-white'
              : 'text-zinc-500 hover:text-zinc-900 dark:hover:text-zinc-100',
          )}
        >
          {option.label}
        </button>
      ))}
    </div>
  )
}

/** Keeps one broken page from blanking the console; resets when the user navigates elsewhere. */
export class ErrorBoundary extends Component<{ resetKey: string; children: ReactNode }, { error?: Error; key: string }> {
  state: { error?: Error; key: string } = { key: this.props.resetKey }

  static getDerivedStateFromError(error: Error) {
    return { error }
  }

  static getDerivedStateFromProps(props: { resetKey: string }, state: { key: string }) {
    return props.resetKey === state.key ? null : { error: undefined, key: props.resetKey }
  }

  render() {
    if (!this.state.error) return this.props.children
    return (
      <Card>
        <EmptyState
          icon={TriangleAlert}
          title="This page hit an unexpected error"
          description={<span className="font-mono text-xs">{this.state.error.message}</span>}
          action={
            <Button icon={RotateCcw} onClick={() => this.setState({ error: undefined })}>
              Try again
            </Button>
          }
        />
      </Card>
    )
  }
}

export const tableClass = 'w-full text-left text-sm'
export const thClass = 'px-5 py-2.5 text-[11px] font-medium tracking-wider text-zinc-500 uppercase'
export const tdClass = 'px-5 py-3 align-middle'
export const rowClass =
  'border-t border-zinc-100 transition-colors hover:bg-zinc-50 data-[active=true]:bg-indigo-500/[0.07] data-[active=true]:shadow-[inset_2px_0_0_#6366f1] dark:border-zinc-800/60 dark:hover:bg-zinc-800/30'
