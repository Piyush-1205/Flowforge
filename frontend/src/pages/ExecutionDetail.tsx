import { ArrowLeft, Ban, ChartLine, Hourglass, MousePointerClick, Play, RotateCcw, SearchX, Timer, Waypoints } from 'lucide-react'
import { useState, type ReactNode } from 'react'
import { Link, useParams, useSearchParams } from 'react-router-dom'
import { toast } from 'sonner'
import {
  ApiError,
  isSettled,
  useAttempts,
  useCancelExecution,
  useExecution,
  usePermissions,
  useRetryExecution,
  type TaskAttempt,
  type TaskExecution,
  type TaskStatus,
  type WorkflowExecution,
} from '../api'
import { DagGraph } from '../components/DagGraph'
import { Timeline } from '../components/Timeline'
import { Button, Card, EmptyState, IdChip, JsonView, linkButtonClass, Modal, RelativeTime, rowClass, Skeleton, tableClass, TaskStatusBadge, tdClass, thClass, WorkflowStatusBadge } from '../components/ui'
import { cn, useNow, formatAbsolute, formatDuration, grafanaUrl, layoutDag, LINKS, TASK_STATUS, TONES } from '../lib'
import { RunDialog } from './Workflows'

export function ExecutionDetail() {
  const { id = '' } = useParams()
  const now = useNow()
  const [params, setParams] = useSearchParams()
  const selectedKey = params.get('task') ?? undefined
  const select = (key: string | undefined) => setParams(key ? { task: key } : {}, { replace: true })

  const execution = useExecution(id)
  const settled = execution.data ? isSettled(execution.data) : false
  const attempts = useAttempts(id, !settled)

  if (execution.error instanceof ApiError && execution.error.status === 404) {
    return (
      <Card>
        <EmptyState
          icon={SearchX}
          title="Execution not found"
          description={<span className="font-mono">{id}</span>}
          action={<Link to="/executions" className="text-sm font-medium text-indigo-600 dark:text-indigo-400">Back to executions</Link>}
        />
      </Card>
    )
  }
  if (!execution.data) {
    return (
      <div className="space-y-4">
        <Skeleton className="h-16" />
        <Skeleton className="h-[460px]" />
        <Skeleton className="h-48" />
      </div>
    )
  }

  const data = execution.data
  const selected = data.tasks.find((task) => task.key === selectedKey)
  const layout = layoutDag(data.tasks)
  const taskKeys = data.tasks
    .map((task) => task.key)
    .sort((a, b) => layout.get(a)!.x - layout.get(b)!.x || layout.get(a)!.y - layout.get(b)!.y)

  return (
    <>
      <Header execution={data} now={now} settled={settled} />

      <div className="grid gap-4 xl:grid-cols-[minmax(0,1fr)_380px]">
        <Card title="Workflow graph" description="Click a task to inspect it" bodyClassName="h-[480px]">
          <DagGraph
            tasks={data.tasks}
            selectedKey={selectedKey}
            onSelect={select}
          />
        </Card>
        <Card title={selected ? <span className="font-mono">{selected.key}</span> : 'Task inspector'} bodyClassName="max-h-[480px] overflow-y-auto">
          {selected ? (
            <TaskInspector task={selected} attempts={(attempts.data ?? []).filter((a) => a.taskKey === selected.key)} now={now} />
          ) : (
            <div className="space-y-5 p-5">
              <div className="flex items-center gap-3 rounded-lg border border-dashed border-zinc-300 p-4 text-sm text-zinc-500 dark:border-zinc-700">
                <MousePointerClick className="size-5 shrink-0" />
                Select a task in the graph or timeline to see its attempts, errors and output.
              </div>
              <div>
                <p className="mb-2 text-xs font-medium text-zinc-500">Workflow input</p>
                <JsonView value={data.input} />
              </div>
            </div>
          )}
        </Card>
      </div>

      <Card className="mt-4" title="Attempt timeline" description="Each bar is one attempt; gaps on a row are retry backoff or lease recovery">
        {attempts.data ? (
          <Timeline attempts={attempts.data} taskKeys={taskKeys} now={now} selectedKey={selectedKey} onSelect={select} />
        ) : (
          <div className="p-5">
            <Skeleton className="h-24" />
          </div>
        )}
      </Card>

      <Card className="mt-4" title="Attempt log" description="Append-only history from task_attempts">
        <AttemptTable attempts={attempts.data} now={now} onSelect={select} />
      </Card>
    </>
  )
}

