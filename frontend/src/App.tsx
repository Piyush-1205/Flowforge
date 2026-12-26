import { lazy, Suspense, type ReactNode } from 'react'
import { SearchX } from 'lucide-react'
import { BrowserRouter, Link, Route, Routes } from 'react-router-dom'
import { useSignedIn } from './api'
import { Layout } from './components/Layout'
import { Card, EmptyState, Skeleton } from './components/ui'
import { SignIn } from './pages/SignIn'

// Pages load on demand so the graph library is only fetched by pages that draw graphs.
const Overview = lazy(() => import('./pages/Overview').then((m) => ({ default: m.Overview })))
const Executions = lazy(() => import('./pages/Executions').then((m) => ({ default: m.Executions })))
const ExecutionDetail = lazy(() => import('./pages/ExecutionDetail').then((m) => ({ default: m.ExecutionDetail })))
const Insights = lazy(() => import('./pages/Insights').then((m) => ({ default: m.Insights })))
const Workflows = lazy(() => import('./pages/Workflows').then((m) => ({ default: m.Workflows })))
const FailedTasks = lazy(() => import('./pages/FailedTasks').then((m) => ({ default: m.FailedTasks })))
const AuditLog = lazy(() => import('./pages/AuditLog').then((m) => ({ default: m.AuditLog })))

const page = (element: ReactNode) => <Suspense fallback={<Skeleton className="h-96" />}>{element}</Suspense>

export function App() {
  if (!useSignedIn()) return <SignIn />
  return (
    <BrowserRouter>
      <Routes>
        <Route element={<Layout />}>
          <Route index element={page(<Overview />)} />
          <Route path="executions" element={page(<Executions />)} />
          <Route path="executions/:id" element={page(<ExecutionDetail />)} />
          <Route path="insights" element={page(<Insights />)} />
          <Route path="workflows" element={page(<Workflows />)} />
          <Route path="failed" element={page(<FailedTasks />)} />
          <Route path="audit" element={page(<AuditLog />)} />
          <Route
            path="*"
            element={
              <Card>
                <EmptyState
                  icon={SearchX}
                  title="Page not found"
                  description="This address does not match any console page."
                  action={<Link to="/" className="text-sm font-medium text-indigo-600 hover:underline dark:text-indigo-400">Back to overview</Link>}
                />
              </Card>
            }
          />
        </Route>
      </Routes>
    </BrowserRouter>
  )
}
