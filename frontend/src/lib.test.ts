import { describe, expect, it } from 'vitest'
import type { WorkflowDefinition } from './api'
import { formatDuration, layoutDag, niceTicks, parseDefinition, successRate, validateDefinition } from './lib'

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
