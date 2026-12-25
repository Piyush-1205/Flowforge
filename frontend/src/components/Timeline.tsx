import type { TaskAttempt } from '../api'
import { cn, formatDuration, TASK_STATUS, TONES } from '../lib'

/**
 * Gantt view of attempts: one row per task, one bar per attempt. Gaps between bars on a row are retry backoff or
 * re-dispatch after a lost lease; staggered rows show fan-out and fan-in.
 */
export function Timeline({
  attempts,
  taskKeys,
  now,
  selectedKey,
  onSelect,
}: {
  attempts: TaskAttempt[]
  taskKeys: string[]
  now: number
  selectedKey?: string
  onSelect?: (key: string) => void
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
      <div className="space-y-1.5">
        {taskKeys.map((key) => {
          const rows = attempts.filter((a) => a.taskKey === key)
          return (
            <button
              key={key}
              type="button"
              onClick={() => onSelect?.(key)}
              className={cn(
                'flex w-full items-center rounded-md py-1 text-left transition-colors hover:bg-zinc-100 dark:hover:bg-zinc-800/40',
                selectedKey === key && 'bg-indigo-500/5 ring-1 ring-indigo-500/30',
              )}
            >
              <span className="w-36 shrink-0 truncate pr-3 pl-2 font-mono text-xs text-zinc-600 dark:text-zinc-400">{key}</span>
              <span className="relative h-6 flex-1 rounded bg-zinc-100 dark:bg-zinc-800/40">
                {ticks.slice(1, -1).map((t) => (
                  <span key={t} className="absolute inset-y-0 w-px bg-zinc-200 dark:bg-zinc-800" style={{ left: `${t * 100}%` }} />
                ))}
                {rows.map((attempt) => {
                  const from = Date.parse(attempt.startedAt)
                  const to = attempt.finishedAt ? Date.parse(attempt.finishedAt) : now
                  const meta = TASK_STATUS[attempt.status]
                  return (
                    <span
                      key={attempt.attemptNumber}
                      title={`Attempt ${attempt.attemptNumber} · ${meta.label} · ${formatDuration(to - from)}${attempt.errorMessage ? `\n${attempt.errorMessage}` : ''}`}
                      className={cn(
                        'absolute inset-y-1 flex min-w-1 items-center justify-center overflow-hidden rounded-sm text-[10px] font-medium text-white',
                        TONES[meta.tone].bar,
                        !attempt.finishedAt && 'animate-pulse',
                      )}
                      style={{ left: at(from), width: `max(4px, calc(${at(to)} - ${at(from)}))` }}
                    >
                      {attempt.attemptNumber > 1 || rows.length > 1 ? `#${attempt.attemptNumber}` : ''}
                    </span>
                  )
                })}
              </span>
            </button>
          )
        })}
      </div>
    </div>
  )
}
