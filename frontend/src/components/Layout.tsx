import { useQueryClient } from '@tanstack/react-query'
import { Command } from 'cmdk'
import {
  ArrowRight,
  BookOpen,
  ChartLine,
  ChartNoAxesCombined,
  ExternalLink,
  Inbox,
  Keyboard,
  LayoutDashboard,
  ListChecks,
  LogOut,
  Menu,
  Moon,
  ScrollText,
  Search,
  Sun,
  Upload,
  Workflow,
  X,
  type LucideIcon,
} from 'lucide-react'
import { useEffect, useRef, useState, type ReactNode } from 'react'
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom'
import { Toaster } from 'sonner'
import { signOut, useMe, usePermissions, useStats, type ExecutionSummary } from '../api'
import { cn, isTyping, LINKS, shortId, UUID_PATTERN, WORKFLOW_STATUS } from '../lib'
import { useTheme } from '../lib'
import { ErrorBoundary, Modal } from './ui'

type NavItem = { to: string; label: string; icon: LucideIcon; key: string }

const NAV: NavItem[] = [
  { to: '/', label: 'Overview', icon: LayoutDashboard, key: 'o' },
  { to: '/executions', label: 'Executions', icon: ListChecks, key: 'e' },
  { to: '/insights', label: 'Insights', icon: ChartLine, key: 'i' },
  { to: '/workflows', label: 'Workflows', icon: Workflow, key: 'w' },
  { to: '/failed', label: 'Failed tasks', icon: Inbox, key: 'f' },
]

const AUDIT_NAV: NavItem = { to: '/audit', label: 'Audit log', icon: ScrollText, key: 'a' }

const EXTERNAL: { href: string; label: string; icon: LucideIcon }[] = [
  { href: LINKS.grafana + '/d/flowforge', label: 'Grafana dashboard', icon: ChartNoAxesCombined },
  { href: LINKS.jaeger, label: 'Jaeger traces', icon: Search },
  { href: LINKS.swagger, label: 'API reference', icon: BookOpen },
]

/** Navigation for the signed-in user; the audit log is listed for admins only. */
function useNav() {
  const { canAudit } = usePermissions()
  return canAudit ? [...NAV, AUDIT_NAV] : NAV
}

