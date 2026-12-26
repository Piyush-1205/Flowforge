import { useQueryClient } from '@tanstack/react-query'
import { LogIn } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { ApiError, sessionExpired, signIn } from '../api'
import { Button, Card, Field, inputClass } from '../components/ui'

export function SignIn() {
  const client = useQueryClient()
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState(() => (sessionExpired() ? 'Your session ended: the control plane no longer accepts these credentials.' : undefined))
  const [pending, setPending] = useState(false)

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setPending(true)
    setError(undefined)
    try {
      client.clear()
      await signIn(username.trim(), password)
    } catch (failure) {
      setError(failure instanceof ApiError && failure.status === 401 ? 'Incorrect username or password.' : 'Control plane unreachable.')
    } finally {
      setPending(false)
    }
  }

  return (
    <div className="flex min-h-screen items-center justify-center px-4">
      <div className="w-full max-w-sm">
        <div className="mb-6 flex items-center justify-center gap-2.5">
          <img src="/favicon.svg" alt="" className="size-8" />
          <div>
            <p className="text-base font-semibold tracking-tight">FlowForge</p>
            <p className="text-xs text-zinc-500">Workflow console</p>
          </div>
        </div>
        <Card title="Sign in" description="Use your FlowForge account.">
          <form onSubmit={submit} className="space-y-4 px-5 py-5">
            <Field label="Username">
              <input className={inputClass} autoComplete="username" autoFocus required value={username} onChange={(e) => setUsername(e.target.value)} />
            </Field>
            <Field label="Password">
              <input className={inputClass} type="password" autoComplete="current-password" required value={password} onChange={(e) => setPassword(e.target.value)} />
            </Field>
            {error && <p role="alert" className="text-sm text-rose-600 dark:text-rose-400">{error}</p>}
            <Button type="submit" variant="primary" icon={LogIn} loading={pending} className="w-full">
              Sign in
            </Button>
          </form>
        </Card>
      </div>
    </div>
  )
}
