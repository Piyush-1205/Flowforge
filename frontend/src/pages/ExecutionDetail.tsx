import { ArrowLeft, Ban, ChartLine, Crosshair, MousePointerClick, Play, RotateCcw, SearchX, Timer, Waypoints, X } from 'lucide-react'
import { useEffect, useEffectEvent, useRef, useState, type ReactNode } from 'react'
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
import {
  Button,
  Card,
  CopyButton,
  EmptyState,
  IdChip,
  JsonView,
  linkButtonClass,
  Modal,
  RelativeTime,
  rowClass,
  Skeleton,
  StatusBadge,
  tableClass,
  TaskStatusBadge,
  tdClass,
  thClass,
  WorkflowStatusBadge,
} from '../components/ui'
import {
  attemptOutcome,
  cn,
  earliestFailure,
  explainTask,
  formatAbsolute,
  formatDuration,
  gapLabel,
  grafanaUrl,
  isFailedAttempt,
  isTyping,
  layoutDag,
  LINKS,
  TASK_STATUS,
  TONES,
  useNow,
  WORKFLOW_STATUS,
  type StatusMeta,
} from '../lib'
import { RunDialog } from './Workflows'

/**
 * The investigation screen. The selected task and attempt live in the URL (`?task=&attempt=`), so the graph,
 * timeline, attempt log and inspector always agree and the exact view can be shared.
 */
export function ExecutionDetail() {
  const { id = '' } = useParams()
  const now = useNow()
  const [params, setParams] = useSearchParams()
  const selectedKey = params.get('task') ?? undefined
  const attemptParam = Number(params.get('attempt')) || undefined
  const select = (key?: string, attempt?: number) =>
    setParams(key ? { task: key, ...(attempt ? { attempt: String(attempt) } : {}) } : {}, { replace: true })

  const execution = useExecution(id)
  const settled = execution.data ? isSettled(execution.data) : false
  const attempts = useAttempts(id, !settled)

  const onEscape = useEffectEvent((event: KeyboardEvent) => {
    if (event.key === 'Escape' && selectedKey && !isTyping(event) && !document.querySelector('[aria-modal="true"],[cmdk-dialog]')) select(undefined)
  })
  useEffect(() => {
    window.addEventListener('keydown', onEscape)
    return () => window.removeEventListener('keydown', onEscape)
  }, [])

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
        <Skeleton className="h-24" />
        <div className="grid gap-4 xl:grid-cols-[minmax(0,1fr)_400px]">
          <Skeleton className="h-[536px]" />
          <Skeleton className="h-[536px]" />
        </div>
      </div>
    )
  }

  const data = execution.data
  const selected = data.tasks.find((task) => task.key === selectedKey)
  const taskAttempts = (attempts.data ?? []).filter((a) => a.taskKey === selectedKey).sort((a, b) => a.attemptNumber - b.attemptNumber)
  const activeAttempt = selected ? (attemptParam ?? taskAttempts.at(-1)?.attemptNumber) : undefined
  const statusOf = new Map(data.tasks.map((task) => [task.key, task.status]))
  const outcome = (attempt: TaskAttempt) => attemptOutcome(attempt, attempts.data ?? [], statusOf.get(attempt.taskKey))
  const layout = layoutDag(data.tasks)
  const taskKeys = data.tasks
    .map((task) => task.key)
    .sort((a, b) => layout.get(a)!.x - layout.get(b)!.x || layout.get(a)!.y - layout.get(b)!.y)

  return (
    <>
      <Header
        execution={data}
        now={now}
        settled={settled}
        freshness={<Freshness execution={data} updatedAt={execution.dataUpdatedAt} fetching={execution.isFetching} failed={execution.isError || attempts.isError} settled={settled} now={now} />}
      />
      <FailureBanner execution={data} attempts={attempts.data} outcome={outcome} onJump={select} />

      <div className="grid gap-4 xl:grid-cols-[minmax(0,1fr)_400px]">
        <Card
          className="xl:col-start-1"
          title="Workflow graph"
          description={selected ? 'Prerequisites and dependents of the selected task stay lit' : 'Select a task to inspect it'}
          bodyClassName="h-[480px] bg-zinc-50/60 dark:bg-zinc-950/40"
        >
          <DagGraph tasks={data.tasks} selectedKey={selectedKey} onSelect={(key) => select(key)} />
        </Card>

        <aside aria-label="Task inspector" className="xl:sticky xl:top-20 xl:col-start-2 xl:row-span-3 xl:row-start-1 xl:self-start">
          <Card
            title={selected ? <span className="font-mono">{selected.key}</span> : 'Task inspector'}
            description={selected ? <span className="font-mono">{selected.handlerType}</span> : 'Nothing selected'}
            actions={
              selected && (
                <button type="button" onClick={() => select(undefined)} aria-label="Close inspector (Esc)" title="Close (Esc)" className="rounded-md p-1.5 text-zinc-500 hover:bg-zinc-100 hover:text-zinc-900 dark:hover:bg-zinc-800 dark:hover:text-zinc-100">
                  <X className="size-4" />
                </button>
              )
            }
            bodyClassName="overflow-y-auto xl:max-h-[calc(100vh-10rem)]"
          >
            {selected ? (
              <TaskInspector
                key={selected.key}
                task={selected}
                tasks={data.tasks}
                attempts={taskAttempts}
                activeAttempt={activeAttempt}
                outcome={outcome}
                now={now}
                onSelect={select}
              />
            ) : (
              <div className="space-y-5 p-5">
                <div className="flex items-center gap-3 rounded-lg border border-dashed border-zinc-300 p-4 text-sm text-zinc-500 dark:border-zinc-700">
                  <MousePointerClick className="size-5 shrink-0" />
                  Select a task in the graph, or an attempt in the timeline or log, to see why it is in its state.
                </div>
                <div>
                  <p className="mb-2 text-xs font-medium text-zinc-500">Workflow input</p>
                  <JsonView value={data.input} />
                </div>
              </div>
            )}
          </Card>
        </aside>

        <Card className="xl:col-start-1" title="Attempt timeline" description="Click a bar to open that attempt. Dashed segments are the wait before the next attempt.">
          {attempts.data ? (
            <Timeline attempts={attempts.data} taskKeys={taskKeys} now={now} selectedKey={selectedKey} selectedAttempt={activeAttempt} outcome={outcome} onSelect={select} />
          ) : (
            <div className="p-5">
              <Skeleton className="h-24" />
            </div>
          )}
        </Card>

        <Card className="xl:col-start-1" title="Attempt log" description="Append-only history from task_attempts">
          <AttemptTable attempts={attempts.data} now={now} selectedKey={selectedKey} selectedAttempt={activeAttempt} outcome={outcome} onSelect={select} />
        </Card>
      </div>
    </>
  )
}