function Header({ execution, now, settled }: { execution: WorkflowExecution; now: number; settled: boolean }) {
  const [confirm, setConfirm] = useState<'cancel' | 'retry'>()
  const [runAgain, setRunAgain] = useState(false)
  const cancel = useCancelExecution()
  const retry = useRetryExecution()
  const { canOperate } = usePermissions()
  const counts = execution.tasks.reduce<Partial<Record<TaskStatus, number>>>((acc, task) => ({ ...acc, [task.status]: (acc[task.status] ?? 0) + 1 }), {})
  const end = settled ? Date.parse(execution.updatedAt) : now
  const timeoutIn = execution.timeoutAt && execution.status === 'RUNNING' ? Date.parse(execution.timeoutAt) - now : undefined

  const onCancel = () =>
    cancel.mutate(
      { id: execution.id, version: execution.version },
      {
        onSuccess: () => toast.success('Cancellation requested', { description: 'Running tasks are asked to stop at their next heartbeat.' }),
        onError: (error) =>
          toast.error(error instanceof ApiError && error.status === 412 ? 'Execution changed while you were looking' : 'Cancel failed', {
            description: error instanceof ApiError && error.status === 412 ? 'The view has been refreshed; review it and try again.' : error.message,
          }),
        onSettled: () => setConfirm(undefined),
      },
    )
  const onRetry = () =>
    retry.mutate(execution.id, {
      onSuccess: () => toast.success('Workflow resumed', { description: 'Failed tasks get one more attempt; skipped tasks will run when unblocked.' }),
      onError: (error) => toast.error('Retry failed', { description: error.message }),
      onSettled: () => setConfirm(undefined),
    })

  return (
    <>
      <Link to="/executions" className="mb-4 inline-flex items-center gap-1.5 text-xs font-medium text-zinc-500 hover:text-zinc-900 dark:hover:text-zinc-100">
        <ArrowLeft className="size-3.5" /> Executions
      </Link>
      <div className="mb-6 flex flex-wrap items-start justify-between gap-4">
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-3">
            <h1 className="text-2xl font-semibold tracking-tight text-zinc-900 dark:text-white">{execution.workflowName}</h1>
            <span className="rounded-md bg-zinc-100 px-2 py-0.5 text-xs font-medium text-zinc-600 dark:bg-zinc-800 dark:text-zinc-400">v{execution.workflowVersion}</span>
            <WorkflowStatusBadge status={execution.status} />
          </div>
          <div className="mt-2 flex flex-wrap items-center gap-x-5 gap-y-1 text-xs text-zinc-500">
            <IdChip id={execution.id} full />
            <span title={formatAbsolute(execution.createdAt)}>
              Started <RelativeTime value={execution.createdAt} now={now} />
            </span>
            <span className="tabular-nums">Duration {formatDuration(end - Date.parse(execution.createdAt))}</span>
            {timeoutIn !== undefined && (
              <span className={cn('flex items-center gap-1 tabular-nums', timeoutIn < 30_000 ? 'text-rose-500' : 'text-zinc-500')}>
                <Timer className="size-3.5" /> Times out in {formatDuration(timeoutIn)}
              </span>
            )}
            <span title="Optimistic-concurrency version, sent as If-Match on cancel">ETag "{execution.version}"</span>
          </div>
          <div className="mt-3 flex flex-wrap gap-1.5">
            {(Object.keys(TASK_STATUS) as TaskStatus[])
              .filter((status) => counts[status])
              .map((status) => (
                <span key={status} className={cn('inline-flex items-center gap-1.5 rounded-md px-2 py-0.5 text-[11px] font-medium ring-1 ring-inset', TONES[TASK_STATUS[status].tone].badge)}>
                  {TASK_STATUS[status].label} <span className="tabular-nums">{counts[status]}</span>
                </span>
              ))}
          </div>
        </div>
        <div className="flex flex-wrap gap-2">
          {execution.traceId && (
            <a href={`${LINKS.jaeger}/trace/${execution.traceId}`} target="_blank" rel="noreferrer" className={linkButtonClass}>
              <Waypoints className="size-4" /> View trace
            </a>
          )}
          <a href={grafanaUrl(Date.parse(execution.createdAt), end)} target="_blank" rel="noreferrer" className={linkButtonClass}>
            <ChartLine className="size-4" /> Metrics
          </a>
          {canOperate && (
            <Button icon={Play} onClick={() => setRunAgain(true)}>
              Run again
            </Button>
          )}
          {canOperate && execution.status === 'RUNNING' && (
            <Button variant="danger" icon={Ban} onClick={() => setConfirm('cancel')}>
              Cancel
            </Button>
          )}
          {canOperate && execution.status === 'FAILED' && (
            <Button variant="primary" icon={RotateCcw} onClick={() => setConfirm('retry')}>
              Retry workflow
            </Button>
          )}
        </div>
      </div>

      {runAgain && (
        <RunDialog
          definition={{ name: execution.workflowName, version: execution.workflowVersion, tasks: execution.tasks }}
          initialInput={execution.input}
          onClose={() => setRunAgain(false)}
        />
      )}
      <Modal
        open={confirm === 'cancel'}
        onClose={() => setConfirm(undefined)}
        title="Cancel this execution?"
        description="Tasks that have not started are cancelled or skipped immediately. Running tasks are asked to stop and the workflow becomes CANCELLED when they finish or their lease expires."
        footer={
          <>
            <Button onClick={() => setConfirm(undefined)}>Keep running</Button>
            <Button variant="danger" icon={Ban} loading={cancel.isPending} onClick={onCancel}>
              Cancel execution
            </Button>
          </>
        }
      >
        <p className="text-sm text-zinc-500">
          The request carries <code className="rounded bg-zinc-100 px-1 font-mono text-xs dark:bg-zinc-800">If-Match: "{execution.version}"</code>, so it is rejected if
          the execution changed after you loaded this page.
        </p>
      </Modal>
      <Modal
        open={confirm === 'retry'}
        onClose={() => setConfirm(undefined)}
        title="Retry this workflow?"
        description="Failed and timed-out tasks return to READY with one extra attempt; skipped tasks run once their dependencies succeed. The workflow timeout restarts."
        footer={
          <>
            <Button onClick={() => setConfirm(undefined)}>Close</Button>
            <Button variant="primary" icon={RotateCcw} loading={retry.isPending} onClick={onRetry}>
              Retry workflow
            </Button>
          </>
        }
      >
        <p className="text-sm text-zinc-500">Handlers run at least once per attempt, so any side effects should be idempotent on the task execution ID.</p>
      </Modal>
    </>
  )
}