export function Layout() {
  const [paletteOpen, setPaletteOpen] = useState(false)
  const [helpOpen, setHelpOpen] = useState(false)
  // Remembers the page it was opened on, so navigating closes it.
  const [drawerPath, setDrawerPath] = useState<string>()
  const { theme, toggle } = useTheme()
  const stats = useStats()
  const reachable = !stats.isError
  const nav = useNav()
  const me = useMe()
  const navigate = useNavigate()
  const location = useLocation()
  const pendingG = useRef(0)

  const drawerOpen = drawerPath === location.pathname

  // ⌘K palette, "/" search, "?" help, and "g" followed by a page letter (within a second) to jump there.
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        setPaletteOpen((open) => !open)
        return
      }
      if (event.metaKey || event.ctrlKey || event.altKey || isTyping(event) || document.querySelector('[aria-modal="true"],[cmdk-dialog]')) return
      if (Date.now() - pendingG.current < 1000) {
        pendingG.current = 0
        const target = nav.find((item) => item.key === event.key)
        if (target) {
          event.preventDefault()
          navigate(target.to)
        }
        return
      }
      if (event.key === 'g') pendingG.current = Date.now()
      else if (event.key === '/') {
        event.preventDefault()
        setPaletteOpen(true)
      } else if (event.key === '?') setHelpOpen(true)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [nav, navigate])

  const sidebar = (
    <>
      <div className="flex h-16 items-center gap-2.5 px-5">
        <img src="/favicon.svg" alt="" className="size-7" />
        <div>
          <p className="text-sm font-semibold tracking-tight">FlowForge</p>
          <p className="text-[11px] text-zinc-500">Workflow console</p>
        </div>
      </div>
      <nav aria-label="Main" className="flex-1 space-y-0.5 overflow-y-auto px-3 py-2">
        {nav.map(({ to, label, icon: Icon, key }) => (
          <NavLink
            key={to}
            to={to}
            end={to === '/'}
            className={({ isActive }) =>
              cn(
                'group flex items-center gap-3 rounded-lg px-3 py-2 text-sm font-medium transition-colors',
                isActive
                  ? 'bg-indigo-500/10 text-indigo-700 dark:text-indigo-300'
                  : 'text-zinc-600 hover:bg-zinc-100 hover:text-zinc-900 dark:text-zinc-400 dark:hover:bg-zinc-900 dark:hover:text-zinc-100',
              )
            }
          >
            <Icon className="size-4" />
            {label}
            {to === '/failed' && !!stats.data?.FAILED ? (
              <span className="ml-auto rounded-full bg-rose-500/15 px-1.5 text-[11px] text-rose-600 tabular-nums dark:text-rose-400">{stats.data.FAILED}</span>
            ) : (
              <kbd aria-hidden className="ml-auto hidden font-sans text-[10px] text-zinc-400 opacity-0 transition group-hover:opacity-100 lg:block">
                g {key}
              </kbd>
            )}
          </NavLink>
        ))}
        <p className="px-3 pt-5 pb-1 text-[11px] font-medium tracking-wider text-zinc-400 uppercase">Observability</p>
        {EXTERNAL.map(({ href, label, icon: Icon }) => (
          <a
            key={href}
            href={href}
            target="_blank"
            rel="noreferrer"
            className="group flex items-center gap-3 rounded-lg px-3 py-2 text-sm text-zinc-600 transition-colors hover:bg-zinc-100 hover:text-zinc-900 dark:text-zinc-400 dark:hover:bg-zinc-900 dark:hover:text-zinc-100"
          >
            <Icon className="size-4" />
            {label}
            <ExternalLink className="ml-auto size-3 opacity-0 transition group-hover:opacity-100" aria-hidden />
            <span className="sr-only">(opens in a new tab)</span>
          </a>
        ))}
      </nav>
      <div className="border-t border-zinc-200 p-4 dark:border-zinc-800/80">
        <div role="status" className="flex items-center gap-2 text-xs text-zinc-500">
          <span className={cn('size-2 rounded-full', reachable ? 'bg-emerald-500' : 'animate-pulse bg-rose-500')} />
          {reachable ? 'Control plane connected' : 'Control plane unreachable'}
        </div>
        <button onClick={() => setHelpOpen(true)} className="mt-3 flex items-center gap-2 text-xs text-zinc-500 hover:text-zinc-900 dark:hover:text-zinc-100">
          <Keyboard className="size-3.5" /> Keyboard shortcuts <kbd className="rounded border border-zinc-200 px-1 font-sans text-[10px] dark:border-zinc-700">?</kbd>
        </button>
      </div>
    </>
  )

  return (
    <div className="flex min-h-screen">
      <a href="#main" className="sr-only z-50 rounded-lg bg-indigo-600 px-4 py-2 text-sm text-white focus:not-sr-only focus:fixed focus:top-3 focus:left-3">
        Skip to content
      </a>
      <aside className="fixed inset-y-0 left-0 z-30 hidden w-60 flex-col border-r border-zinc-200 bg-white/80 backdrop-blur lg:flex dark:border-zinc-800/80 dark:bg-zinc-950/80">
        {sidebar}
      </aside>
      {drawerOpen && (
        <div className="fixed inset-0 z-40 lg:hidden" role="dialog" aria-modal="true" aria-label="Navigation">
          <div className="animate-fade-in absolute inset-0 bg-zinc-950/60 backdrop-blur-sm" onClick={() => setDrawerPath(undefined)} />
          <aside className="animate-slide-in relative flex h-full w-72 flex-col border-r border-zinc-200 bg-white dark:border-zinc-800 dark:bg-zinc-950">
            <button onClick={() => setDrawerPath(undefined)} aria-label="Close navigation" className="absolute top-4 right-3 rounded-lg p-2 text-zinc-500 hover:bg-zinc-100 dark:hover:bg-zinc-800">
              <X className="size-4" />
            </button>
            {sidebar}
          </aside>
        </div>
      )}

      <div className="flex min-w-0 flex-1 flex-col lg:pl-60">
        <header className="sticky top-0 z-20 flex h-16 items-center gap-3 border-b border-zinc-200 bg-zinc-50/80 px-4 backdrop-blur sm:px-8 dark:border-zinc-800/80 dark:bg-zinc-950/80">
          <button onClick={() => setDrawerPath(location.pathname)} aria-label="Open navigation" className="rounded-lg p-2 text-zinc-500 hover:bg-zinc-100 lg:hidden dark:hover:bg-zinc-800">
            <Menu className="size-5" />
          </button>
          <button
            onClick={() => setPaletteOpen(true)}
            className="flex h-9 w-full max-w-md items-center gap-2 rounded-lg border border-zinc-200 bg-white px-3 text-sm text-zinc-500 shadow-xs transition hover:border-zinc-300 dark:border-zinc-800 dark:bg-zinc-900 dark:hover:border-zinc-700"
          >
            <Search className="size-4" />
            <span className="flex-1 text-left">Search or jump to…</span>
            <kbd className="hidden rounded border border-zinc-200 px-1.5 font-sans text-[10px] sm:block dark:border-zinc-700">⌘K</kbd>
          </button>
          <div className="ml-auto flex items-center gap-1">
            {me.data && (
              <div className="mr-2 hidden text-right sm:block">
                <p className="text-xs font-medium text-zinc-800 dark:text-zinc-200">{me.data.username}</p>
                <p className="text-[11px] text-zinc-500">{me.data.roles.map((role) => role.replaceAll('_', ' ').toLowerCase()).join(', ')}</p>
              </div>
            )}
            <button
              onClick={toggle}
              title="Toggle theme"
              aria-label="Toggle theme"
              className="rounded-lg p-2 text-zinc-500 transition hover:bg-zinc-100 hover:text-zinc-900 dark:hover:bg-zinc-800 dark:hover:text-zinc-100"
            >
              {theme === 'dark' ? <Sun className="size-4" /> : <Moon className="size-4" />}
            </button>
            <button
              onClick={signOut}
              title="Sign out"
              aria-label="Sign out"
              className="rounded-lg p-2 text-zinc-500 transition hover:bg-zinc-100 hover:text-zinc-900 dark:hover:bg-zinc-800 dark:hover:text-zinc-100"
            >
              <LogOut className="size-4" />
            </button>
          </div>
        </header>
        <main id="main" tabIndex={-1} className="animate-fade-in mx-auto w-full max-w-[1400px] flex-1 px-4 py-8 outline-none sm:px-8" key={location.pathname}>
          <ErrorBoundary resetKey={location.pathname}>
            <Outlet />
          </ErrorBoundary>
        </main>
      </div>

      <CommandPalette open={paletteOpen} onOpenChange={setPaletteOpen} onHelp={() => setHelpOpen(true)} />
      <ShortcutsDialog open={helpOpen} onClose={() => setHelpOpen(false)} nav={nav} />
      <Toaster theme={theme} position="bottom-right" richColors closeButton />
    </div>
  )
}