/** Polling made visible: when the data was fetched, and whether it is still current. Never claims to stream. */
function Freshness({
  execution,
  updatedAt,
  fetching,
  failed,
  settled,
  now,
}: {
  execution: WorkflowExecution
  updatedAt: number
  fetching: boolean
  failed: boolean
  settled: boolean
  now: number
}) {
  const age = Math.max(0, now - updatedAt)
  const ago = age < 1500 ? 'just now' : `${formatDuration(age)} ago`
  const [dot, text] = failed
    ? ['bg-rose-500', `Connection lost · showing data from ${ago}`]
    : settled
      ? ['bg-zinc-400', 'Final state · polling stopped']
      : age > 10_000
        ? ['bg-amber-500', `Updates delayed · last update ${ago}`]
        : ['bg-emerald-500', fetching && age > 3000 ? 'Refreshing…' : `Updated ${ago}`]
  return (
    <span className="inline-flex items-center gap-1.5" title="Polls the control plane every second until the run settles">
      <span className={cn('size-1.5 rounded-full', dot)} />
      <span className="tabular-nums">{text}</span>
      <span className="sr-only" aria-live="polite">
        {failed ? 'Connection lost' : `Run ${WORKFLOW_STATUS[execution.status].label.toLowerCase()}`}
      </span>
    </span>
  )
}