function TaskInspector({ task, attempts, now }: { task: TaskExecution; attempts: TaskAttempt[]; now: number }) {
  const meta = TASK_STATUS[task.status]
  return (
    <div className="space-y-5 p-5">
      <div className="flex items-center justify-between">
        <TaskStatusBadge status={task.status} />
        <IdChip id={task.id} />
      </div>
      <p className="text-xs text-zinc-500">{meta.description}</p>
      <dl className="grid grid-cols-2 gap-3 text-xs">
        <Detail label="Handler">
          <span className="font-mono">{task.handlerType}</span>
        </Detail>
        <Detail label="Attempts">
          <span className="tabular-nums">
            {task.attemptCount} / {task.maxAttempts}
          </span>
        </Detail>
        <Detail label="Depends on">
          {task.dependsOn.length === 0 ? <span className="text-zinc-500">— (root)</span> : <span className="font-mono">{task.dependsOn.join(', ')}</span>}
        </Detail>
        {task.status === 'RETRY_WAIT' && task.nextAttemptAt && (
          <Detail label="Next attempt">
            <span className="flex items-center gap-1 text-amber-600 tabular-nums dark:text-amber-400">
              <Hourglass className="size-3" /> in {formatDuration(Date.parse(task.nextAttemptAt) - now)}
            </span>
          </Detail>
        )}
      </dl>

      <div>
        <p className="mb-2 text-xs font-medium text-zinc-500">Attempts</p>
        {attempts.length === 0 ? (
          <p className="text-xs text-zinc-500">Not attempted yet.</p>
        ) : (
          <ol className="space-y-2">
            {attempts.map((attempt) => (
              <li key={attempt.attemptNumber} className="rounded-lg border border-zinc-200 p-3 dark:border-zinc-800">
                <div className="flex items-center justify-between gap-2">
                  <span className="text-xs font-medium">Attempt #{attempt.attemptNumber}</span>
                  <TaskStatusBadge status={attempt.status} size="sm" />
                </div>
                <div className="mt-1.5 flex flex-wrap gap-x-3 text-[11px] text-zinc-500">
                  <span className="tabular-nums">{formatDuration((attempt.finishedAt ? Date.parse(attempt.finishedAt) : now) - Date.parse(attempt.startedAt))}</span>
                  {attempt.workerId && <span className="truncate font-mono">{attempt.workerId}</span>}
                  {attempt.retryable !== null && <span>{attempt.retryable ? 'retryable' : 'permanent'}</span>}
                </div>
                {attempt.errorMessage && <p className="mt-2 rounded bg-rose-500/5 p-2 font-mono text-[11px] break-words text-rose-600 dark:text-rose-400">{attempt.errorMessage}</p>}
              </li>
            ))}
          </ol>
        )}
      </div>

      <div>
        <p className="mb-2 text-xs font-medium text-zinc-500">Output</p>
        {task.output ? <JsonView value={task.output} /> : <p className="text-xs text-zinc-500">No output.</p>}
      </div>
    </div>
  )
}

