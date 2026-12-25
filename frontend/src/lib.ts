import {
  Ban,
  CircleCheck,
  CircleDashed,
  CircleDot,
  CirclePause,
  CircleX,
  Clock,
  Hourglass,
  LoaderCircle,
  OctagonX,
  Send,
  SkipForward,
  Timer,
  type LucideIcon,
} from 'lucide-react'
import { clsx } from 'clsx'
import { createContext, useContext, useEffect, useState } from 'react'
import type { TaskStatus, WorkflowStatus } from './api'

export const cn = clsx

export type Theme = 'dark' | 'light'

export const ThemeContext = createContext<{ theme: Theme; toggle: () => void }>({ theme: 'dark', toggle: () => {} })

export const useTheme = () => useContext(ThemeContext)

/** Re-renders on an interval so relative times and countdowns stay current. */
export function useNow(intervalMs = 1000) {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), intervalMs)
    return () => clearInterval(timer)
  }, [intervalMs])
  return now
}

export type Tone = 'slate' | 'sky' | 'indigo' | 'blue' | 'amber' | 'orange' | 'emerald' | 'rose' | 'fuchsia' | 'zinc'

/** Full class strings per tone so Tailwind can see them at build time. */
export const TONES: Record<Tone, { badge: string; dot: string; border: string; bar: string; text: string }> = {
  slate: {
    badge: 'bg-slate-500/10 text-slate-600 ring-slate-500/25 dark:text-slate-300',
    dot: 'bg-slate-400',
    border: 'border-slate-400/50',
    bar: 'bg-slate-400',
    text: 'text-slate-500 dark:text-slate-400',
  },
  sky: {
    badge: 'bg-sky-500/10 text-sky-700 ring-sky-500/25 dark:text-sky-300',
    dot: 'bg-sky-500',
    border: 'border-sky-500/60',
    bar: 'bg-sky-500',
    text: 'text-sky-600 dark:text-sky-400',
  },
  indigo: {
    badge: 'bg-indigo-500/10 text-indigo-700 ring-indigo-500/25 dark:text-indigo-300',
    dot: 'bg-indigo-500',
    border: 'border-indigo-500/60',
    bar: 'bg-indigo-500',
    text: 'text-indigo-600 dark:text-indigo-400',
  },
  blue: {
    badge: 'bg-blue-500/10 text-blue-700 ring-blue-500/25 dark:text-blue-300',
    dot: 'bg-blue-500',
    border: 'border-blue-500/70',
    bar: 'bg-blue-500',
    text: 'text-blue-600 dark:text-blue-400',
  },
  amber: {
    badge: 'bg-amber-500/10 text-amber-700 ring-amber-500/25 dark:text-amber-300',
    dot: 'bg-amber-500',
    border: 'border-amber-500/70',
    bar: 'bg-amber-500',
    text: 'text-amber-600 dark:text-amber-400',
  },
  orange: {
    badge: 'bg-orange-500/10 text-orange-700 ring-orange-500/25 dark:text-orange-300',
    dot: 'bg-orange-500',
    border: 'border-orange-500/70',
    bar: 'bg-orange-500',
    text: 'text-orange-600 dark:text-orange-400',
  },
  emerald: {
    badge: 'bg-emerald-500/10 text-emerald-700 ring-emerald-500/25 dark:text-emerald-300',
    dot: 'bg-emerald-500',
    border: 'border-emerald-500/60',
    bar: 'bg-emerald-500',
    text: 'text-emerald-600 dark:text-emerald-400',
  },
  rose: {
    badge: 'bg-rose-500/10 text-rose-700 ring-rose-500/25 dark:text-rose-300',
    dot: 'bg-rose-500',
    border: 'border-rose-500/70',
    bar: 'bg-rose-500',
    text: 'text-rose-600 dark:text-rose-400',
  },
  fuchsia: {
    badge: 'bg-fuchsia-500/10 text-fuchsia-700 ring-fuchsia-500/25 dark:text-fuchsia-300',
    dot: 'bg-fuchsia-500',
    border: 'border-fuchsia-500/70',
    bar: 'bg-fuchsia-500',
    text: 'text-fuchsia-600 dark:text-fuchsia-400',
  },
  zinc: {
    badge: 'bg-zinc-500/10 text-zinc-600 ring-zinc-500/25 dark:text-zinc-400',
    dot: 'bg-zinc-400',
    border: 'border-zinc-400/50',
    bar: 'bg-zinc-400',
    text: 'text-zinc-500',
  },
}

export type StatusMeta = { label: string; tone: Tone; icon: LucideIcon; live?: boolean; description: string }

