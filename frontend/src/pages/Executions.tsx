import { ListChecks, Rocket } from 'lucide-react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { useExecutions, useWorkflows, WORKFLOW_STATUSES, type ExecutionSummary, type WorkflowStatus } from '../api'
import { cn, useNow, formatDuration, useRowNavigation, WORKFLOW_STATUS } from '../lib'
import { Button, Card, EmptyState, IdChip, inputClass, PageHeader, Pagination, RelativeTime, rowClass, Skeleton, tableClass, TaskProgress, tdClass, thClass, WorkflowStatusBadge } from '../components/ui'

const PAGE_SIZE = 25

export function Executions() {
  const navigate = useNavigate()
  const now = useNow()
  const [params, setParams] = useSearchParams()
  const status = (WORKFLOW_STATUSES as string[]).includes(params.get('status') ?? '') ? (params.get('status') as WorkflowStatus) : undefined
  const workflowName = params.get('workflow') ?? undefined
  const offset = Math.max(0, Number(params.get('offset')) || 0)
  const executions = useExecutions({ workflowName, status, limit: PAGE_SIZE, offset })
  const workflows = useWorkflows()
  const names = [...new Set(workflows.data?.map((definition) => definition.name))]

  const update = (changes: Record<string, string | undefined>) => {
    const next = new URLSearchParams(params)
    for (const [key, value] of Object.entries(changes)) {
      if (value) next.set(key, value)
      else next.delete(key)
    }
    if (!('offset' in changes)) next.delete('offset')
    setParams(next, { replace: true })
  }

  return (
    <>
      <PageHeader
        title="Executions"
        description="Every submitted workflow run, newest first."
        actions={<Button variant="primary" icon={Rocket} onClick={() => navigate('/workflows')}>Run workflow</Button>}
      />
      <Card
        title={
          <div className="flex flex-wrap gap-1">
            {[undefined, ...WORKFLOW_STATUSES].map((value) => (
              <button
                key={value ?? 'all'}
                onClick={() => update({ status: value })}
                className={cn(
                  'rounded-md px-2.5 py-1 text-xs font-medium transition',
                  status === value ? 'bg-zinc-900 text-white dark:bg-white dark:text-zinc-900' : 'text-zinc-500 hover:bg-zinc-100 dark:hover:bg-zinc-800',
                )}
              >
                {value ? WORKFLOW_STATUS[value].label : 'All'}
              </button>
            ))}
          </div>
        }
        actions={
          <select value={workflowName ?? ''} onChange={(event) => update({ workflow: event.target.value || undefined })} className={cn(inputClass, 'h-8 w-48 text-xs')}>
            <option value="">All workflows</option>
            {names.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        }
      >
        {executions.data?.length === 0 && offset === 0 ? (
          <EmptyState icon={ListChecks} title="No executions match" description="Try another status or workflow filter." />
        ) : (
          <>
            <ExecutionTable executions={executions.data} now={now} />
            <Pagination offset={offset} limit={PAGE_SIZE} count={executions.data?.length ?? 0} onChange={(next) => update({ offset: next ? String(next) : undefined })} />
          </>
        )}
      </Card>
    </>
  )
}

export function ExecutionTable({ executions, now, compact }: { executions?: ExecutionSummary[]; now: number; compact?: boolean }) {
  const navigate = useNavigate()
  const active = useRowNavigation(compact ? 0 : (executions?.length ?? 0), (index) => navigate(`/executions/${executions![index].id}`))
  return (
    <div className="overflow-x-auto">
      <table className={tableClass}>
        <thead>
          <tr>
            <th className={thClass}>Workflow</th>
            <th className={thClass}>Status</th>
            <th className={thClass}>Progress</th>
            {!compact && <th className={thClass}>Execution</th>}
            <th className={thClass}>Started</th>
            <th className={cn(thClass, 'text-right')}>Duration</th>
          </tr>
        </thead>
        <tbody>
          {!executions
            ? Array.from({ length: 5 }, (_, i) => (
                <tr key={i} className={rowClass}>
                  <td className={tdClass} colSpan={compact ? 5 : 6}>
                    <Skeleton className="h-5" />
                  </td>
                </tr>
              ))
            : executions.map((execution, index) => {
                const settled = !WORKFLOW_STATUS[execution.status].live
                const end = settled ? Date.parse(execution.updatedAt) : now
                return (
                  <tr key={execution.id} data-active={index === active} onClick={() => navigate(`/executions/${execution.id}`)} className={cn(rowClass, 'cursor-pointer')}>
                    <td className={tdClass}>
                      <span className="font-medium">{execution.workflowName}</span>
                      <span className="ml-1.5 text-xs text-zinc-500">v{execution.workflowVersion}</span>
                    </td>
                    <td className={tdClass}>
                      <WorkflowStatusBadge status={execution.status} size="sm" />
                    </td>
                    <td className={tdClass}>
                      <TaskProgress total={execution.totalTasks} succeeded={execution.succeededTasks} failed={execution.failedTasks} active={execution.activeTasks} />
                    </td>
                    {!compact && (
                      <td className={tdClass}>
                        <IdChip id={execution.id} />
                      </td>
                    )}
                    <td className={cn(tdClass, 'text-xs text-zinc-500')}>
                      <RelativeTime value={execution.createdAt} now={now} />
                    </td>
                    <td className={cn(tdClass, 'text-right text-xs text-zinc-500 tabular-nums')}>{formatDuration(end - Date.parse(execution.createdAt))}</td>
                  </tr>
                )
              })}
        </tbody>
      </table>
    </div>
  )
}
