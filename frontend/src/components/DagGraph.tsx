import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  Position,
  ReactFlow,
  type Edge,
  type Node,
  type NodeProps,
  useNodesInitialized,
  useReactFlow,
  useViewportStore,
} from '@xyflow/react'
import { useEffect, useMemo } from 'react'
import type { TaskStatus } from '../api'
import { cn, layoutDag, TASK_STATUS, TONES } from '../lib'
import { useTheme } from '../lib'

export type GraphTask = {
  key: string
  handlerType: string
  dependsOn: string[]
  status?: TaskStatus
  attemptCount?: number
  maxAttempts?: number | null
}

type TaskNodeData = { task: GraphTask }
type TaskNode = Node<TaskNodeData, 'task'>

function TaskNodeView({ data, selected }: NodeProps<TaskNode>) {
  const { task } = data
  const meta = task.status ? TASK_STATUS[task.status] : undefined
  const tone = TONES[meta?.tone ?? 'slate']
  const Icon = meta?.icon
  return (
    <div
      className={cn(
        'w-56 rounded-xl border-l-4 bg-white px-3.5 py-3 shadow-sm ring-1 transition-all dark:bg-zinc-900',
        tone.border,
        selected ? 'ring-2 ring-indigo-500' : 'ring-zinc-200 dark:ring-zinc-800',
        task.status === 'SKIPPED' && 'opacity-60',
      )}
    >
      <Handle type="target" position={Position.Left} className="!size-2 !border-0 !bg-zinc-400 dark:!bg-zinc-600" />
      <div className="flex items-center justify-between gap-2">
        <span className="truncate font-mono text-[13px] font-semibold text-zinc-900 dark:text-zinc-100">{task.key}</span>
        {Icon && (
          <span className={cn('flex size-6 shrink-0 items-center justify-center rounded-full', tone.text, meta.live && 'animate-pulse-ring')}>
            <Icon className={cn('size-4', task.status === 'RUNNING' && 'animate-spin')} />
          </span>
        )}
      </div>
      <div className="mt-1.5 flex items-center justify-between gap-2 text-[11px] text-zinc-500">
        <span className="truncate rounded bg-zinc-100 px-1.5 py-0.5 font-mono dark:bg-zinc-800">{task.handlerType}</span>
        {meta ? (
          <span className={cn('font-medium', tone.text)}>{meta.label}</span>
        ) : (
          task.maxAttempts != null && <span>max {task.maxAttempts} attempts</span>
        )}
      </div>
      {task.attemptCount !== undefined && task.maxAttempts != null && (
        <div className="mt-2 flex gap-1" title={`Attempt ${task.attemptCount} of ${task.maxAttempts}`}>
          {Array.from({ length: Math.min(task.maxAttempts, 10) }, (_, i) => (
            <span
              key={i}
              className={cn(
                'h-1 flex-1 rounded-full',
                i < task.attemptCount! ? (i === task.attemptCount! - 1 ? tone.bar : 'bg-zinc-400 dark:bg-zinc-600') : 'bg-zinc-200 dark:bg-zinc-800',
              )}
            />
          ))}
        </div>
      )}
      <Handle type="source" position={Position.Right} className="!size-2 !border-0 !bg-zinc-400 dark:!bg-zinc-600" />
    </div>
  )
}

const nodeTypes = { task: TaskNodeView }

const ACTIVE: ReadonlySet<TaskStatus | undefined> = new Set(['READY', 'DISPATCHED', 'RUNNING', 'RETRY_WAIT'])
const FIT = { padding: '5%', maxZoom: 1.1 } as const

/** The built-in fitView runs once on mount; re-fit when the pane resizes or a different DAG is shown. */
function KeepFitted({ shape }: { shape: string }) {
  const { fitView } = useReactFlow()
  const width = useViewportStore((state) => state.width)
  const height = useViewportStore((state) => state.height)
  const initialized = useNodesInitialized()
  useEffect(() => {
    if (initialized) void fitView(FIT)
  }, [fitView, width, height, initialized, shape])
  return null
}

/** Read-only DAG; edges out of succeeded tasks turn green and edges into active tasks animate. */
export function DagGraph({
  tasks,
  selectedKey,
  onSelect,
  className,
}: {
  tasks: GraphTask[]
  selectedKey?: string
  onSelect?: (key: string | undefined) => void
  className?: string
}) {
  const { theme } = useTheme()
  const positions = useMemo(() => layoutDag(tasks), [tasks])

  const nodes = useMemo<TaskNode[]>(
    () =>
      tasks.map((task) => ({
        id: task.key,
        type: 'task',
        position: positions.get(task.key) ?? { x: 0, y: 0 },
        data: { task },
        selected: task.key === selectedKey,
        draggable: false,
        connectable: false,
      })),
    [tasks, positions, selectedKey],
  )

  const edges = useMemo<Edge[]>(() => {
    const status = new Map(tasks.map((task) => [task.key, task.status]))
    return tasks.flatMap((task) =>
      task.dependsOn.map((dep) => {
        const done = status.get(dep) === 'SUCCEEDED'
        const color = done ? '#10b981' : theme === 'dark' ? '#52525b' : '#a1a1aa'
        return {
          id: `${dep}->${task.key}`,
          source: dep,
          target: task.key,
          type: 'smoothstep',
          animated: done && ACTIVE.has(task.status),
          style: { stroke: color, strokeWidth: 1.75 },
          markerEnd: { type: MarkerType.ArrowClosed, color, width: 16, height: 16 },
        }
      }),
    )
  }, [tasks, theme])

  return (
    <div className={cn('h-full w-full', className)}>
      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={nodeTypes}
        fitView
        fitViewOptions={FIT}
        minZoom={0.2}
        nodesDraggable={false}
        nodesConnectable={false}
        onNodeClick={(_, node) => onSelect?.(node.id === selectedKey ? undefined : node.id)}
        onPaneClick={() => onSelect?.(undefined)}
        proOptions={{ hideAttribution: true }}
        style={{ background: 'transparent' }}
      >
        <Background variant={BackgroundVariant.Dots} gap={18} size={1} color={theme === 'dark' ? '#27272a' : '#d4d4d8'} />
        <Controls showInteractive={false} position="bottom-right" />
        <KeepFitted shape={tasks.map((task) => task.key).join()} />
      </ReactFlow>
    </div>
  )
}
