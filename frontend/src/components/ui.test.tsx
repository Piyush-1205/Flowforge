import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { Timeline } from './Timeline'
import { attemptOutcome } from '../lib'
import { ErrorBoundary, Modal, Segmented } from './ui'

afterEach(cleanup)

describe('Segmented', () => {
  it('exposes a radio group and reports the picked option', () => {
    const onChange = vi.fn()
    render(<Segmented label="Window" value="1h" onChange={onChange} options={[{ value: '1h', label: '1h' }, { value: '24h', label: '24h' }, { value: '7d', label: '7d', disabled: true }]} />)
    expect(screen.getByRole('radio', { name: '1h' }).getAttribute('aria-checked')).toBe('true')
    fireEvent.click(screen.getByRole('radio', { name: '24h' }))
    fireEvent.click(screen.getByRole('radio', { name: '7d' }))
    expect(onChange.mock.calls).toEqual([['24h']])
  })
})

describe('Modal', () => {
  it('moves focus inside, keeps Tab there, closes on Escape and restores focus', () => {
    function Harness() {
      const [open, setOpen] = useState(false)
      return (
        <>
          <button onClick={() => setOpen(true)}>Open</button>
          <Modal open={open} onClose={() => setOpen(false)} title="Confirm" footer={<button>Last</button>}>
            <input aria-label="First field" />
          </Modal>
        </>
      )
    }
    render(<Harness />)
    const opener = screen.getByText('Open')
    opener.focus()
    fireEvent.click(opener)
    expect(screen.getByRole('dialog', { name: 'Confirm' })).toBeTruthy()
    expect(document.activeElement).toBe(screen.getByLabelText('First field'))

    screen.getByText('Last').focus()
    fireEvent.keyDown(window, { key: 'Tab' })
    expect(document.activeElement).toBe(screen.getByRole('dialog').querySelector('button'))

    fireEvent.keyDown(window, { key: 'Escape' })
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(document.activeElement).toBe(opener)
  })
})

describe('ErrorBoundary', () => {
  it('contains a crash and recovers when the route changes', () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const Boom = (): never => {
      throw new Error('kaboom')
    }
    const { rerender } = render(
      <ErrorBoundary resetKey="/a">
        <Boom />
      </ErrorBoundary>,
    )
    expect(screen.getByText('kaboom')).toBeTruthy()
    rerender(
      <ErrorBoundary resetKey="/b">
        <p>healthy</p>
      </ErrorBoundary>,
    )
    expect(screen.getByText('healthy')).toBeTruthy()
  })
})

describe('Timeline', () => {
  it('selects the exact attempt and labels the wait between attempts', () => {
    const onSelect = vi.fn()
    const base = { workerId: 'w', retryable: true, errorMessage: 'boom' }
    const attempts = [
      { ...base, taskKey: 'charge', attemptNumber: 1, status: 'FAILED' as const, startedAt: '2026-01-01T00:00:00Z', finishedAt: '2026-01-01T00:00:01Z' },
      { ...base, taskKey: 'charge', attemptNumber: 2, status: 'SUCCEEDED' as const, startedAt: '2026-01-01T00:00:03Z', finishedAt: '2026-01-01T00:00:04Z', errorMessage: null },
    ]
    render(
      <Timeline
        now={Date.parse('2026-01-01T00:00:10Z')}
        taskKeys={['charge']}
        selectedKey="charge"
        selectedAttempt={2}
        onSelect={onSelect}
        outcome={(a) => attemptOutcome(a, attempts)}
        attempts={attempts}
      />,
    )
    expect(screen.getByRole('button', { name: /charge attempt 2/ }).getAttribute('aria-pressed')).toBe('true')
    fireEvent.click(screen.getByRole('button', { name: /charge attempt 1: Failed, retried/ }))
    expect(onSelect).toHaveBeenCalledWith('charge', 1)
    expect(screen.getByTitle('Wait before next attempt · 2.0s')).toBeTruthy()
  })
})
