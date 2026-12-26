import { describe, expect, it } from 'vitest'
import type { TaskAttempt, TaskExecution, WorkflowDefinition } from './api'
import { attemptOutcome, earliestFailure, explainTask, formatDuration, gapLabel, layoutDag, niceTicks, parseDefinition, successRate, validateDefinition } from './lib'

const task = (key: string, dependsOn: string[] = [], handlerType = 'noop') => ({ key, handlerType, dependsOn, maxAttempts: null, timeoutSeconds: null })
const definition = (tasks: WorkflowDefinition['tasks']): WorkflowDefinition => ({ name: 'orders', version: 1, timeoutSeconds: null, tasks })

describe('validateDefinition', () => {
  it('accepts a valid diamond', () => {
    const issues = validateDefinition(definition([task('a'), task('b', ['a']), task('c', ['a']), task('d', ['b', 'c'])]), ['noop'])
    expect(issues.errors).toEqual([])
  })

  it('flags every task in or downstream of a cycle, but not upstream ones', () => {
    const issues = validateDefinition(definition([task('root'), task('a', ['root', 'c']), task('b', ['a']), task('c', ['b']), task('tail', ['c'])]))
    expect([...issues.byTask.keys()].sort()).toEqual(['a', 'b', 'c', 'tail'])
    expect(issues.byTask.get('a')).toEqual(['in or downstream of a cycle'])
  })

  it('flags duplicate keys, self and unknown dependencies, and unregistered handlers', () => {
    const issues = validateDefinition(definition([task('a'), task('a'), task('b', ['b', 'ghost', 'a', 'a'], 'mystery')]), ['noop'])
    expect(issues.byTask.get('a')).toEqual(['duplicate key'])
    expect(issues.byTask.get('b')).toEqual(expect.arrayContaining(['handler "mystery" is not registered', 'depends on itself', 'depends on unknown task "ghost"', 'lists "a" twice']))
  })

  it('checks names and numeric ranges against the server limits', () => {
    const issues = validateDefinition({ name: '-bad', version: 0, timeoutSeconds: 604_801, tasks: [{ ...task('a'), maxAttempts: 11, timeoutSeconds: 0 }] })
    expect(issues.errors).toHaveLength(5)
    expect(validateDefinition(definition([])).errors).toEqual(['Add at least one task'])
  })

  it('skips the handler check until handler types are known', () => {
    expect(validateDefinition(definition([task('a', [], 'anything')])).errors).toEqual([])
  })
})

describe('parseDefinition', () => {
  it('fills in every optional field so the visual builder can edit it', () => {
    expect(parseDefinition('{"name":"x","version":2,"tasks":[{"key":"a","handlerType":"noop"}]}').definition).toEqual({
      name: 'x',
      version: 2,
      timeoutSeconds: null,
      tasks: [task('a')],
    })
  })

  it('round-trips through JSON.stringify', () => {
    const original = definition([task('a'), { ...task('b', ['a']), maxAttempts: 3, timeoutSeconds: 60 }])
    expect(parseDefinition(JSON.stringify(original)).definition).toEqual(original)
  })

  it('reports malformed input instead of throwing', () => {
    expect(parseDefinition('{').error).toBeTruthy()
    expect(parseDefinition('[]').error).toBe('Definition must be a JSON object')
    expect(parseDefinition('{"tasks":{}}').error).toBe('"tasks" must be an array')
    expect(parseDefinition('{"tasks":[null]}').error).toBe('Every task must be an object')
  })
})

describe('chart and formatting helpers', () => {
  it('niceTicks covers the maximum on round steps', () => {
    expect(niceTicks(10)).toEqual([0, 2.5, 5, 7.5, 10])
    expect(niceTicks(3, 4, true)).toEqual([0, 1, 2, 3])
    expect(niceTicks(0)).toEqual([0, 1])
    expect(niceTicks(1234).at(-1)).toBeGreaterThanOrEqual(1234)
  })

  it('successRate ignores cancellations and is undefined with nothing finished', () => {
    expect(successRate({ completed: 3, failed: 1, timedOut: 0 })).toBe(75)
    expect(successRate({ completed: 0, failed: 0, timedOut: 0 })).toBeUndefined()
  })

  it('formatDuration picks a readable unit', () => {
    expect(formatDuration(-5)).toBe('0ms')
    expect(formatDuration(850)).toBe('850ms')
    expect(formatDuration(4_200)).toBe('4.2s')
    expect(formatDuration(125_000)).toBe('2m 5s')
    expect(formatDuration(3_900_000)).toBe('1h 5m')
  })

  it('layoutDag places each task one column right of its deepest dependency', () => {
    const positions = layoutDag([task('a'), task('b', ['a']), task('c', ['a', 'b'])])
    expect([positions.get('a')!.x, positions.get('b')!.x, positions.get('c')!.x]).toEqual([0, 290, 580])
  })
})

