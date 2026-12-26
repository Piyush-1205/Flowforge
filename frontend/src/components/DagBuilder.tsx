import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  Position,
  ReactFlow,
  type Connection,
  type Edge,
  type Node,
  type OnNodesChange,
  type NodeProps,
} from '@xyflow/react'
import { CircleAlert, LayoutGrid, MousePointerClick, Plus, Trash2, X } from 'lucide-react'
import { useMemo, useState } from 'react'
import type { TaskDefinition, WorkflowDefinition } from '../api'
import { cn, layoutDag, useTheme, type DefinitionIssues } from '../lib'
import { Button, Field, inputClass } from './ui'

type BuilderNode = Node<{ task: TaskDefinition; issues: string[] }, 'task'>

function BuilderNodeView({ data, selected }: NodeProps<BuilderNode>) {
  const { task, issues } = data
  return (
    <div
      className={cn(
        'w-52 rounded-xl border-l-4 bg-white px-3.5 py-3 shadow-sm ring-1 transition-shadow dark:bg-zinc-900',
        issues.length ? 'border-rose-500' : 'border-indigo-500/70',
        selected ? 'ring-2 ring-indigo-500' : issues.length ? 'ring-rose-500/40' : 'ring-zinc-200 dark:ring-zinc-800',
      )}
    >
      <Handle type="target" position={Position.Left} className="!size-3 !border-2 !border-white !bg-zinc-400 dark:!border-zinc-900" />
      <div className="flex items-center justify-between gap-2">
        <span className="truncate font-mono text-[13px] font-semibold text-zinc-900 dark:text-zinc-100">{task.key || '(unnamed)'}</span>
        {issues.length > 0 && (
          <span title={issues.join('\n')} className="flex items-center gap-0.5 text-[11px] font-medium text-rose-500">
            <CircleAlert className="size-3.5" /> {issues.length}
          </span>
        )}
      </div>
      <div className="mt-1.5 flex items-center justify-between gap-2 text-[11px] text-zinc-500">
        <span className="truncate rounded bg-zinc-100 px-1.5 py-0.5 font-mono dark:bg-zinc-800">{task.handlerType || '—'}</span>
        <span className="tabular-nums">{task.maxAttempts ? `×${task.maxAttempts}` : 'default'}</span>
      </div>
      <Handle type="source" position={Position.Right} className="!size-3 !border-2 !border-white !bg-indigo-500 dark:!border-zinc-900" />
    </div>
  )
}

const nodeTypes = { task: BuilderNodeView }

/** True if `from` already depends on `to`, directly or transitively; adding to → from would then close a cycle. */
function reaches(tasks: TaskDefinition[], from: string, to: string): boolean {
  const byKey = new Map(tasks.map((task) => [task.key, task]))
  const stack = [from]
  const seen = new Set<string>()
  while (stack.length) {
    const key = stack.pop()!
    if (key === to) return true
    if (seen.has(key)) continue
    seen.add(key)
    stack.push(...(byKey.get(key)?.dependsOn ?? []))
  }
  return false
}

const numberOrNull = (value: string) => (value.trim() === '' ? null : Number(value))

/**
 * Edits a definition as a graph: drag from a task's right handle to another task to make it a dependency, select an
 * edge or task and press Backspace to remove it. Every change is reported as a whole new definition.
 */
