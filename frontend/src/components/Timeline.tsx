import type { TaskAttempt } from '../api'
import { cn, formatDuration, gapLabel, TONES, type StatusMeta } from '../lib'

const RUNNING_STRIPES = 'repeating-linear-gradient(135deg, rgb(255 255 255 / 0.22) 0 4px, transparent 4px 8px)'

/**
 * Gantt view of attempts: one row per task, one bar per attempt. Bars are individually selectable; the dashed
 * segment between two bars is the gap before the next attempt, labelled from how the earlier attempt ended.
 */
export function Timeline({
  attempts,
  taskKeys,
  now,
  selectedKey,
  selectedAttempt,
  outcome,
  onSelect,
}: {
  attempts: TaskAttempt[]
  taskKeys: string[]
  now: number
  selectedKey?: string
  selectedAttempt?: number
  outcome: (attempt: TaskAttempt) => StatusMeta
  onSelect: (key: string, attempt?: number) => void
}) {
  if (attempts.length === 0) {
    return <p className="px-5 py-10 text-center text-sm text-zinc-500">No attempts yet.</p>
  }
  const start = Math.min(...attempts.map((a) => Date.parse(a.startedAt)))
  const end = Math.max(...attempts.map((a) => (a.finishedAt ? Date.parse(a.finishedAt) : now)), start + 1)
  const span = end - start
  const at = (ms: number) => `${((ms - start) / span) * 100}%`
  const ticks = [0, 0.25, 0.5, 0.75, 1]

  return (
    <div className="px-5 py-4">
      <div className="relative ml-36 h-5 text-[10px] text-zinc-500 tabular-nums">
        {ticks.map((t) => (
          <span key={t} className="absolute -translate-x-1/2 first:translate-x-0 last:-translate-x-full" style={{ left: `${t * 100}%` }}>
            +{formatDuration(span * t)}
          </span>
        ))}
      </div>
      <div className="space-y-1">
        {taskKeys.map((key) => {
          const rows = attempts.filter((a) => a.taskKey === key).sort((a, b) => a.attemptNumber - b.attemptNumber)
          return (
            <div key={key} className={cn('flex items-center rounded-md py-1 transition-colors', selectedKey === key && 'bg-indigo-500/[0.06]')}>
              <button
                type="button"
                onClick={() => onSelect(key)}
                aria-pressed={selectedKey === key && selectedAttempt === undefined}
                className={cn(
                  'w-36 shrink-0 truncate rounded pr-3 pl-2 text-left font-mono text-xs hover:text-zinc-900 dark:hover:text-zinc-100',
                  selectedKey === key ? 'font-semibold text-indigo-700 dark:text-indigo-300' : 'text-zinc-600 dark:text-zinc-400',
                )}
              >
                {key}
              </button>
              <div className="relative h-6 flex-1 rounded bg-zinc-100 dark:bg-zinc-800/40">
                {ticks.slice(1, -1).map((t) => (
                  <span key={t} className="absolute inset-y-0 w-px bg-zinc-200 dark:bg-zinc-800" style={{ left: `${t * 100}%` }} />
                ))}
                {rows.slice(1).map((next, index) => {
                  const previous = rows[index]
                  if (!previous.finishedAt) return null
                  const from = Date.parse(previous.finishedAt)
                  const to = Date.parse(next.startedAt)
                  return (
                    <span
                      key={`gap-${next.attemptNumber}`}
                      title={`${gapLabel(previous)} · ${formatDuration(to - from)}`}
                      className="absolute top-1/2 border-t border-dashed border-zinc-400 dark:border-zinc-500"
                      style={{ left: at(from), width: `calc(${at(to)} - ${at(from)})` }}
                    />
                  )
                })}
                {rows.map((attempt) => {
                  const from = Date.parse(attempt.startedAt)
                  const to = attempt.finishedAt ? Date.parse(attempt.finishedAt) : now
                  const meta = outcome(attempt)
                  const active = selectedKey === key && selectedAttempt === attempt.attemptNumber
                  return (
                    <button
                      key={attempt.attemptNumber}
                      type="button"
                      onClick={() => onSelect(key, attempt.attemptNumber)}
                      aria-pressed={active}
                      aria-label={`${key} attempt ${attempt.attemptNumber}: ${meta.label}, ${formatDuration(to - from)}`}
                      title={`Attempt #${attempt.attemptNumber} · ${meta.label} · ${formatDuration(to - from)}${attempt.errorMessage ? `\n${attempt.errorMessage}` : ''}`}
                      className={cn(
                        'absolute inset-y-1 flex min-w-1 items-center justify-center overflow-hidden rounded-sm text-[10px] font-semibold text-white transition-shadow hover:brightness-110',
                        TONES[meta.tone].bar,
                        active && 'z-10 ring-2 ring-indigo-500 ring-offset-2 ring-offset-white dark:ring-offset-zinc-900',
                      )}
                      style={{ left: at(from), width: `max(6px, calc(${at(to)} - ${at(from)}))`, backgroundImage: attempt.finishedAt ? undefined : RUNNING_STRIPES }}
                    >
                      {rows.length > 1 ? `#${attempt.attemptNumber}` : ''}
                    </button>
                  )
                })}
              </div>
            </div>
          )
        })}
      </div>
    </div>
  )
}
