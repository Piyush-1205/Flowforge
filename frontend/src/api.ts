import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'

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

async function send(path: string, init: RequestInit = {}): Promise<Response> {
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')
  if (init.body) headers.set('Content-Type', 'application/json')
  const response = await fetch(`/api/v1${path}`, { ...init, headers })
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

export const useStats = () =>
  useQuery({
    queryKey: ['stats'],
    queryFn: () => request<Record<WorkflowStatus, number>>('/executions/stats'),
    refetchInterval: LIVE_MS,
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