export function DagBuilder({
  definition,
  onChange,
  handlerTypes,
  issues,
}: {
  definition: WorkflowDefinition
  onChange: (definition: WorkflowDefinition) => void
  handlerTypes: string[]
  issues: DefinitionIssues
}) {
  const { theme } = useTheme()
  const [selectedKey, setSelectedKey] = useState<string>()
  const [selectedEdge, setSelectedEdge] = useState<string>()
  const [moved, setMoved] = useState<Record<string, { x: number; y: number }>>({})
  const auto = useMemo(() => layoutDag(definition.tasks), [definition.tasks])
  const tasks = definition.tasks
  const selected = tasks.find((task) => task.key === selectedKey)

  const setTasks = (next: TaskDefinition[]) => onChange({ ...definition, tasks: next })
  const updateTask = (key: string, patch: Partial<TaskDefinition>) => {
    const renamed = patch.key !== undefined && patch.key !== key
    setTasks(
      tasks.map((task) => {
        const updated = task.key === key ? { ...task, ...patch } : task
        return renamed ? { ...updated, dependsOn: updated.dependsOn.map((dep) => (dep === key ? patch.key! : dep)) } : updated
      }),
    )
    if (renamed) {
      setSelectedKey(patch.key)
      setMoved(({ [key]: position, ...rest }) => (position ? { ...rest, [patch.key!]: position } : rest))
    }
  }
  const removeTasks = (keys: string[]) => {
    setTasks(tasks.filter((task) => !keys.includes(task.key)).map((task) => ({ ...task, dependsOn: task.dependsOn.filter((dep) => !keys.includes(dep)) })))
    if (selectedKey && keys.includes(selectedKey)) setSelectedKey(undefined)
  }
  const addTask = () => {
    let n = tasks.length + 1
    while (tasks.some((task) => task.key === `task-${n}`)) n++
    const key = `task-${n}`
    setTasks([...tasks, { key, handlerType: handlerTypes[0] ?? 'echo', dependsOn: selected ? [selected.key] : [], maxAttempts: null, timeoutSeconds: null }])
    setSelectedKey(key)
  }

  const nodes = useMemo<BuilderNode[]>(
    () =>
      tasks.map((task) => ({
        id: task.key,
        type: 'task',
        position: moved[task.key] ?? auto.get(task.key) ?? { x: 0, y: 0 },
        data: { task, issues: issues.byTask.get(task.key) ?? [] },
        selected: task.key === selectedKey,
      })),
    [tasks, moved, auto, issues, selectedKey],
  )
  const color = theme === 'dark' ? '#71717a' : '#a1a1aa'
  const edges = useMemo<Edge[]>(
    () =>
      tasks.flatMap((task) =>
        task.dependsOn.map((dep) => ({
          id: `${dep}->${task.key}`,
          source: dep,
          target: task.key,
          type: 'smoothstep',
          selected: `${dep}->${task.key}` === selectedEdge,
          style: { stroke: `${dep}->${task.key}` === selectedEdge ? '#6366f1' : color, strokeWidth: 1.75 },
          markerEnd: { type: MarkerType.ArrowClosed, color, width: 16, height: 16 },
        })),
      ),
    [tasks, color, selectedEdge],
  )

  const onNodesChange: OnNodesChange<BuilderNode> = (changes) => {
    const positions = [...changes].flatMap((change) => (change.type === 'position' && change.position ? [[change.id, change.position] as const] : []))
    if (positions.length) setMoved((current) => ({ ...current, ...Object.fromEntries(positions) }))
  }
  const onConnect = ({ source, target }: Connection) => {
    const task = tasks.find((t) => t.key === target)
    if (task && !task.dependsOn.includes(source)) updateTask(target, { dependsOn: [...task.dependsOn, source] })
  }

  return (
    <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_300px]">
      <div className="relative h-[460px] overflow-hidden rounded-lg border border-zinc-200 bg-zinc-50/50 dark:border-zinc-800 dark:bg-zinc-950/40">
        <div className="absolute top-3 left-3 z-10 flex gap-2">
          <Button size="sm" variant="primary" icon={Plus} onClick={addTask} title={selected ? `Adds a task that depends on ${selected.key}` : undefined}>
            {selected ? 'Add downstream task' : 'Add task'}
          </Button>
          <Button size="sm" icon={LayoutGrid} onClick={() => setMoved({})} disabled={Object.keys(moved).length === 0}>
            Auto-layout
          </Button>
        </div>
        <ReactFlow
          nodes={nodes}
          edges={edges}
          nodeTypes={nodeTypes}
          onNodesChange={onNodesChange}
          onNodeClick={(_, node) => {
            setSelectedKey(node.id)
            setSelectedEdge(undefined)
          }}
          onEdgeClick={(_, edge) => {
            setSelectedEdge(edge.id)
            setSelectedKey(undefined)
          }}
          onPaneClick={() => {
            setSelectedKey(undefined)
            setSelectedEdge(undefined)
          }}
          onConnect={onConnect}
          isValidConnection={({ source, target }) => source !== target && !reaches(tasks, source, target)}
          onNodesDelete={(deleted) => removeTasks(deleted.map((node) => node.id))}
          onEdgesDelete={(deleted) =>
            setTasks(tasks.map((task) => ({ ...task, dependsOn: task.dependsOn.filter((dep) => !deleted.some((edge) => edge.source === dep && edge.target === task.key)) })))
          }
          fitView
          fitViewOptions={{ padding: 0.2, maxZoom: 1 }}
          minZoom={0.2}
          proOptions={{ hideAttribution: true }}
          style={{ background: 'transparent' }}
        >
          <Background variant={BackgroundVariant.Dots} gap={18} size={1} color={theme === 'dark' ? '#27272a' : '#d4d4d8'} />
          <Controls showInteractive={false} position="bottom-right" />
        </ReactFlow>
        {tasks.length === 0 && (
          <div className="pointer-events-none absolute inset-0 flex items-center justify-center text-sm text-zinc-500">Add a task to start the graph.</div>
        )}
      </div>

      <aside aria-label="Task inspector" className="max-h-[460px] space-y-4 overflow-y-auto rounded-lg border border-zinc-200 p-4 dark:border-zinc-800">
        {selected ? (
          <>
            <div className="flex items-center justify-between">
              <p className="text-xs font-semibold tracking-wider text-zinc-500 uppercase">Task</p>
              <Button size="sm" variant="ghost" icon={Trash2} onClick={() => removeTasks([selected.key])} className="text-rose-600 dark:text-rose-400">
                Delete
              </Button>
            </div>
            <Field label="Key">
              <input value={selected.key} onChange={(event) => updateTask(selected.key, { key: event.target.value })} className={cn(inputClass, 'font-mono text-xs')} spellCheck={false} />
            </Field>
            <Field label="Handler">
              <select value={selected.handlerType} onChange={(event) => updateTask(selected.key, { handlerType: event.target.value })} className={cn(inputClass, 'font-mono text-xs')}>
                {[...new Set([...handlerTypes, selected.handlerType])].map((type) => (
                  <option key={type} value={type}>
                    {type}
                  </option>
                ))}
              </select>
            </Field>
            <div className="grid grid-cols-2 gap-3">
              <Field label="Max attempts" hint="Blank = default">
                <input
                  type="number"
                  min={1}
                  max={10}
                  value={selected.maxAttempts ?? ''}
                  onChange={(event) => updateTask(selected.key, { maxAttempts: numberOrNull(event.target.value) })}
                  className={cn(inputClass, 'tabular-nums')}
                />
              </Field>
              <Field label="Timeout (s)" hint="Blank = default">
                <input
                  type="number"
                  min={1}
                  max={86400}
                  value={selected.timeoutSeconds ?? ''}
                  onChange={(event) => updateTask(selected.key, { timeoutSeconds: numberOrNull(event.target.value) })}
                  className={cn(inputClass, 'tabular-nums')}
                />
              </Field>
            </div>
            <div>
              <p className="mb-1.5 text-xs font-medium text-zinc-700 dark:text-zinc-300">Depends on</p>
              {selected.dependsOn.length === 0 ? (
                <p className="text-xs text-zinc-500">Nothing — this is a root task. Drag from another task's right handle to here.</p>
              ) : (
                <ul className="flex flex-wrap gap-1.5">
                  {selected.dependsOn.map((dep) => (
                    <li key={dep} className="inline-flex items-center gap-1 rounded-md bg-zinc-100 py-0.5 pr-1 pl-2 font-mono text-[11px] dark:bg-zinc-800">
                      {dep}
                      <button
                        type="button"
                        aria-label={`Remove dependency on ${dep}`}
                        onClick={() => updateTask(selected.key, { dependsOn: selected.dependsOn.filter((d) => d !== dep) })}
                        className="rounded p-0.5 text-zinc-400 hover:bg-zinc-200 hover:text-zinc-700 dark:hover:bg-zinc-700 dark:hover:text-zinc-200"
                      >
                        <X className="size-3" />
                      </button>
                    </li>
                  ))}
                </ul>
              )}
            </div>
            {(issues.byTask.get(selected.key) ?? []).length > 0 && (
              <ul className="space-y-1 rounded-lg border border-rose-500/30 bg-rose-500/5 p-3 text-xs text-rose-600 dark:text-rose-400">
                {issues.byTask.get(selected.key)!.map((issue) => (
                  <li key={issue}>• {issue}</li>
                ))}
              </ul>
            )}
          </>
        ) : (
          <div className="space-y-3 text-xs text-zinc-500">
            <div className="flex items-start gap-2.5 rounded-lg border border-dashed border-zinc-300 p-3 dark:border-zinc-700">
              <MousePointerClick className="size-4 shrink-0" />
              <span>Select a task to edit it. Drag from a task's right handle onto another task to make it a dependency; connections that would form a cycle are refused.</span>
            </div>
            <p>
              <kbd className="rounded border border-zinc-200 px-1 font-sans dark:border-zinc-700">Backspace</kbd> deletes the selected task or edge.
            </p>
            <p className="tabular-nums">
              {tasks.length} task{tasks.length === 1 ? '' : 's'} · {edges.length} dependenc{edges.length === 1 ? 'y' : 'ies'}
            </p>
          </div>
        )}
      </aside>
    </div>
  )
}