const run = (key: string, status: TaskExecution['status'], extra: Partial<TaskExecution> = {}): TaskExecution => ({
  id: key,
  key,
  handlerType: 'noop',
  dependsOn: [],
  status,
  attemptCount: 0,
  maxAttempts: 3,
  nextAttemptAt: null,
  output: null,
  ...extra,
})
const attempt = (taskKey: string, attemptNumber: number, status: TaskAttempt['status'], startedAt: string, finishedAt: string | null, extra: Partial<TaskAttempt> = {}): TaskAttempt => ({
  taskKey,
  attemptNumber,
  status,
  workerId: 'worker-1',
  startedAt,
  finishedAt,
  retryable: null,
  errorMessage: null,
  ...extra,
})

describe('attempt evidence', () => {
  const t = (s: number) => new Date(Date.UTC(2026, 0, 1, 0, 0, s)).toISOString()

  it('reads a FAILED attempt together with what happened next', () => {
    const first = attempt('a', 1, 'FAILED', t(0), t(1), { retryable: true })
    const lease = attempt('a', 1, 'FAILED', t(0), t(1), { retryable: true, errorMessage: 'worker lease expired' })
    expect(attemptOutcome(first, [first, attempt('a', 2, 'SUCCEEDED', t(2), t(3))]).label).toBe('Failed, retried')
    expect(attemptOutcome(first, [first], 'RETRY_WAIT').label).toBe('Failed, will retry')
    expect(attemptOutcome(first, [first], 'FAILED')).toMatchObject({ label: 'Failed', description: 'Failed with no attempts left' })
    expect(attemptOutcome(lease, [lease], 'READY').label).toBe('Lease expired, requeued')
    expect(attemptOutcome(attempt('a', 1, 'SUCCEEDED', t(0), t(1)), []).label).toBe('Succeeded')
  })

  it('calls a gap lease recovery only when the error says so', () => {
    expect(gapLabel(attempt('a', 1, 'FAILED', t(0), t(1), { errorMessage: 'worker lease expired' }))).toBe('Requeued after lease loss')
    expect(gapLabel(attempt('a', 1, 'FAILED', t(0), t(1), { retryable: true }))).toBe('Wait before next attempt')
  })

  it('finds the failed attempt that ended first, ignoring successes and running attempts', () => {
    const first = earliestFailure([
      attempt('b', 1, 'FAILED', t(0), t(9)),
      attempt('a', 1, 'SUCCEEDED', t(0), t(1)),
      attempt('c', 1, 'FAILED', t(2), t(4)),
      attempt('c', 2, 'RUNNING', t(6), null),
    ])
    expect([first?.taskKey, first?.attemptNumber]).toEqual(['c', 1])
    expect(earliestFailure([attempt('a', 1, 'SUCCEEDED', t(0), t(1))])).toBeUndefined()
  })
})

describe('explainTask', () => {
  const now = Date.UTC(2026, 0, 1, 0, 1, 0)
  const tasks = [run('extract', 'SUCCEEDED'), run('enrich', 'RETRY_WAIT'), run('load', 'PENDING', { dependsOn: ['extract', 'enrich'] })]

  it('lists only unfinished prerequisites for a pending task', () => {
    expect(explainTask(tasks[2], tasks, [], now)).toEqual({ summary: 'Waiting on 1 of 2 prerequisites to succeed.', keys: ['enrich'] })
  })

  it('counts down to the next attempt, then reports eligibility instead of a negative time', () => {
    const waiting = run('enrich', 'RETRY_WAIT', { attemptCount: 1, nextAttemptAt: new Date(now + 4000).toISOString() })
    expect(explainTask(waiting, tasks, [], now).summary).toContain('Attempt #2 becomes eligible in 4.0s')
    expect(explainTask(waiting, tasks, [], now + 5000).summary).toContain('Eligible for retry; waiting for the scheduler to dispatch attempt #2')
  })

  it('distinguishes a non-retryable error from exhausted attempts', () => {
    const failed = run('enrich', 'FAILED', { attemptCount: 1 })
    expect(explainTask(failed, tasks, [attempt('enrich', 1, 'FAILED', '', '', { retryable: false })], now).summary).toContain('not retryable')
    expect(explainTask(run('enrich', 'FAILED', { attemptCount: 3 }), tasks, [], now).summary).toBe('Failed after using all 3 attempts.')
  })

  it('names the prerequisites that kept a skipped task from running', () => {
    const skipped = run('load', 'SKIPPED', { dependsOn: ['extract', 'enrich'] })
    expect(explainTask(skipped, [tasks[0], run('enrich', 'FAILED'), skipped], [], now).keys).toEqual(['enrich'])
  })
})
