import { ArrowRight, Inbox, ListChecks, Rocket, Upload } from 'lucide-react'
import { Link, useNavigate } from 'react-router-dom'
import { useExecutions, useFailedTasks, usePermissions, useStats, WORKFLOW_STATUSES } from '../api'
import { ExecutionTable } from './Executions'
import { cn, useNow, TONES, WORKFLOW_STATUS } from '../lib'
import { Button, Card, EmptyState, IdChip, PageHeader, RelativeTime, Skeleton, TaskStatusBadge } from '../components/ui'

export function Overview() {
  const navigate = useNavigate()
  const now = useNow()
  const stats = useStats()
  const recent = useExecutions({ limit: 8, offset: 0 })
  const failed = useFailedTasks({ limit: 5, offset: 0 })
  const { canPublish, canOperate } = usePermissions()

  const total = WORKFLOW_STATUSES.reduce((sum, status) => sum + (stats.data?.[status] ?? 0), 0)
  const finished = (stats.data?.COMPLETED ?? 0) + (stats.data?.FAILED ?? 0) + (stats.data?.TIMED_OUT ?? 0)
  const successRate = finished === 0 ? undefined : ((stats.data?.COMPLETED ?? 0) / finished) * 100

  return (
    <>
      <PageHeader
        title="Overview"
        description="Live state of every workflow execution in the control plane."
        actions={
          <>
            {canPublish && (
              <Button icon={Upload} onClick={() => navigate('/workflows?publish=1')}>
                Publish
              </Button>
            )}
            {canOperate && (
              <Button variant="primary" icon={Rocket} onClick={() => navigate('/workflows')}>
                Run workflow
              </Button>
            )}
          </>
        }
      />

      <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-4">
        <Metric label="Total executions" value={stats.data ? total.toLocaleString() : undefined} hint="All time" />
        <Metric
          label="Success rate"
          value={stats.data ? (successRate === undefined ? '—' : `${successRate.toFixed(1)}%`) : undefined}
          hint="Completed ÷ (completed + failed + timed out)"
          accent={successRate === undefined ? undefined : successRate >= 90 ? 'text-emerald-500' : successRate >= 60 ? 'text-amber-500' : 'text-rose-500'}
        />
        <Metric label="In flight" value={stats.data ? String((stats.data.RUNNING ?? 0) + (stats.data.CANCELLING ?? 0)) : undefined} hint="Running or cancelling" live />
        <Metric label="Needs attention" value={stats.data ? String((stats.data.FAILED ?? 0) + (stats.data.TIMED_OUT ?? 0)) : undefined} hint="Failed or timed out" />
      </div>

      <Card className="mt-4" bodyClassName="px-5 py-4">
        <div className="mb-3 flex items-center justify-between text-xs text-zinc-500">
          <span className="font-medium text-zinc-700 dark:text-zinc-300">Status distribution</span>
          <span className="tabular-nums">{total} executions</span>
        </div>
        <div className="flex h-2.5 overflow-hidden rounded-full bg-zinc-100 dark:bg-zinc-800">
          {WORKFLOW_STATUSES.map((status) => {
            const count = stats.data?.[status] ?? 0
            return count === 0 ? null : (
              <div
                key={status}
                title={`${WORKFLOW_STATUS[status].label}: ${count}`}
                className={cn('transition-all duration-700', TONES[WORKFLOW_STATUS[status].tone].bar)}
                style={{ width: `${(count / total) * 100}%` }}
              />
            )
          })}
        </div>
        <div className="mt-3 flex flex-wrap gap-x-5 gap-y-2">
          {WORKFLOW_STATUSES.map((status) => (
            <Link key={status} to={`/executions?status=${status}`} className="flex items-center gap-2 text-xs text-zinc-600 hover:text-zinc-900 dark:text-zinc-400 dark:hover:text-zinc-100">
              <span className={cn('size-2 rounded-full', TONES[WORKFLOW_STATUS[status].tone].dot)} />
              {WORKFLOW_STATUS[status].label}
              <span className="font-medium text-zinc-900 tabular-nums dark:text-zinc-100">{stats.data?.[status] ?? 0}</span>
            </Link>
          ))}
        </div>
      </Card>

      <div className="mt-4 grid gap-4 xl:grid-cols-3">
        <Card
          className="xl:col-span-2"
          title="Recent executions"
          description="Refreshes every 2 seconds"
          actions={
            <Link to="/executions" className="flex items-center gap-1 text-xs font-medium text-indigo-600 hover:text-indigo-500 dark:text-indigo-400">
              View all <ArrowRight className="size-3.5" />
            </Link>
          }
        >
          {recent.data?.length === 0 ? (
            <EmptyState
              icon={ListChecks}
              title="No executions yet"
              description="Publish a workflow definition, then run it to see it here."
              action={canOperate && <Button variant="primary" icon={Rocket} onClick={() => navigate('/workflows')}>Run a workflow</Button>}
            />
          ) : (
            <ExecutionTable executions={recent.data} now={now} compact />
          )}
        </Card>

        <Card
          title="Needs attention"
          description="Most recent failed or timed-out tasks"
          actions={
            <Link to="/failed" className="flex items-center gap-1 text-xs font-medium text-indigo-600 hover:text-indigo-500 dark:text-indigo-400">
              Inspect <ArrowRight className="size-3.5" />
            </Link>
          }
        >
          {!failed.data ? (
            <div className="space-y-3 p-5">{[0, 1, 2].map((i) => <Skeleton key={i} className="h-12" />)}</div>
          ) : failed.data.length === 0 ? (
            <EmptyState icon={Inbox} title="All clear" description="No task has exhausted its retries." />
          ) : (
            <ul className="divide-y divide-zinc-100 dark:divide-zinc-800/60">
              {failed.data.map((task) => (
                <li key={task.taskExecutionId}>
                  <Link to={`/executions/${task.executionId}?task=${encodeURIComponent(task.taskKey)}`} className="block px-5 py-3 transition hover:bg-zinc-50 dark:hover:bg-zinc-800/30">
                    <div className="flex items-center justify-between gap-2">
                      <span className="truncate text-sm font-medium">
                        {task.workflowName} <span className="font-mono text-zinc-500">/ {task.taskKey}</span>
                      </span>
                      <TaskStatusBadge status={task.status} size="sm" />
                    </div>
                    <p className="mt-1 truncate font-mono text-xs text-rose-600 dark:text-rose-400">{task.lastError ?? 'No error message'}</p>
                    <div className="mt-1 flex items-center gap-2 text-[11px] text-zinc-500">
                      <RelativeTime value={task.failedAt} now={now} />· {task.attemptCount} attempt{task.attemptCount === 1 ? '' : 's'} ·
                      <IdChip id={task.executionId} />
                    </div>
                  </Link>
                </li>
              ))}
            </ul>
          )}
        </Card>
      </div>
    </>
  )
}

function Metric({ label, value, hint, accent, live }: { label: string; value?: string; hint: string; accent?: string; live?: boolean }) {
  return (
    <Card bodyClassName="px-5 py-4">
      <div className="flex items-center justify-between">
        <p className="text-xs font-medium text-zinc-500">{label}</p>
        {live && (
          <span className="relative flex size-2">
            <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-blue-400 opacity-60" />
            <span className="relative inline-flex size-2 rounded-full bg-blue-500" />
          </span>
        )}
      </div>
      {value === undefined ? <Skeleton className="mt-2 h-8 w-20" /> : <p className={cn('mt-1.5 text-3xl font-semibold tracking-tight tabular-nums', accent)}>{value}</p>}
      <p className="mt-1 text-xs text-zinc-500">{hint}</p>
    </Card>
  )
}
