import { Braces, Play, RefreshCw, Upload, WandSparkles, Workflow } from 'lucide-react'
import { useMemo, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { toast } from 'sonner'
import {
  ApiError,
  useHandlerTypes,
  usePermissions,
  usePublishWorkflow,
  useSubmitExecution,
  useWorkflows,
  type Json,
  type WorkflowDefinition,
} from '../api'
import { DagBuilder } from '../components/DagBuilder'
import { DagGraph } from '../components/DagGraph'
import { Button, Card, EmptyState, Field, inputClass, JsonView, Modal, PageHeader, rowClass, Segmented, Skeleton, tableClass, tdClass, textareaClass, thClass } from '../components/ui'
import { cn, formatDuration, parseDefinition, validateDefinition } from '../lib'

const TEMPLATES: { label: string; description: string; definition: Omit<WorkflowDefinition, 'version'>; input: Json }[] = [
  {
    label: 'Order pipeline',
    description: 'Diamond fan-out / fan-in using the echo handler',
    input: { orderId: 42, amount: 99.5 },
    definition: {
      name: 'order-pipeline',
      timeoutSeconds: null,
      tasks: [
        { key: 'validate', handlerType: 'echo', dependsOn: [], maxAttempts: null, timeoutSeconds: null },
        { key: 'reserve-inventory', handlerType: 'echo', dependsOn: ['validate'], maxAttempts: null, timeoutSeconds: null },
        { key: 'charge-payment', handlerType: 'echo', dependsOn: ['validate'], maxAttempts: null, timeoutSeconds: null },
        { key: 'ship', handlerType: 'echo', dependsOn: ['reserve-inventory', 'charge-payment'], maxAttempts: null, timeoutSeconds: null },
      ],
    },
  },
  {
    label: 'Flaky ETL',
    description: 'Retries with backoff on transient failures (demo profile)',
    input: { delayMs: 1500, failureRate: 0.5 },
    definition: {
      name: 'flaky-etl',
      timeoutSeconds: 600,
      tasks: [
        { key: 'extract', handlerType: 'delay', dependsOn: [], maxAttempts: null, timeoutSeconds: 60 },
        { key: 'clean', handlerType: 'chaos', dependsOn: ['extract'], maxAttempts: 5, timeoutSeconds: null },
        { key: 'enrich', handlerType: 'chaos', dependsOn: ['extract'], maxAttempts: 5, timeoutSeconds: null },
        { key: 'dedupe', handlerType: 'chaos', dependsOn: ['extract'], maxAttempts: 5, timeoutSeconds: null },
        { key: 'load', handlerType: 'delay', dependsOn: ['clean', 'enrich', 'dedupe'], maxAttempts: null, timeoutSeconds: 60 },
        { key: 'notify', handlerType: 'echo', dependsOn: ['load'], maxAttempts: null, timeoutSeconds: null },
      ],
    },
  },
  {
    label: 'Long-running batch',
    description: 'Slow tasks you can cancel mid-flight (demo profile)',
    input: { delayMs: 20000 },
    definition: {
      name: 'nightly-batch',
      timeoutSeconds: 300,
      tasks: [
        { key: 'prepare', handlerType: 'echo', dependsOn: [], maxAttempts: null, timeoutSeconds: null },
        { key: 'crunch-a', handlerType: 'delay', dependsOn: ['prepare'], maxAttempts: 2, timeoutSeconds: 120 },
        { key: 'crunch-b', handlerType: 'delay', dependsOn: ['prepare'], maxAttempts: 2, timeoutSeconds: 120 },
        { key: 'report', handlerType: 'echo', dependsOn: ['crunch-a', 'crunch-b'], maxAttempts: null, timeoutSeconds: null },
      ],
    },
  },
]

export function Workflows() {
  const [params, setParams] = useSearchParams()
  const workflows = useWorkflows()
  const [seedState, setPublishSeed] = useState<WorkflowDefinition | 'blank'>()
  const [running, setRunning] = useState<WorkflowDefinition>()
  const { canPublish, canOperate } = usePermissions()
  const publishSeed = canPublish ? (seedState ?? (params.has('publish') ? 'blank' : undefined)) : undefined
  const closePublish = () => {
    setPublishSeed(undefined)
    if (params.has('publish')) {
      const next = new URLSearchParams(params)
      next.delete('publish')
      setParams(next, { replace: true })
    }
  }

  const groups = useMemo(() => {
    const byName = new Map<string, WorkflowDefinition[]>()
    for (const definition of workflows.data ?? []) byName.set(definition.name, [...(byName.get(definition.name) ?? []), definition])
    return [...byName.entries()]
  }, [workflows.data])

  const selectedName = params.get('name') ?? groups[0]?.[0]
  const versions = groups.find(([name]) => name === selectedName)?.[1] ?? []
  const selected = versions.find((definition) => String(definition.version) === params.get('version')) ?? versions[0]
  const choose = (definition: WorkflowDefinition) => setParams({ name: definition.name, version: String(definition.version) }, { replace: true })
  const nextVersion = (name: string) => Math.max(0, ...(workflows.data ?? []).filter((d) => d.name === name).map((d) => d.version)) + 1

  return (
    <>
      <PageHeader
        title="Workflows"
        description="Immutable, versioned DAG definitions. Publishing a change creates a new version."
        actions={
          canPublish && (
            <Button variant="primary" icon={Upload} onClick={() => setPublishSeed('blank')}>
              Publish definition
            </Button>
          )
        }
      />

      {workflows.data?.length === 0 ? (
        <Card>
          <EmptyState
            icon={Workflow}
            title="No workflow definitions"
            description={
              canPublish
                ? 'Publish your first DAG. Start from a template to see fan-out, retries and cancellation in action.'
                : 'A workflow author has not published any definitions yet.'
            }
            action={canPublish && <Button variant="primary" icon={WandSparkles} onClick={() => setPublishSeed('blank')}>Start from a template</Button>}
          />
        </Card>
      ) : (
        <div className="grid gap-4 lg:grid-cols-[280px_minmax(0,1fr)]">
          <Card title="Definitions" bodyClassName="max-h-[70vh] overflow-y-auto p-2">
            {!workflows.data
              ? [0, 1, 2].map((i) => <Skeleton key={i} className="m-2 h-12" />)
              : groups.map(([name, defs]) => (
                  <div key={name} className="mb-1">
                    <p className="truncate px-3 pt-2 pb-1 text-xs font-semibold text-zinc-900 dark:text-zinc-100">{name}</p>
                    {defs.map((definition) => (
                      <button
                        key={definition.version}
                        onClick={() => choose(definition)}
                        className={cn(
                          'flex w-full items-center justify-between rounded-lg px-3 py-1.5 text-left text-xs transition',
                          selected === definition ? 'bg-indigo-500/10 text-indigo-700 dark:text-indigo-300' : 'text-zinc-600 hover:bg-zinc-100 dark:text-zinc-400 dark:hover:bg-zinc-800/60',
                        )}
                      >
                        <span>Version {definition.version}</span>
                        <span className="text-zinc-500">{definition.tasks.length} tasks</span>
                      </button>
                    ))}
                  </div>
                ))}
          </Card>

          {selected ? (
            <DefinitionDetail
              key={`${selected.name}@${selected.version}`}
              definition={selected}
              onRun={canOperate ? () => setRunning(selected) : undefined}
              onNewVersion={canPublish ? () => setPublishSeed({ ...selected, version: nextVersion(selected.name) }) : undefined}
            />
          ) : (
            <Skeleton className="h-[600px]" />
          )}
        </div>
      )}

      {publishSeed && (
        <PublishDialog
          seed={publishSeed === 'blank' ? undefined : publishSeed}
          nextVersion={nextVersion}
          onClose={closePublish}
          onPublished={(definition) => {
            setPublishSeed(undefined)
            choose(definition)
          }}
        />
      )}
      {running && <RunDialog definition={running} onClose={() => setRunning(undefined)} />}
    </>
  )
}

/** `onRun` and `onNewVersion` are omitted when the user's role does not allow them. */
function DefinitionDetail({ definition, onRun, onNewVersion }: { definition: WorkflowDefinition; onRun?: () => void; onNewVersion?: () => void }) {
  const [showJson, setShowJson] = useState(false)
  return (
    <div className="min-w-0 space-y-4">
      <Card
        title={
          <span className="flex items-center gap-2 text-base">
            {definition.name}
            <span className="rounded-md bg-zinc-100 px-2 py-0.5 text-xs font-medium text-zinc-600 dark:bg-zinc-800 dark:text-zinc-400">v{definition.version}</span>
          </span>
        }
        description={`${definition.tasks.length} tasks · workflow timeout ${definition.timeoutSeconds ? formatDuration(definition.timeoutSeconds * 1000) : 'none'}`}
        actions={
          <>
            <Button size="sm" icon={Braces} onClick={() => setShowJson((v) => !v)}>
              {showJson ? 'Graph' : 'JSON'}
            </Button>
            {onNewVersion && (
              <Button size="sm" icon={Upload} onClick={onNewVersion}>
                New version
              </Button>
            )}
            {onRun && (
              <Button size="sm" variant="primary" icon={Play} onClick={onRun}>
                Run
              </Button>
            )}
          </>
        }
        bodyClassName={showJson ? 'p-5' : 'h-[420px]'}
      >
        {showJson ? <JsonView value={definition} /> : <DagGraph tasks={definition.tasks} />}
      </Card>
      <Card title="Tasks">
        <div className="overflow-x-auto">
          <table className={tableClass}>
            <thead>
              <tr>
                <th className={thClass}>Key</th>
                <th className={thClass}>Handler</th>
                <th className={thClass}>Depends on</th>
                <th className={thClass}>Max attempts</th>
                <th className={thClass}>Timeout</th>
              </tr>
            </thead>
            <tbody>
              {definition.tasks.map((task) => (
                <tr key={task.key} className={rowClass}>
                  <td className={cn(tdClass, 'font-mono text-xs font-medium')}>{task.key}</td>
                  <td className={tdClass}>
                    <span className="rounded bg-zinc-100 px-1.5 py-0.5 font-mono text-xs dark:bg-zinc-800">{task.handlerType}</span>
                  </td>
                  <td className={cn(tdClass, 'font-mono text-xs text-zinc-500')}>{task.dependsOn.length ? task.dependsOn.join(', ') : '—'}</td>
                  <td className={cn(tdClass, 'text-xs tabular-nums')}>{task.maxAttempts ?? <span className="text-zinc-500">default</span>}</td>
                  <td className={cn(tdClass, 'text-xs tabular-nums')}>
                    {task.timeoutSeconds ? formatDuration(task.timeoutSeconds * 1000) : <span className="text-zinc-500">default</span>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </Card>
    </div>
  )
}

function PublishDialog({
  seed,
  nextVersion,
  onClose,
  onPublished,
}: {
  seed?: WorkflowDefinition
  nextVersion: (name: string) => number
  onClose: () => void
  onPublished: (definition: WorkflowDefinition) => void
}) {
  const initial = seed ?? { ...TEMPLATES[0].definition, version: nextVersion(TEMPLATES[0].definition.name) }
  // The JSON text is the single source of truth; the visual builder edits it through the parsed definition.
  const [text, setText] = useState(() => JSON.stringify(initial, null, 2))
  const [mode, setMode] = useState<'visual' | 'json'>('visual')
  const [serverErrors, setServerErrors] = useState<string[]>([])
  const publish = usePublishWorkflow()
  const handlerTypes = useHandlerTypes()
  const parsed = useMemo(() => parseDefinition(text), [text])
  const issues = useMemo(() => parsed.definition && validateDefinition(parsed.definition, handlerTypes.data), [parsed.definition, handlerTypes.data])
  const unknownHandlers = [...new Set(parsed.definition?.tasks.map((task) => task.handlerType))].filter(
    (type) => handlerTypes.data && !handlerTypes.data.includes(type),
  )
  const edit = (definition: WorkflowDefinition) => {
    setServerErrors([])
    setText(JSON.stringify(definition, null, 2))
  }

  const submit = () => {
    if (!parsed.definition || issues?.errors.length) return
    setServerErrors([])
    publish.mutate(parsed.definition, {
      onSuccess: (definition) => {
        toast.success(`Published ${definition.name} v${definition.version}`)
        onPublished(definition)
      },
      onError: (error) => setServerErrors(error instanceof ApiError && error.errors.length ? error.errors : [error.message]),
    })
  }

  return (
    <Modal
      open
      wide="xl"
      onClose={onClose}
      title="Publish workflow definition"
      description="Checked as you edit and again by the control plane: unique keys, known dependencies, registered handlers and no cycles."
      footer={
        <>
          <span className="mr-auto self-center text-xs text-zinc-500" role="status">
            {!parsed.definition ? 'Fix the JSON to continue' : issues?.errors.length ? `${issues.errors.length} issue${issues.errors.length === 1 ? '' : 's'} to fix` : 'Ready to publish'}
          </span>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" icon={Upload} loading={publish.isPending} disabled={!parsed.definition || !!issues?.errors.length} onClick={submit}>
            Publish
          </Button>
        </>
      }
    >
      {!seed && (
        <div className="mb-4 grid gap-2 sm:grid-cols-3">
          {TEMPLATES.map((template) => (
            <button
              key={template.label}
              onClick={() => edit({ ...template.definition, version: nextVersion(template.definition.name) })}
              className="rounded-lg border border-zinc-200 p-3 text-left transition hover:border-indigo-400 hover:bg-indigo-500/5 dark:border-zinc-800"
            >
              <p className="flex items-center gap-1.5 text-xs font-semibold">
                <WandSparkles className="size-3.5 text-indigo-500" /> {template.label}
              </p>
              <p className="mt-1 text-[11px] text-zinc-500">{template.description}</p>
            </button>
          ))}
        </div>
      )}
      <div className="mb-4 flex flex-wrap items-end gap-3">
        <Segmented
          label="Editor"
          value={mode}
          onChange={setMode}
          options={[
            { value: 'visual', label: 'Visual', disabled: !parsed.definition },
            { value: 'json', label: 'JSON' },
          ]}
        />
        {parsed.definition && (
          <div className="ml-auto grid grid-cols-[minmax(0,14rem)_5rem_8rem] gap-2">
            <Field label="Name">
              <input value={parsed.definition.name} onChange={(event) => edit({ ...parsed.definition!, name: event.target.value })} className={cn(inputClass, 'h-8 font-mono text-xs')} spellCheck={false} />
            </Field>
            <Field label="Version">
              <input type="number" min={1} value={parsed.definition.version} onChange={(event) => edit({ ...parsed.definition!, version: Number(event.target.value) })} className={cn(inputClass, 'h-8 text-xs tabular-nums')} />
            </Field>
            <Field label="Timeout (s)">
              <input
                type="number"
                min={1}
                placeholder="none"
                value={parsed.definition.timeoutSeconds ?? ''}
                onChange={(event) => edit({ ...parsed.definition!, timeoutSeconds: event.target.value === '' ? null : Number(event.target.value) })}
                className={cn(inputClass, 'h-8 text-xs tabular-nums')}
              />
            </Field>
          </div>
        )}
      </div>
      {mode === 'visual' && parsed.definition && issues ? (
        <DagBuilder definition={parsed.definition} onChange={edit} handlerTypes={handlerTypes.data ?? []} issues={issues} />
      ) : (
        <div className="grid gap-4 md:grid-cols-2">
          <textarea
            aria-label="Definition JSON"
            value={text}
            onChange={(event) => setText(event.target.value)}
            spellCheck={false}
            className={cn(textareaClass, 'h-[460px] resize-none', !parsed.definition && 'border-rose-500/60')}
          />
          <div className="h-[460px] overflow-hidden rounded-lg border border-zinc-200 dark:border-zinc-800">
            {parsed.definition ? <DagGraph tasks={parsed.definition.tasks} /> : <p className="p-4 font-mono text-xs text-rose-500">{parsed.error}</p>}
          </div>
        </div>
      )}
      {issues && issues.errors.length > 0 && (
        <ul aria-label="Definition issues" className="mt-3 max-h-28 space-y-1 overflow-y-auto rounded-lg border border-amber-500/30 bg-amber-500/5 p-3 text-xs text-amber-700 dark:text-amber-400">
          {issues.errors.map((error) => (
            <li key={error}>• {error}</li>
          ))}
        </ul>
      )}
      {unknownHandlers.length > 0 && (
        <p className="mt-3 text-xs text-amber-600 dark:text-amber-400">
          Not registered on this control plane: {unknownHandlers.join(', ')}. Available: {handlerTypes.data?.join(', ')}.
          {unknownHandlers.some((type) => type === 'delay' || type === 'chaos') && ' Start the backend with the demo profile to enable them.'}
        </p>
      )}
      {serverErrors.length > 0 && (
        <ul className="mt-3 space-y-1 rounded-lg border border-rose-500/30 bg-rose-500/5 p-3 text-xs text-rose-600 dark:text-rose-400">
          {serverErrors.map((error) => (
            <li key={error}>• {error}</li>
          ))}
        </ul>
      )}
    </Modal>
  )
}

/** Also used by the execution view's "Run again", which passes the earlier run's input. */
export function RunDialog({
  definition,
  initialInput,
  onClose,
}: {
  definition: { name: string; version: number; tasks: { handlerType: string }[] }
  initialInput?: Json
  onClose: () => void
}) {
  const navigate = useNavigate()
  const submit = useSubmitExecution()
  const template = TEMPLATES.find((t) => t.definition.name === definition.name)
  const [input, setInput] = useState(() => JSON.stringify(initialInput ?? template?.input ?? {}, null, 2))
  const [idempotencyKey, setIdempotencyKey] = useState<string>(() => crypto.randomUUID())
  const [error, setError] = useState<string>()

  const run = () => {
    let parsedInput: Json
    try {
      parsedInput = JSON.parse(input)
      if (typeof parsedInput !== 'object' || parsedInput === null || Array.isArray(parsedInput)) throw new Error('Input must be a JSON object')
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Invalid JSON')
      return
    }
    setError(undefined)
    submit.mutate(
      { workflowName: definition.name, version: definition.version, input: parsedInput, idempotencyKey },
      {
        onSuccess: ({ execution, created }) => {
          if (created) toast.success('Execution started')
          else toast.info('Replayed existing execution', { description: 'The same Idempotency-Key and input were already submitted.' })
          navigate(`/executions/${execution.id}`)
        },
        onError: (e) => setError(e.message),
      },
    )
  }

  return (
    <Modal
      open
      onClose={onClose}
      title={`Run ${definition.name} v${definition.version}`}
      description="Submits a new execution. Root tasks become READY in the same transaction."
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" icon={Play} loading={submit.isPending} onClick={run}>
            Start execution
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <Field label="Input (JSON object, max 64 KB)" hint={definition.tasks.some((t) => t.handlerType === 'delay' || t.handlerType === 'chaos') ? 'Demo handlers read delayMs and failureRate from the input.' : undefined}>
          <textarea aria-label="Input JSON" value={input} onChange={(event) => setInput(event.target.value)} spellCheck={false} className={cn(textareaClass, 'h-40 resize-y')} />
        </Field>
        {input.includes('"***"') && (
          <p className="rounded-lg border border-amber-500/30 bg-amber-500/5 p-3 text-xs text-amber-700 dark:text-amber-400">
            The API returns secret-looking fields as "***". Re-enter their real values, or the new run receives the mask literally.
          </p>
        )}
        <Field label="Idempotency-Key" hint="Resubmitting with the same key and input returns the original execution instead of starting a duplicate.">
          <div className="flex gap-2">
            <input value={idempotencyKey} onChange={(event) => setIdempotencyKey(event.target.value)} maxLength={200} className={cn(inputClass, 'font-mono text-xs')} />
            <Button icon={RefreshCw} title="New key" onClick={() => setIdempotencyKey(crypto.randomUUID())} />
          </div>
        </Field>
        {error && <p className="rounded-lg border border-rose-500/30 bg-rose-500/5 p-3 text-xs text-rose-600 dark:text-rose-400">{error}</p>}
      </div>
    </Modal>
  )
}
