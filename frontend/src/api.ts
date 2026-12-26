import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useSyncExternalStore } from 'react'

export type TaskStatus =
  | 'PENDING'
  | 'READY'
  | 'DISPATCHED'
  | 'RUNNING'
  | 'RETRY_WAIT'
  | 'CANCEL_REQUESTED'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'TIMED_OUT'
  | 'CANCELLED'
  | 'SKIPPED'

export type WorkflowStatus = 'RUNNING' | 'COMPLETED' | 'FAILED' | 'TIMED_OUT' | 'CANCELLING' | 'CANCELLED'

export const WORKFLOW_STATUSES: WorkflowStatus[] = ['RUNNING', 'COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLING', 'CANCELLED']

export type Json = Record<string, unknown>

export type TaskDefinition = {
  key: string
  handlerType: string
  dependsOn: string[]
  maxAttempts: number | null
  timeoutSeconds: number | null
}

export type WorkflowDefinition = {
  name: string
  version: number
  timeoutSeconds: number | null
  tasks: TaskDefinition[]
}

export type TaskExecution = {
  id: string
  key: string
  handlerType: string
  dependsOn: string[]
  status: TaskStatus
  attemptCount: number
  maxAttempts: number
  nextAttemptAt: string | null
  output: Json | null
}

export type WorkflowExecution = {
  id: string
  workflowName: string
  workflowVersion: number
  status: WorkflowStatus
  version: number
  input: Json
  timeoutAt: string | null
  createdAt: string
  updatedAt: string
  tasks: TaskExecution[]
  /** W3C trace id of the submit request; every span and log line of the execution carries it. */
  traceId: string | null
}

export type TaskAttempt = {
  taskKey: string
  attemptNumber: number
  status: TaskStatus
  workerId: string | null
  startedAt: string
  finishedAt: string | null
  retryable: boolean | null
  errorMessage: string | null
}

export type ExecutionSummary = {
  id: string
  workflowName: string
  workflowVersion: number
  status: WorkflowStatus
  createdAt: string
  updatedAt: string
  totalTasks: number
  succeededTasks: number
  failedTasks: number
  activeTasks: number
}

export type FailedTask = {
  executionId: string
  workflowName: string
  taskExecutionId: string
  taskKey: string
  handlerType: string
  status: TaskStatus
  attemptCount: number
  lastError: string | null
  failedAt: string
}

export type Page = { limit: number; offset: number }

export type InsightsWindow = '1h' | '24h' | '7d'

/** `group` is the bucket start (ISO-8601) in `buckets` and the workflow name in `workflows`. */
export type Outcomes = {
  group: string
  completed: number
  failed: number
  timedOut: number
  cancelled: number
  p50Millis: number | null
  p95Millis: number | null
}

export type Insights = { from: string; to: string; bucketSeconds: number; total: Outcomes; buckets: Outcomes[]; workflows: Outcomes[] }

export type Role = 'WORKFLOW_AUTHOR' | 'OPERATOR' | 'ADMIN' | 'WORKER' | 'MONITORING'

export type Me = { username: string; roles: Role[] }

export type AuditEntry = {
  id: string
  actorId: string
  actorRole: string
  action: string
  resourceType: string
  resourceId: string
  metadata: Json
  occurredAt: string
}

export class ApiError extends Error {
  readonly status: number
  readonly errors: string[]

  constructor(status: number, message: string, errors: string[] = []) {
    super(message)
    this.status = status
    this.errors = errors
  }
}

const TERMINAL_TASK: ReadonlySet<TaskStatus> = new Set(['SUCCEEDED', 'FAILED', 'TIMED_OUT', 'CANCELLED', 'SKIPPED'])
const TERMINAL_WORKFLOW: ReadonlySet<WorkflowStatus> = new Set(['COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED'])