const Key = ({ children }: { children: ReactNode }) => (
  <kbd className="inline-flex min-w-6 justify-center rounded-md border border-zinc-200 bg-zinc-50 px-1.5 py-0.5 font-sans text-[11px] font-medium text-zinc-700 shadow-xs dark:border-zinc-700 dark:bg-zinc-800 dark:text-zinc-200">
    {children}
  </kbd>
)

function ShortcutsDialog({ open, onClose, nav }: { open: boolean; onClose: () => void; nav: NavItem[] }) {
  const groups: { title: string; items: [string[], string][] }[] = [
    {
      title: 'General',
      items: [
        [['⌘', 'K'], 'Command palette'],
        [['/'], 'Search or jump to'],
        [['?'], 'This help'],
        [['Esc'], 'Close dialog'],
      ],
    },
    { title: 'Go to', items: nav.map(({ key, label }) => [['g', key], label]) },
    {
      title: 'Lists',
      items: [
        [['j', 'k'], 'Next / previous row'],
        [['Enter'], 'Open highlighted row'],
      ],
    },
  ]
  return (
    <Modal open={open} onClose={onClose} title="Keyboard shortcuts" wide>
      <div className="grid gap-6 sm:grid-cols-3">
        {groups.map((group) => (
          <section key={group.title}>
            <h3 className="mb-2 text-[11px] font-medium tracking-wider text-zinc-500 uppercase">{group.title}</h3>
            <dl className="space-y-2">
              {group.items.map(([keys, label]) => (
                <div key={label} className="flex items-center justify-between gap-3 text-sm">
                  <dt className="text-zinc-600 dark:text-zinc-300">{label}</dt>
                  <dd className="flex shrink-0 gap-1">
                    {keys.map((key) => (
                      <Key key={key}>{key}</Key>
                    ))}
                  </dd>
                </div>
              ))}
            </dl>
          </section>
        ))}
      </div>
    </Modal>
  )
}

