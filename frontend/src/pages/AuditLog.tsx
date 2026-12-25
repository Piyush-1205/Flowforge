import { ScrollText } from 'lucide-react'
import { Link, useSearchParams } from 'react-router-dom'
import { useAuditLogs, type AuditEntry } from '../api'
import { cn, useNow } from '../lib'
import { Card, EmptyState, PageHeader, Pagination, RelativeTime, rowClass, Skeleton, tableClass, tdClass, thClass } from '../components/ui'

const PAGE_SIZE = 50

const ACTION_LABEL: Record<string, string> = {
  WORKFLOW_PUBLISHED: 'Published definition',
  EXECUTION_STARTED: 'Started execution',
  EXECUTION_CANCEL_REQUESTED: 'Requested cancellation',
  EXECUTION_RETRIED: 'Retried execution',
}

function Resource({ entry }: { entry: AuditEntry }) {
  if (entry.resourceType === 'workflow_execution') {
    return (
      <Link to={`/executions/${entry.resourceId}`} className="font-mono text-xs text-indigo-600 hover:underline dark:text-indigo-400">
        {entry.resourceId.slice(0, 8)}
      </Link>
    )
  }
  return <span className="font-mono text-xs">{entry.resourceId}</span>
}

export function AuditLog() {
  const now = useNow()
  const [params, setParams] = useSearchParams()
  const offset = Math.max(0, Number(params.get('offset')) || 0)
  const log = useAuditLogs({ limit: PAGE_SIZE, offset })

  return (
    <>
      <PageHeader title="Audit log" description="Every publish, execution start, cancellation and retry, with who did it. Entries cannot be edited or deleted." />
      <Card>
        {log.data?.length === 0 && offset === 0 ? (
          <EmptyState icon={ScrollText} title="No audited actions yet" description="Actions taken through the API or this console appear here." />
        ) : (
          <>
            <div className="overflow-x-auto">
              <table className={tableClass}>
                <thead>
                  <tr>
                    <th className={thClass}>When</th>
                    <th className={thClass}>Actor</th>
                    <th className={thClass}>Action</th>
                    <th className={thClass}>Resource</th>
                  </tr>
                </thead>
                <tbody>
                  {!log.data
                    ? Array.from({ length: 6 }, (_, i) => (
                        <tr key={i} className={rowClass}>
                          <td className={tdClass} colSpan={4}>
                            <Skeleton className="h-5" />
                          </td>
                        </tr>
                      ))
                    : log.data.map((entry) => (
                        <tr key={entry.id} className={rowClass}>
                          <td className={cn(tdClass, 'text-xs text-zinc-500')}>
                            <RelativeTime value={entry.occurredAt} now={now} />
                          </td>
                          <td className={tdClass}>
                            <p className="font-medium">{entry.actorId}</p>
                            <p className="text-xs text-zinc-500">{entry.actorRole}</p>
                          </td>
                          <td className={tdClass}>{ACTION_LABEL[entry.action] ?? entry.action}</td>
                          <td className={tdClass}>
                            <Resource entry={entry} />
                          </td>
                        </tr>
                      ))}
                </tbody>
              </table>
            </div>
            <Pagination
              offset={offset}
              limit={PAGE_SIZE}
              count={log.data?.length ?? 0}
              onChange={(next) => setParams(next ? { offset: String(next) } : {}, { replace: true })}
            />
          </>
        )}
      </Card>
    </>
  )
}
