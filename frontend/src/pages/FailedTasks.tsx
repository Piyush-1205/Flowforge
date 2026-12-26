import { ArrowUpRight, Inbox, RotateCcw } from 'lucide-react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { toast } from 'sonner'
import { ApiError, useFailedTasks, usePermissions, useRetryExecution, useWorkflows } from '../api'
import { cn, useNow, useRowNavigation } from '../lib'
import { Button, Card, EmptyState, IdChip, inputClass, PageHeader, Pagination, RelativeTime, rowClass, Skeleton, tableClass, TaskStatusBadge, tdClass, thClass } from '../components/ui'

const PAGE_SIZE = 25

export function FailedTasks() {
  const now = useNow()
  const navigate = useNavigate()
  const [params, setParams] = useSearchParams()
  const workflowName = params.get('workflow') ?? undefined
  const offset = Math.max(0, Number(params.get('offset')) || 0)
  const failed = useFailedTasks({ workflowName, limit: PAGE_SIZE, offset })
  const active = useRowNavigation(failed.data?.length ?? 0, (index) => {
    const task = failed.data![index]
    navigate(`/executions/${task.executionId}?task=${encodeURIComponent(task.taskKey)}`)
  })
  const workflows = useWorkflows()
  const retry = useRetryExecution()
  const { canOperate } = usePermissions()
  const names = [...new Set(workflows.data?.map((definition) => definition.name))]

  const setFilter = (workflow?: string, nextOffset = 0) => {
    const next = new URLSearchParams()
    if (workflow) next.set('workflow', workflow)
    if (nextOffset) next.set('offset', String(nextOffset))
    setParams(next, { replace: true })
  }

  const resume = (executionId: string) =>
    retry.mutate(executionId, {
      onSuccess: () => toast.success('Workflow resumed', { description: 'Its failed tasks will run again.' }),
      onError: (error) =>
        toast.error('Retry not possible', {
          description: error instanceof ApiError && error.status === 409 ? 'Only FAILED executions can be retried; this one is already running again or finished.' : error.message,
        }),
    })

  return (
    <>
      <PageHeader
        title="Failed tasks"
        description="Tasks that failed permanently or exhausted their retries — the dead-letter view. Each row keeps its full attempt history."
      />
      <Card
        title="Dead letters"
        description="Retrying resumes the whole workflow: failed tasks get one more attempt and skipped dependents run when unblocked."
        actions={
          <select value={workflowName ?? ''} onChange={(event) => setFilter(event.target.value || undefined)} className={cn(inputClass, 'h-8 w-48 text-xs')}>
            <option value="">All workflows</option>
            {names.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        }
      >
        {failed.data?.length === 0 && offset === 0 ? (
          <EmptyState icon={Inbox} title="No failed tasks" description="Nothing has exhausted its retries. Failures show up here with their last error." />
        ) : (
          <>
            <div className="overflow-x-auto">
              <table className={tableClass}>
                <thead>
                  <tr>
                    <th className={thClass}>Task</th>
                    <th className={thClass}>Status</th>
                    <th className={thClass}>Attempts</th>
                    <th className={thClass}>Last error</th>
                    <th className={thClass}>Failed</th>
                    <th className={thClass}>Execution</th>
                    <th className={cn(thClass, 'text-right')}>Actions</th>
                  </tr>
                </thead>
                <tbody>
                  {!failed.data
                    ? Array.from({ length: 4 }, (_, i) => (
                        <tr key={i} className={rowClass}>
                          <td className={tdClass} colSpan={7}>
                            <Skeleton className="h-5" />
                          </td>
                        </tr>
                      ))
                    : failed.data.map((task, index) => (
                        <tr key={task.taskExecutionId} data-active={index === active} className={rowClass}>
                          <td className={tdClass}>
                            <p className="font-medium">{task.workflowName}</p>
                            <p className="font-mono text-xs text-zinc-500">
                              {task.taskKey} · {task.handlerType}
                            </p>
                          </td>
                          <td className={tdClass}>
                            <TaskStatusBadge status={task.status} size="sm" />
                          </td>
                          <td className={cn(tdClass, 'text-xs tabular-nums')}>{task.attemptCount}</td>
                          <td className={cn(tdClass, 'max-w-sm')}>
                            <p className="truncate font-mono text-xs text-rose-600 dark:text-rose-400" title={task.lastError ?? undefined}>
                              {task.lastError ?? '—'}
                            </p>
                          </td>
                          <td className={cn(tdClass, 'text-xs text-zinc-500')}>
                            <RelativeTime value={task.failedAt} now={now} />
                          </td>
                          <td className={tdClass}>
                            <IdChip id={task.executionId} />
                          </td>
                          <td className={cn(tdClass, 'text-right')}>
                            <div className="flex justify-end gap-1.5">
                              <Link
                                to={`/executions/${task.executionId}?task=${encodeURIComponent(task.taskKey)}`}
                                className="inline-flex h-8 items-center gap-1 rounded-lg px-2.5 text-xs font-medium text-zinc-600 hover:bg-zinc-100 dark:text-zinc-300 dark:hover:bg-zinc-800"
                              >
                                Inspect <ArrowUpRight className="size-3.5" />
                              </Link>
                              {canOperate && (
                                <Button size="sm" icon={RotateCcw} loading={retry.isPending && retry.variables === task.executionId} onClick={() => resume(task.executionId)}>
                                  Retry
                                </Button>
                              )}
                            </div>
                          </td>
                        </tr>
                      ))}
                </tbody>
              </table>
            </div>
            <Pagination offset={offset} limit={PAGE_SIZE} count={failed.data?.length ?? 0} onChange={(next) => setFilter(workflowName, next)} />
          </>
        )}
      </Card>
    </>
  )
}