export const isTerminalTask = (status: TaskStatus) => TERMINAL_TASK.has(status)
export const isTerminalWorkflow = (status: WorkflowStatus) => TERMINAL_WORKFLOW.has(status)

/** A timed-out workflow is terminal while its interrupted tasks may still be winding down. */
export const isSettled = (execution: WorkflowExecution) =>
  isTerminalWorkflow(execution.status) && execution.tasks.every((task) => isTerminalTask(task.status))

// HTTP Basic credentials live in sessionStorage: they survive reloads but are dropped when the tab closes.
const CREDENTIALS_KEY = 'flowforge.credentials'
let credentials = sessionStorage.getItem(CREDENTIALS_KEY)
const credentialListeners = new Set<() => void>()
let expired = false

function setCredentials(value: string | null) {
  credentials = value
  if (value) sessionStorage.setItem(CREDENTIALS_KEY, value)
  else sessionStorage.removeItem(CREDENTIALS_KEY)
  credentialListeners.forEach((listener) => listener())
}

/** True after the control plane rejected the stored credentials (e.g. the account changed), until the next sign-in. */
export const sessionExpired = () => expired

const basic = (username: string, password: string) => {
  const bytes = new TextEncoder().encode(`${username}:${password}`)
  return `Basic ${btoa(String.fromCharCode(...bytes))}`
}

export const useSignedIn = () =>
  useSyncExternalStore(
    (listener) => {
      credentialListeners.add(listener)
      return () => credentialListeners.delete(listener)
    },
    () => credentials !== null,
  )

/** Verifies the credentials against the control plane before keeping them. */
export async function signIn(username: string, password: string): Promise<void> {
  const authorization = basic(username, password)
  await send('/me', { headers: { Authorization: authorization } })
  expired = false
  setCredentials(authorization)
}

export const signOut = () => setCredentials(null)

async function send(path: string, init: RequestInit = {}): Promise<Response> {
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')
  // Tells the control plane to omit the Basic challenge, which would make the browser show its own login dialog.
  headers.set('X-Requested-With', 'XMLHttpRequest')
  if (!headers.has('Authorization') && credentials) headers.set('Authorization', credentials)
  if (init.body) headers.set('Content-Type', 'application/json')
  const response = await fetch(`/api/v1${path}`, { ...init, headers })
  if (response.status === 401 && credentials && headers.get('Authorization') === credentials) {
    expired = true
    signOut()
  }
  if (!response.ok) {
    let problem: { detail?: string; title?: string; errors?: string[] } = {}
    try {
      problem = await response.json()
    } catch {
      // Non-JSON error bodies (e.g. a proxy error page) fall back to the status line.
    }
    throw new ApiError(
      response.status,
      problem.detail ?? problem.title ?? `Request failed with status ${response.status}`,
      problem.errors ?? [],
    )
  }
  return response
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await send(path, init)
  return (response.status === 204 ? undefined : await response.json()) as T
}

function query(params: Record<string, string | number | undefined>) {
  const search = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== '') search.set(key, String(value))
  }
  const text = search.toString()
  return text ? `?${text}` : ''
}

const LIVE_MS = 2000

export const useMe = () => useQuery({ queryKey: ['me'], queryFn: () => request<Me>('/me'), staleTime: Infinity })

/** Mirrors the control plane's role matrix so the console only offers actions the user may perform. */
export function usePermissions() {
  const roles = useMe().data?.roles ?? []
  const has = (...allowed: Role[]) => allowed.some((role) => roles.includes(role))
  return {
    canPublish: has('WORKFLOW_AUTHOR', 'ADMIN'),
    canOperate: has('OPERATOR', 'ADMIN'),
    canAudit: has('ADMIN'),
  }
}

export const useAuditLogs = (page: Page) =>
  useQuery({
    queryKey: ['audit-logs', page],
    queryFn: () => request<AuditEntry[]>(`/audit-logs${query(page)}`),
    refetchInterval: LIVE_MS,
    placeholderData: keepPreviousData,
  })