/** Puts the earliest recorded failure one click away. Ordered by when attempts ended; it is not a root-cause claim. */
function FailureBanner({
  execution,
  attempts,
  outcome,
  onJump,
}: {
  execution: WorkflowExecution
  attempts?: TaskAttempt[]
  outcome: (attempt: TaskAttempt) => StatusMeta
  onJump: (key: string, attempt: number) => void
}) {
  const first = attempts && earliestFailure(attempts)
  if (!first) {
    if (execution.status !== 'TIMED_OUT' || !execution.timeoutAt) return null
    return (
      <div role="status" className="mb-4 flex items-center gap-3 rounded-xl border border-rose-500/30 bg-rose-500/[0.06] px-4 py-3 text-sm">
        <Timer className="size-4 shrink-0 text-rose-500" />
        <span>
          The workflow deadline passed at <span className="tabular-nums">{formatAbsolute(execution.timeoutAt)}</span> before every task finished. No attempt failed on its own.
        </span>
      </div>
    )
  }
  const failures = attempts.filter(isFailedAttempt).length
  const meta = outcome(first)
  const [tone, title] =
    execution.status === 'FAILED' || execution.status === 'TIMED_OUT'
      ? (['rose', 'Earliest recorded failure'] as const)
      : execution.status === 'COMPLETED'
        ? (['emerald', `Recovered · completed after ${failures} failed attempt${failures === 1 ? '' : 's'}`] as const)
        : (['amber', `${failures} failed attempt${failures === 1 ? '' : 's'} so far`] as const)
  return (
    <div
      role="status"
      className={cn(
        'mb-4 flex flex-wrap items-center gap-x-4 gap-y-2 rounded-xl border px-4 py-3',
        tone === 'rose' && 'border-rose-500/30 bg-rose-500/[0.06]',
        tone === 'amber' && 'border-amber-500/30 bg-amber-500/[0.06]',
        tone === 'emerald' && 'border-emerald-500/30 bg-emerald-500/[0.06]',
      )}
    >
      <meta.icon className={cn('size-5 shrink-0', TONES[tone].text)} />
      <div className="min-w-0 flex-1">
        <p className="text-sm font-medium text-zinc-900 dark:text-zinc-100">
          {title}
          <span className="font-normal text-zinc-500">
            {' · '}
            <span className="font-mono text-zinc-700 dark:text-zinc-300">{first.taskKey}</span> attempt #{first.attemptNumber} · {meta.label} ·{' '}
            <span className="tabular-nums">{formatAbsolute(first.finishedAt ?? first.startedAt)}</span>
          </span>
        </p>
        {first.errorMessage && <p className="mt-0.5 truncate font-mono text-xs text-rose-600 dark:text-rose-400" title={first.errorMessage}>{first.errorMessage}</p>}
      </div>
      <Button size="sm" icon={Crosshair} onClick={() => onJump(first.taskKey, first.attemptNumber)}>
        Jump to attempt
      </Button>
    </div>
  )
}