export const TASK_STATUS: Record<TaskStatus, StatusMeta> = {
  PENDING: { label: 'Pending', tone: 'slate', icon: Clock, description: 'Waiting for dependencies' },
  READY: { label: 'Ready', tone: 'sky', icon: CircleDot, description: 'Dependencies met; waiting for a worker' },
  DISPATCHED: { label: 'Dispatched', tone: 'indigo', icon: Send, live: true, description: 'Handed to a worker; not yet claimed' },
  RUNNING: { label: 'Running', tone: 'blue', icon: LoaderCircle, live: true, description: 'Claimed under a lease' },
  RETRY_WAIT: { label: 'Retry wait', tone: 'amber', icon: Hourglass, live: true, description: 'Backing off before the next attempt' },
  CANCEL_REQUESTED: { label: 'Cancelling', tone: 'orange', icon: CirclePause, live: true, description: 'Worker asked to stop' },
  SUCCEEDED: { label: 'Succeeded', tone: 'emerald', icon: CircleCheck, description: 'Completed with output' },
  FAILED: { label: 'Failed', tone: 'rose', icon: CircleX, description: 'Permanent failure or attempts exhausted' },
  TIMED_OUT: { label: 'Timed out', tone: 'fuchsia', icon: Timer, description: 'Attempt exceeded its deadline' },
  CANCELLED: { label: 'Cancelled', tone: 'zinc', icon: Ban, description: 'Stopped by cancellation or timeout' },
  SKIPPED: { label: 'Skipped', tone: 'zinc', icon: SkipForward, description: 'Never ran because an upstream task failed' },
}

export const WORKFLOW_STATUS: Record<WorkflowStatus, StatusMeta> = {
  RUNNING: { label: 'Running', tone: 'blue', icon: LoaderCircle, live: true, description: 'Tasks are in progress' },
  COMPLETED: { label: 'Completed', tone: 'emerald', icon: CircleCheck, description: 'Every task succeeded' },
  FAILED: { label: 'Failed', tone: 'rose', icon: CircleX, description: 'A task failed; downstream work was skipped' },
  TIMED_OUT: { label: 'Timed out', tone: 'fuchsia', icon: Timer, description: 'Workflow deadline passed' },
  CANCELLING: { label: 'Cancelling', tone: 'orange', icon: CircleDashed, live: true, description: 'Waiting for running tasks to stop' },
  CANCELLED: { label: 'Cancelled', tone: 'zinc', icon: OctagonX, description: 'Cancelled by an operator' },
}

const relative = new Intl.RelativeTimeFormat('en', { numeric: 'auto' })
const absolute = new Intl.DateTimeFormat('en', { dateStyle: 'medium', timeStyle: 'medium' })

export function formatRelative(iso: string, now: number): string {
  const seconds = Math.round((new Date(iso).getTime() - now) / 1000)
  const abs = Math.abs(seconds)
  if (abs < 5) return 'just now'
  if (abs < 60) return relative.format(seconds, 'second')
  if (abs < 3600) return relative.format(Math.round(seconds / 60), 'minute')
  if (abs < 86400) return relative.format(Math.round(seconds / 3600), 'hour')
  return relative.format(Math.round(seconds / 86400), 'day')
}

export const formatAbsolute = (iso: string) => absolute.format(new Date(iso))

export function formatDuration(ms: number): string {
  if (ms < 0) ms = 0
  if (ms < 1000) return `${Math.round(ms)}ms`
  const seconds = ms / 1000
  if (seconds < 60) return `${seconds < 10 ? seconds.toFixed(1) : Math.round(seconds)}s`
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) return `${minutes}m ${Math.round(seconds % 60)}s`
  const hours = Math.floor(minutes / 60)
  return `${hours}h ${minutes % 60}m`
}

export const shortId = (id: string) => id.slice(0, 8)

export const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/**
 * Left-to-right layered layout: a task's column is its longest dependency path from a root, and tasks within a
 * column are ordered by the average row of their dependencies to reduce edge crossings.
 */
export function layoutDag(tasks: { key: string; dependsOn: string[] }[]) {
  const byKey = new Map(tasks.map((task) => [task.key, task]))
  const depth = new Map<string, number>()
  const depthOf = (key: string, visiting: Set<string>): number => {
    const known = depth.get(key)
    if (known !== undefined) return known
    if (visiting.has(key)) return 0
    visiting.add(key)
    const deps = byKey.get(key)?.dependsOn.filter((dep) => byKey.has(dep)) ?? []
    const value = deps.length === 0 ? 0 : 1 + Math.max(...deps.map((dep) => depthOf(dep, visiting)))
    depth.set(key, value)
    return value
  }
  tasks.forEach((task) => depthOf(task.key, new Set()))

  const columns: string[][] = []
  for (const task of tasks) (columns[depth.get(task.key)!] ??= []).push(task.key)

  const row = new Map<string, number>()
  columns.forEach((column, index) => {
    const weight = (key: string) => {
      const deps = byKey.get(key)!.dependsOn.filter((dep) => row.has(dep))
      return index === 0 || deps.length === 0 ? 0 : deps.reduce((sum, dep) => sum + row.get(dep)!, 0) / deps.length
    }
    column.sort((a, b) => weight(a) - weight(b) || a.localeCompare(b))
    column.forEach((key, position) => row.set(key, position - (column.length - 1) / 2))
  })

  return new Map(tasks.map((task) => [task.key, { x: depth.get(task.key)! * 290, y: row.get(task.key)! * 118 }]))
}