function CommandPalette({ open, onOpenChange, onHelp }: { open: boolean; onOpenChange: (open: boolean) => void; onHelp: () => void }) {
  const navigate = useNavigate()
  const client = useQueryClient()
  const { toggle } = useTheme()
  const [search, setSearch] = useState('')
  const nav = useNav()
  const { canPublish } = usePermissions()

  const recent = client
    .getQueriesData<ExecutionSummary[]>({ queryKey: ['executions'] })
    .flatMap(([, data]) => data ?? [])
    .filter((execution, index, all) => all.findIndex((other) => other.id === execution.id) === index)
    .slice(0, 8)

  const go = (path: string) => {
    onOpenChange(false)
    setSearch('')
    navigate(path)
  }
  const trimmed = search.trim()

  return (
    <Command.Dialog
      open={open}
      onOpenChange={onOpenChange}
      label="Command palette"
      overlayClassName="fixed inset-0 z-50 bg-zinc-950/60 backdrop-blur-sm"
      contentClassName="fixed top-[15vh] left-1/2 z-50 w-[min(640px,92vw)] -translate-x-1/2 overflow-hidden rounded-2xl border border-zinc-200 bg-white shadow-2xl dark:border-zinc-800 dark:bg-zinc-900"
    >
      <div className="flex items-center gap-2 border-b border-zinc-200 px-4 dark:border-zinc-800">
        <Search className="size-4 text-zinc-400" />
        <Command.Input
          value={search}
          onValueChange={setSearch}
          placeholder="Type a command or paste an execution ID…"
          className="h-12 flex-1 bg-transparent text-sm outline-none placeholder:text-zinc-400"
        />
      </div>
      <Command.List className="max-h-[50vh] overflow-y-auto p-2">
        <Command.Empty className="py-8 text-center text-sm text-zinc-500">No matches.</Command.Empty>
        {UUID_PATTERN.test(trimmed) && (
          <PaletteGroup heading="Execution">
            <PaletteItem value={`open ${trimmed}`} icon={ArrowRight} onSelect={() => go(`/executions/${trimmed.toLowerCase()}`)}>
              Open execution <span className="font-mono text-xs">{shortId(trimmed)}</span>
            </PaletteItem>
          </PaletteGroup>
        )}
        <PaletteGroup heading="Navigate">
          {nav.map(({ to, label, icon }) => (
            <PaletteItem key={to} value={`go ${label}`} icon={icon} onSelect={() => go(to)}>
              {label}
            </PaletteItem>
          ))}
        </PaletteGroup>
        <PaletteGroup heading="Actions">
          {canPublish && (
            <PaletteItem value="publish workflow definition" icon={Upload} onSelect={() => go('/workflows?publish=1')}>
              Publish workflow definition
            </PaletteItem>
          )}
          <PaletteItem
            value="toggle theme dark light"
            icon={Moon}
            onSelect={() => {
              toggle()
              onOpenChange(false)
            }}
          >
            Toggle theme
          </PaletteItem>
          <PaletteItem
            value="keyboard shortcuts help"
            icon={Keyboard}
            onSelect={() => {
              onOpenChange(false)
              onHelp()
            }}
          >
            Keyboard shortcuts
          </PaletteItem>
          {EXTERNAL.map(({ href, label, icon }) => (
            <PaletteItem
              key={href}
              value={`open ${label}`}
              icon={icon}
              onSelect={() => {
                onOpenChange(false)
                window.open(href, '_blank', 'noreferrer')
              }}
            >
              Open {label}
            </PaletteItem>
          ))}
        </PaletteGroup>
        {recent.length > 0 && (
          <PaletteGroup heading="Recent executions">
            {recent.map((execution) => {
              const meta = WORKFLOW_STATUS[execution.status]
              return (
                <PaletteItem
                  key={execution.id}
                  value={`${execution.workflowName} ${execution.id} ${meta.label}`}
                  icon={meta.icon}
                  onSelect={() => go(`/executions/${execution.id}`)}
                >
                  <span className="flex-1 truncate">
                    {execution.workflowName} <span className="text-zinc-500">v{execution.workflowVersion}</span>
                  </span>
                  <span className="font-mono text-xs text-zinc-500">{shortId(execution.id)}</span>
                </PaletteItem>
              )
            })}
          </PaletteGroup>
        )}
      </Command.List>
    </Command.Dialog>
  )
}

function PaletteGroup({ heading, children }: { heading: string; children: ReactNode }) {
  return (
    <Command.Group
      heading={heading}
      className="mb-1 [&_[cmdk-group-heading]]:px-2 [&_[cmdk-group-heading]]:py-1.5 [&_[cmdk-group-heading]]:text-[11px] [&_[cmdk-group-heading]]:font-medium [&_[cmdk-group-heading]]:text-zinc-500"
    >
      {children}
    </Command.Group>
  )
}

function PaletteItem({ value, icon: Icon, onSelect, children }: { value: string; icon: LucideIcon; onSelect: () => void; children: ReactNode }) {
  return (
    <Command.Item
      value={value}
      onSelect={onSelect}
      className="flex cursor-pointer items-center gap-3 rounded-lg px-3 py-2 text-sm text-zinc-700 data-[selected=true]:bg-indigo-500/10 data-[selected=true]:text-indigo-700 dark:text-zinc-300 dark:data-[selected=true]:text-indigo-300"
    >
      <Icon className="size-4 shrink-0" />
      {children}
    </Command.Item>
  )
}