function Header({ execution, now, settled, freshness }: { execution: WorkflowExecution; now: number; settled: boolean; freshness: ReactNode }) {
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
            {freshness}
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

function TaskInspector({
  task,
  tasks,
  attempts,
  activeAttempt,
  outcome,
  now,
  onSelect,
}: {
  task: TaskExecution
  tasks: TaskExecution[]
  attempts: TaskAttempt[]
  activeAttempt?: number
  outcome: (attempt: TaskAttempt) => StatusMeta
  now: number
  onSelect: (key?: string, attempt?: number) => void
}) {
  const meta = TASK_STATUS[task.status]
  const why = explainTask(task, tasks, attempts, now)
  const status = new Map(tasks.map((t) => [t.key, t.status]))
  const dependents = tasks.filter((t) => t.dependsOn.includes(task.key)).map((t) => t.key)
  const list = useRef<HTMLOListElement>(null)
  // Reveal the selected attempt by scrolling the inspector only; scrollIntoView would also move the page.
  useEffect(() => {
    const item = list.current?.querySelector<HTMLElement>('[data-active="true"]')
    const panel = item?.closest<HTMLElement>('.overflow-y-auto')
    if (!item || !panel) return
    const itemBox = item.getBoundingClientRect()
    const panelBox = panel.getBoundingClientRect()
    if (itemBox.top < panelBox.top) panel.scrollTop -= panelBox.top - itemBox.top + 8
    else if (itemBox.bottom > panelBox.bottom) panel.scrollTop += Math.min(itemBox.bottom - panelBox.bottom + 8, itemBox.top - panelBox.top - 8)
  }, [activeAttempt])

  return (
    <div className="space-y-5 p-5">
      <div className={cn('rounded-lg p-3 ring-1 ring-inset', TONES[meta.tone].badge)}>
        <div className="flex items-center justify-between gap-2">
          <TaskStatusBadge status={task.status} size="sm" />
          <IdChip id={task.id} />
        </div>
        <p className="mt-2 text-sm text-zinc-800 dark:text-zinc-200">{why.summary}</p>
        {why.keys.length > 0 && <TaskChips keys={why.keys} status={status} onSelect={onSelect} className="mt-2" />}
      </div>

      <dl className="grid grid-cols-2 gap-3 text-xs">
        <Detail label="Attempts">
          <span className="tabular-nums">
            {task.attemptCount} of {task.maxAttempts}
          </span>
        </Detail>
        <Detail label="Handler">
          <span className="font-mono">{task.handlerType}</span>
        </Detail>
        <Detail label="Prerequisites" wide>
          {task.dependsOn.length === 0 ? <span className="text-zinc-500">None (root task)</span> : <TaskChips keys={task.dependsOn} status={status} onSelect={onSelect} />}
        </Detail>
        <Detail label="Dependents" wide>
          {dependents.length === 0 ? <span className="text-zinc-500">None (leaf task)</span> : <TaskChips keys={dependents} status={status} onSelect={onSelect} />}
        </Detail>
      </dl>

      <section aria-label="Attempts">
        <p className="mb-2 text-xs font-medium text-zinc-500">Attempts</p>
        {attempts.length === 0 ? (
          <p className="text-xs text-zinc-500">Not attempted yet.</p>
        ) : (
          <ol ref={list} className="space-y-1.5">
            {attempts.map((attempt, index) => {
              const active = attempt.attemptNumber === activeAttempt
              const ran = (attempt.finishedAt ? Date.parse(attempt.finishedAt) : now) - Date.parse(attempt.startedAt)
              const previous = attempts[index - 1]
              return (
                <li key={attempt.attemptNumber}>
                  {previous?.finishedAt && (
                    <p className="mb-1.5 flex items-center gap-2 pl-3 text-[11px] text-zinc-500">
                      <span className="h-3 border-l border-dashed border-zinc-400 dark:border-zinc-600" />
                      {gapLabel(previous)} · <span className="tabular-nums">{formatDuration(Date.parse(attempt.startedAt) - Date.parse(previous.finishedAt))}</span>
                    </p>
                  )}
                  <div
                    data-active={active}
                    className={cn(
                      'rounded-lg border transition-colors',
                      active ? 'border-indigo-500/60 bg-indigo-500/[0.04] shadow-[inset_2px_0_0_#6366f1]' : 'border-zinc-200 dark:border-zinc-800',
                    )}
                  >
                    <button
                      type="button"
                      aria-expanded={active}
                      onClick={() => onSelect(task.key, attempt.attemptNumber)}
                      className="flex w-full items-center justify-between gap-2 px-3 py-2 text-left"
                    >
                      <span className="text-xs font-medium">Attempt #{attempt.attemptNumber}</span>
                      <span className="flex items-center gap-2">
                        <span className="text-[11px] text-zinc-500 tabular-nums">{formatDuration(ran)}</span>
                        <StatusBadge meta={outcome(attempt)} size="sm" />
                      </span>
                    </button>
                    {active ? (
                      <AttemptDetail attempt={attempt} meta={outcome(attempt)} ran={ran} />
                    ) : (
                      attempt.errorMessage && <p className="truncate px-3 pb-2 font-mono text-[11px] text-rose-600 dark:text-rose-400">{attempt.errorMessage}</p>
                    )}
                  </div>
                </li>
              )
            })}
          </ol>
        )}
      </section>

      <div>
        <p className="mb-2 text-xs font-medium text-zinc-500">Output</p>
        {task.output ? <JsonView value={task.output} /> : <p className="text-xs text-zinc-500">No output{task.status === 'SUCCEEDED' ? '.' : ' until the task succeeds.'}</p>}
      </div>
    </div>
  )
}

function AttemptDetail({ attempt, meta, ran }: { attempt: TaskAttempt; meta: StatusMeta; ran: number }) {
  const row = (label: string, value: ReactNode, copy?: string) => (
    <div className="flex items-baseline justify-between gap-3">
      <dt className="shrink-0 text-zinc-500">{label}</dt>
      <dd className="flex min-w-0 items-center gap-1 text-right text-zinc-800 dark:text-zinc-200">
        {value}
        {copy && <CopyButton value={copy} />}
      </dd>
    </div>
  )
  return (
    <div className="space-y-3 border-t border-zinc-200 px-3 py-3 dark:border-zinc-800">
      <p className="text-[11px] text-zinc-500">{meta.description}.</p>
      <dl className="space-y-1.5 text-[11px]">
        {row('Started', <span className="tabular-nums">{formatAbsolute(attempt.startedAt)}</span>, attempt.startedAt)}
        {row('Finished', attempt.finishedAt ? <span className="tabular-nums">{formatAbsolute(attempt.finishedAt)}</span> : <span className="text-blue-600 dark:text-blue-400">Still running</span>, attempt.finishedAt ?? undefined)}
        {row('Duration', <span className="tabular-nums">{formatDuration(ran)}</span>)}
        {row('Worker', attempt.workerId ? <span className="truncate font-mono">{attempt.workerId}</span> : '—', attempt.workerId ?? undefined)}
        {attempt.retryable !== null && row('Error kind', attempt.retryable ? 'Retryable' : 'Not retryable')}
      </dl>
      {attempt.errorMessage && (
        <div className="group relative">
          <CopyButton value={attempt.errorMessage} className="absolute top-1.5 right-1.5 opacity-0 group-hover:opacity-100 focus-visible:opacity-100" />
          <pre className="max-h-48 overflow-auto rounded-md bg-rose-500/[0.06] p-2.5 pr-8 font-mono text-[11px] leading-relaxed break-words whitespace-pre-wrap text-rose-700 dark:text-rose-300">
            {attempt.errorMessage}
          </pre>
        </div>
      )}
    </div>
  )
}

function TaskChips({ keys, status, onSelect, className }: { keys: string[]; status: Map<string, TaskStatus>; onSelect: (key: string) => void; className?: string }) {
  return (
    <div className={cn('flex flex-wrap gap-1.5', className)}>
      {keys.map((key) => {
        const meta = TASK_STATUS[status.get(key) ?? 'PENDING']
        return (
          <button
            key={key}
            type="button"
            onClick={() => onSelect(key)}
            title={`${key}: ${meta.label}`}
            className="inline-flex items-center gap-1.5 rounded-md bg-white px-2 py-0.5 font-mono text-[11px] text-zinc-700 ring-1 ring-zinc-200 hover:ring-indigo-500 dark:bg-zinc-900 dark:text-zinc-300 dark:ring-zinc-700"
          >
            <meta.icon className={cn('size-3', TONES[meta.tone].text)} aria-hidden />
            {key}
            <span className="sr-only">, {meta.label}</span>
          </button>
        )
      })}
    </div>
  )
}

function Detail({ label, children, wide }: { label: string; children: ReactNode; wide?: boolean }) {
  return (
    <div className={cn('rounded-lg bg-zinc-50 px-3 py-2 dark:bg-zinc-950/60', wide && 'col-span-2')}>
      <dt className="text-[11px] text-zinc-500">{label}</dt>
      <dd className="mt-1 font-medium text-zinc-900 dark:text-zinc-100">{children}</dd>
    </div>
  )
}

function AttemptTable({
  attempts,
  now,
  selectedKey,
  selectedAttempt,
  outcome,
  onSelect,
}: {
  attempts?: TaskAttempt[]
  now: number
  selectedKey?: string
  selectedAttempt?: number
  outcome: (attempt: TaskAttempt) => StatusMeta
  onSelect: (key: string, attempt: number) => void
}) {
  if (attempts?.length === 0) return <p className="px-5 py-10 text-center text-sm text-zinc-500">No attempts yet.</p>
  return (
    <div className="overflow-x-auto">
      <table className={tableClass}>
        <thead>
          <tr>
            <th className={thClass}>Task</th>
            <th className={thClass}>#</th>
            <th className={thClass}>Outcome</th>
            <th className={thClass}>Worker</th>
            <th className={thClass}>Started</th>
            <th className={thClass}>Duration</th>
            <th className={thClass}>Error</th>
          </tr>
        </thead>
        <tbody>
          {(attempts ?? []).map((attempt) => {
            const exact = attempt.taskKey === selectedKey && attempt.attemptNumber === selectedAttempt
            return (
              <tr
                key={`${attempt.taskKey}-${attempt.attemptNumber}`}
                data-active={exact}
                aria-selected={exact}
                tabIndex={0}
                className={cn(rowClass, 'cursor-pointer focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-indigo-500', attempt.taskKey === selectedKey && !exact && 'bg-indigo-500/[0.03]')}
                onClick={() => onSelect(attempt.taskKey, attempt.attemptNumber)}
                onKeyDown={(event) => {
                  if (event.key !== 'Enter' && event.key !== ' ') return
                  event.preventDefault()
                  onSelect(attempt.taskKey, attempt.attemptNumber)
                }}
              >
                <td className={cn(tdClass, 'font-mono text-xs')}>{attempt.taskKey}</td>
                <td className={cn(tdClass, 'text-xs tabular-nums')}>{attempt.attemptNumber}</td>
                <td className={tdClass}>
                  <StatusBadge meta={outcome(attempt)} size="sm" />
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
            )
          })}
        </tbody>
      </table>
    </div>
  )
}