function Detail({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="rounded-lg bg-zinc-50 px-3 py-2 dark:bg-zinc-950/60">
      <dt className="text-[11px] text-zinc-500">{label}</dt>
      <dd className="mt-0.5 font-medium text-zinc-900 dark:text-zinc-100">{children}</dd>
    </div>
  )
}

function AttemptTable({ attempts, now, onSelect }: { attempts?: TaskAttempt[]; now: number; onSelect: (key: string) => void }) {
  if (attempts?.length === 0) return <p className="px-5 py-10 text-center text-sm text-zinc-500">No attempts yet.</p>
  return (
    <div className="overflow-x-auto">
      <table className={tableClass}>
        <thead>
          <tr>
            <th className={thClass}>Task</th>
            <th className={thClass}>#</th>
            <th className={thClass}>Status</th>
            <th className={thClass}>Worker</th>
            <th className={thClass}>Started</th>
            <th className={thClass}>Duration</th>
            <th className={thClass}>Error</th>
          </tr>
        </thead>
        <tbody>
          {(attempts ?? []).map((attempt) => (
            <tr key={`${attempt.taskKey}-${attempt.attemptNumber}`} className={cn(rowClass, 'cursor-pointer')} onClick={() => onSelect(attempt.taskKey)}>
              <td className={cn(tdClass, 'font-mono text-xs')}>{attempt.taskKey}</td>
              <td className={cn(tdClass, 'text-xs tabular-nums')}>{attempt.attemptNumber}</td>
              <td className={tdClass}>
                <TaskStatusBadge status={attempt.status} size="sm" />
              </td>
              <td className={cn(tdClass, 'max-w-48 truncate font-mono text-xs text-zinc-500')}>{attempt.workerId ?? '—'}</td>
              <td className={cn(tdClass, 'text-xs text-zinc-500')}>
                <RelativeTime value={attempt.startedAt} now={now} />
              </td>
              <td className={cn(tdClass, 'text-xs text-zinc-500 tabular-nums')}>
                {formatDuration((attempt.finishedAt ? Date.parse(attempt.finishedAt) : now) - Date.parse(attempt.startedAt))}
              </td>
              <td className={cn(tdClass, 'max-w-md truncate font-mono text-xs text-rose-600 dark:text-rose-400')} title={attempt.errorMessage ?? undefined}>
                {attempt.errorMessage ?? ''}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}