export const useStats = () =>
  useQuery({
    queryKey: ['stats'],
    queryFn: () => request<Record<WorkflowStatus, number>>('/executions/stats'),
    refetchInterval: LIVE_MS,
  })

export const useInsights = (window: InsightsWindow, workflowName?: string) =>
  useQuery({
    queryKey: ['insights', window, workflowName],
    queryFn: () => request<Insights>(`/executions/insights${query({ window, workflowName })}`),
    refetchInterval: 10_000,
    placeholderData: keepPreviousData,
  })

export const useExecutions = (filter: { workflowName?: string; status?: WorkflowStatus } & Page) =>
  useQuery({
    queryKey: ['executions', filter],
    queryFn: () => request<ExecutionSummary[]>(`/executions${query(filter)}`),
    refetchInterval: LIVE_MS,
    placeholderData: keepPreviousData,
  })

const retryUnlessNotFound = (failures: number, error: Error) => !(error instanceof ApiError && error.status === 404) && failures < 2

export const useExecution = (id: string) =>
  useQuery({
    queryKey: ['execution', id],
    queryFn: () => request<WorkflowExecution>(`/executions/${id}`),
    refetchInterval: (q) => (q.state.data && isSettled(q.state.data) ? false : 1000),
    retry: retryUnlessNotFound,
  })

export const useAttempts = (id: string, live: boolean) =>
  useQuery({
    queryKey: ['attempts', id],
    queryFn: () => request<TaskAttempt[]>(`/executions/${id}/attempts`),
    refetchInterval: live ? 1000 : false,
    retry: retryUnlessNotFound,
  })

export const useWorkflows = () =>
  useQuery({ queryKey: ['workflows'], queryFn: () => request<WorkflowDefinition[]>('/workflows') })

export const useHandlerTypes = () =>
  useQuery({
    queryKey: ['handler-types'],
    queryFn: () => request<string[]>('/workflows/handler-types'),
    staleTime: Infinity,
  })

export const useFailedTasks = (filter: { workflowName?: string } & Page) =>
  useQuery({
    queryKey: ['failed-tasks', filter],
    queryFn: () => request<FailedTask[]>(`/tasks/failed${query(filter)}`),
    refetchInterval: LIVE_MS,
    placeholderData: keepPreviousData,
  })

function useInvalidatingMutation<Args, Result>(fn: (args: Args) => Promise<Result>) {
  const client = useQueryClient()
  return useMutation({ mutationFn: fn, onSettled: () => client.invalidateQueries() })
}

export const usePublishWorkflow = () =>
  useInvalidatingMutation((definition: WorkflowDefinition) =>
    request<WorkflowDefinition>('/workflows', { method: 'POST', body: JSON.stringify(definition) }),
  )

/** The idempotency key makes resubmission safe: the same key and input return the original execution. */
export const useSubmitExecution = () =>
  useInvalidatingMutation(
    async (args: { workflowName: string; version: number; input: Json; idempotencyKey: string }) => {
      const response = await send('/executions', {
        method: 'POST',
        headers: { 'Idempotency-Key': args.idempotencyKey },
        body: JSON.stringify({ workflowName: args.workflowName, version: args.version, input: args.input }),
      })
      return { execution: (await response.json()) as WorkflowExecution, created: response.status === 201 }
    },
  )

/** Sends the version the operator was looking at; the server answers 412 if the execution changed since. */
export const useCancelExecution = () =>
  useInvalidatingMutation((args: { id: string; version: number }) =>
    request<WorkflowExecution>(`/executions/${args.id}/cancel`, {
      method: 'POST',
      headers: { 'If-Match': `"${args.version}"` },
    }),
  )

export const useRetryExecution = () =>
  useInvalidatingMutation((id: string) => request<WorkflowExecution>(`/executions/${id}/retry`, { method: 'POST' }))
