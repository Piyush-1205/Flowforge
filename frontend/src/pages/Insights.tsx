import { ChartLine } from 'lucide-react'
import { useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { useInsights, useWorkflows, type InsightsWindow, type Outcomes } from '../api'
import { Card, EmptyState, inputClass, PageHeader, rowClass, Segmented, Skeleton, tableClass, tdClass, thClass } from '../components/ui'
import { cn, formatDuration, niceTicks, successRate, useRowNavigation } from '../lib'

const WINDOWS: { value: InsightsWindow; label: string }[] = [
  { value: '1h', label: '1 hour' },
  { value: '24h', label: '24 hours' },
  { value: '7d', label: '7 days' },
]

const OUTCOMES = [
  { key: 'completed', label: 'Completed', color: '#10b981' },
  { key: 'failed', label: 'Failed', color: '#f43f5e' },
  { key: 'timedOut', label: 'Timed out', color: '#d946ef' },
  { key: 'cancelled', label: 'Cancelled', color: '#a1a1aa' },
] as const

const LINES = [
  { key: 'p50Millis', label: 'p50', color: '#38bdf8' },
  { key: 'p95Millis', label: 'p95', color: '#6366f1' },
] as const

const finishedIn = (o: Outcomes) => o.completed + o.failed + o.timedOut + o.cancelled

const TIME = {
  '1h': new Intl.DateTimeFormat('en', { hour: '2-digit', minute: '2-digit' }),
  '24h': new Intl.DateTimeFormat('en', { hour: '2-digit', minute: '2-digit' }),
  '7d': new Intl.DateTimeFormat('en', { weekday: 'short', hour: '2-digit' }),
}

export function Insights() {
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const range = (WINDOWS.find((w) => w.value === params.get('window'))?.value ?? '24h') as InsightsWindow
  const workflow = params.get('workflow') ?? undefined
  const insights = useInsights(range, workflow)
  const workflows = useWorkflows()
  const names = [...new Set(workflows.data?.map((definition) => definition.name))]
  const update = (key: string, value?: string) => {
    const next = new URLSearchParams(params)
    if (value) next.set(key, value)
    else next.delete(key)
    setParams(next, { replace: true })
  }

  const data = insights.data
  const total = data?.total
  const rate = total && successRate(total)
  const formatTime = (iso: string) => TIME[range].format(new Date(iso))
  const rows = data?.workflows ?? []
  const active = useRowNavigation(rows.length, (index) => navigate(`/executions?workflow=${encodeURIComponent(rows[index].group)}`))

  return (
    <>
      <PageHeader
        title="Insights"
        description="Throughput, outcomes and end-to-end duration of finished executions."
        actions={
          <>
            <select aria-label="Workflow" value={workflow ?? ''} onChange={(event) => update('workflow', event.target.value || undefined)} className={cn(inputClass, 'h-8 w-48 text-xs')}>
              <option value="">All workflows</option>
              {names.map((name) => (
                <option key={name} value={name}>
                  {name}
                </option>
              ))}
            </select>
            <Segmented label="Time window" value={range} options={WINDOWS} onChange={(value) => update('window', value === '24h' ? undefined : value)} />
          </>
        }
      />

      <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-4">
        <Kpi label="Finished" value={total && finishedIn(total).toLocaleString()} hint={`In the last ${WINDOWS.find((w) => w.value === range)!.label}`} />
        <Kpi
          label="Success rate"
          value={total && (rate === undefined ? '—' : `${rate.toFixed(1)}%`)}
          hint="Completed ÷ (completed + failed + timed out)"
          accent={rate === undefined ? undefined : rate >= 90 ? 'text-emerald-500' : rate >= 60 ? 'text-amber-500' : 'text-rose-500'}
        />
        <Kpi label="Median duration" value={total && (total.p50Millis === null ? '—' : formatDuration(total.p50Millis))} hint="Submit to finish, p50" />
        <Kpi label="p95 duration" value={total && (total.p95Millis === null ? '—' : formatDuration(total.p95Millis))} hint="Submit to finish, p95" />
      </div>

      <div className="mt-4 grid gap-4 xl:grid-cols-2">
        <Card title="Outcomes" description={data ? `Per ${formatDuration(data.bucketSeconds * 1000)}` : undefined} actions={<Legend items={OUTCOMES} />} bodyClassName="px-3 py-4">
          {!data ? (
            <Skeleton className="mx-2 h-[220px]" />
          ) : (
            <Chart
              buckets={data.buckets}
              ticks={niceTicks(Math.max(...data.buckets.map(finishedIn)), 4, true)}
              formatTick={String}
              formatTime={formatTime}
              label={`Finished executions per bucket: ${finishedIn(data.total)} in total`}
              tooltip={(bucket) => (
                <TooltipRows title={formatTime(bucket.group)} rows={OUTCOMES.map((o) => [o.label, o.color, String(bucket[o.key])])} />
              )}
            >
              {(x, band, y) =>
                data.buckets.map((bucket, i) => {
                  let top = 0
                  const width = Math.max(2, band * 0.64)
                  return (
                    <g key={bucket.group}>
                      {OUTCOMES.map((o) => {
                        const value = bucket[o.key]
                        if (value === 0) return null
                        const y0 = y(top)
                        top += value
                        return <rect key={o.key} x={x(i) + (band - width) / 2} width={width} y={y(top)} height={Math.max(1, y0 - y(top))} rx={2} fill={o.color} className="transition-all duration-500" />
                      })}
                    </g>
                  )
                })
              }
            </Chart>
          )}
        </Card>

        <Card title="End-to-end duration" description="Percentiles of executions finishing in each bucket" actions={<Legend items={LINES} />} bodyClassName="px-3 py-4">
          {!data ? (
            <Skeleton className="mx-2 h-[220px]" />
          ) : (
            <Chart
              buckets={data.buckets}
              ticks={niceTicks(Math.max(0, ...data.buckets.map((b) => b.p95Millis ?? 0)))}
              formatTick={(ms) => (ms === 0 ? '0' : formatDuration(ms))}
              formatTime={formatTime}
              label="Duration percentiles per bucket"
              tooltip={(bucket) => (
                <TooltipRows
                  title={formatTime(bucket.group)}
                  rows={LINES.map((line) => [line.label, line.color, bucket[line.key] === null ? '—' : formatDuration(bucket[line.key]!)])}
                />
              )}
            >
              {(x, band, y) =>
                LINES.map((line) => {
                  const points = data.buckets.map((bucket, i) => (bucket[line.key] === null ? null : ([x(i) + band / 2, y(bucket[line.key]!)] as const)))
                  // A bucket with no finishes breaks the line instead of drawing it to zero.
                  const path = points.map((p, i) => (p ? `${i > 0 && points[i - 1] ? 'L' : 'M'}${p[0]},${p[1]}` : '')).join('')
                  return (
                    <g key={line.key}>
                      <path d={path} fill="none" stroke={line.color} strokeWidth={2} strokeLinejoin="round" strokeLinecap="round" />
                      {points.map((p, i) => p && <circle key={i} cx={p[0]} cy={p[1]} r={2.5} fill={line.color} />)}
                    </g>
                  )
                })
              }
            </Chart>
          )}
        </Card>
      </div>

      <Card className="mt-4" title="By workflow" description="Busiest first · j/k to move, Enter to open its executions">
        {rows.length === 0 ? (
          data ? (
            <EmptyState icon={ChartLine} title="Nothing finished in this window" description="Run a workflow or pick a longer window." />
          ) : (
            <div className="space-y-2 p-5">{[0, 1, 2].map((i) => <Skeleton key={i} className="h-8" />)}</div>
          )
        ) : (
          <div className="overflow-x-auto">
            <table className={tableClass}>
              <thead>
                <tr>
                  <th className={thClass}>Workflow</th>
                  <th className={cn(thClass, 'text-right')}>Finished</th>
                  <th className={thClass}>Success rate</th>
                  <th className={cn(thClass, 'text-right')}>Failed</th>
                  <th className={cn(thClass, 'text-right')}>Timed out</th>
                  <th className={cn(thClass, 'text-right')}>Cancelled</th>
                  <th className={cn(thClass, 'text-right')}>p50</th>
                  <th className={cn(thClass, 'text-right')}>p95</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((row, index) => {
                  const rowRate = successRate(row)
                  return (
                    <tr
                      key={row.group}
                      data-active={index === active}
                      onClick={() => navigate(`/executions?workflow=${encodeURIComponent(row.group)}`)}
                      className={cn(rowClass, 'cursor-pointer')}
                    >
                      <td className={cn(tdClass, 'font-medium')}>{row.group}</td>
                      <td className={cn(tdClass, 'text-right tabular-nums')}>{finishedIn(row).toLocaleString()}</td>
                      <td className={tdClass}>
                        <div className="flex items-center gap-2">
                          <div className="h-1.5 w-24 overflow-hidden rounded-full bg-zinc-200 dark:bg-zinc-800">
                            <div
                              className={cn('h-full rounded-full', rowRate === undefined ? '' : rowRate >= 90 ? 'bg-emerald-500' : rowRate >= 60 ? 'bg-amber-500' : 'bg-rose-500')}
                              style={{ width: `${rowRate ?? 0}%` }}
                            />
                          </div>
                          <span className="text-xs tabular-nums">{rowRate === undefined ? '—' : `${rowRate.toFixed(1)}%`}</span>
                        </div>
                      </td>
                      <td className={cn(tdClass, 'text-right text-xs tabular-nums', row.failed && 'text-rose-600 dark:text-rose-400')}>{row.failed}</td>
                      <td className={cn(tdClass, 'text-right text-xs tabular-nums', row.timedOut && 'text-fuchsia-600 dark:text-fuchsia-400')}>{row.timedOut}</td>
                      <td className={cn(tdClass, 'text-right text-xs text-zinc-500 tabular-nums')}>{row.cancelled}</td>
                      <td className={cn(tdClass, 'text-right text-xs tabular-nums')}>{row.p50Millis === null ? '—' : formatDuration(row.p50Millis)}</td>
                      <td className={cn(tdClass, 'text-right text-xs tabular-nums')}>{row.p95Millis === null ? '—' : formatDuration(row.p95Millis)}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      </Card>
    </>
  )
}

function Kpi({ label, value, hint, accent }: { label: string; value?: string; hint: string; accent?: string }) {
  return (
    <Card bodyClassName="px-5 py-4">
      <p className="text-xs font-medium text-zinc-500">{label}</p>
      {value === undefined ? <Skeleton className="mt-2 h-8 w-20" /> : <p className={cn('mt-1.5 text-3xl font-semibold tracking-tight tabular-nums', accent)}>{value}</p>}
      <p className="mt-1 text-xs text-zinc-500">{hint}</p>
    </Card>
  )
}

function Legend({ items }: { items: readonly { label: string; color: string }[] }) {
  return (
    <ul className="flex flex-wrap gap-3">
      {items.map((item) => (
        <li key={item.label} className="flex items-center gap-1.5 text-[11px] text-zinc-500">
          <span className="size-2 rounded-full" style={{ background: item.color }} />
          {item.label}
        </li>
      ))}
    </ul>
  )
}

function TooltipRows({ title, rows }: { title: string; rows: [string, string, string][] }) {
  return (
    <>
      <p className="mb-1 font-medium text-zinc-900 dark:text-zinc-100">{title}</p>
      {rows.map(([label, color, value]) => (
        <p key={label} className="flex items-center gap-2">
          <span className="size-2 rounded-full" style={{ background: color }} />
          <span className="flex-1 text-zinc-500">{label}</span>
          <span className="font-medium tabular-nums">{value}</span>
        </p>
      ))}
    </>
  )
}

const HEIGHT = 220
const PAD = { top: 10, right: 8, bottom: 24, left: 48 }

/** Measured-width SVG with a y grid, sparse time labels and a hover band with tooltip; `children` draws the series. */
function Chart({
  buckets,
  ticks,
  formatTick,
  formatTime,
  label,
  tooltip,
  children,
}: {
  buckets: Outcomes[]
  ticks: number[]
  formatTick: (value: number) => string
  formatTime: (iso: string) => string
  label: string
  tooltip: (bucket: Outcomes) => ReactNode
  children: (x: (index: number) => number, band: number, y: (value: number) => number) => ReactNode
}) {
  const ref = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(0)
  const [hover, setHover] = useState<number>()
  useLayoutEffect(() => {
    const observer = new ResizeObserver(([entry]) => setWidth(entry.contentRect.width))
    observer.observe(ref.current!)
    return () => observer.disconnect()
  }, [])

  const innerWidth = Math.max(0, width - PAD.left - PAD.right)
  const innerHeight = HEIGHT - PAD.top - PAD.bottom
  const band = buckets.length ? innerWidth / buckets.length : 0
  const max = ticks[ticks.length - 1] || 1
  const x = (index: number) => PAD.left + index * band
  const y = (value: number) => PAD.top + innerHeight - (value / max) * innerHeight
  const labelEvery = Math.max(1, Math.ceil(buckets.length / Math.max(1, Math.floor(innerWidth / 64))))

  return (
    <div ref={ref} className="relative" style={{ height: HEIGHT }} onMouseLeave={() => setHover(undefined)}>
      {width > 0 && (
        <svg width={width} height={HEIGHT} role="img" aria-label={label} className="block overflow-visible">
          {ticks.map((tick) => (
            <g key={tick}>
              <line x1={PAD.left} x2={width - PAD.right} y1={y(tick)} y2={y(tick)} className="stroke-zinc-200 dark:stroke-zinc-800" strokeDasharray={tick === 0 ? undefined : '3 3'} />
              <text x={PAD.left - 8} y={y(tick)} dy="0.32em" textAnchor="end" className="fill-zinc-400 text-[10px] tabular-nums">
                {formatTick(tick)}
              </text>
            </g>
          ))}
          {hover !== undefined && <rect x={x(hover)} y={PAD.top} width={band} height={innerHeight} rx={4} className="fill-zinc-500/10" />}
          {children(x, band, y)}
          {buckets.map(
            (bucket, i) =>
              i % labelEvery === 0 && (
                <text key={bucket.group} x={x(i) + band / 2} y={HEIGHT - 6} textAnchor="middle" className="fill-zinc-400 text-[10px]">
                  {formatTime(bucket.group)}
                </text>
              ),
          )}
          {buckets.map((bucket, i) => (
            <rect key={bucket.group} x={x(i)} y={PAD.top} width={band} height={innerHeight} fill="transparent" onMouseEnter={() => setHover(i)} />
          ))}
        </svg>
      )}
      {hover !== undefined && (
        <div
          className="animate-fade-in pointer-events-none absolute top-0 z-10 w-40 rounded-lg border border-zinc-200 bg-white/95 p-2.5 text-[11px] shadow-lg backdrop-blur dark:border-zinc-700 dark:bg-zinc-900/95"
          style={{ left: Math.min(Math.max(x(hover) + band / 2 - 80, 0), width - 160) }}
        >
          {tooltip(buckets[hover])}
        </div>
      )}
    </div>
  )
}
