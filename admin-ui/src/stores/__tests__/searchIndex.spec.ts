import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import type { IndexStatus } from '@/types/api'
import type { AppError } from '@/composables/useApiError'

vi.mock('@/api/searchIndex', () => ({ getIndexes: vi.fn() }))

import * as indexApi from '@/api/searchIndex'
import { useSearchIndexStore } from '../searchIndex'

const getIndexes = vi.mocked(indexApi.getIndexes)

const index = (state: string, waiting = 0, paused = false) => ({ id: 1, state, waiting, paused }) as IndexStatus
const outage: AppError = { code: 'NETWORK_ERROR', message: 'Unable to connect', retryable: true }

describe('search index store', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    setActivePinia(createPinia())
    getIndexes.mockReset()
  })

  afterEach(() => {
    useSearchIndexStore().unwatch()
    vi.useRealTimers()
  })

  it.each([
    ['an index is being built', index('building'), true],
    ['documents wait in a retired index', index('retired', 1), true],
    ['the rebuild is paused', index('building', 5, true), false],
    ['nothing waits', index('active'), false]
  ])('when %s, it polls: %#', async (_, state, polls) => {
    getIndexes.mockResolvedValue([state])
    await useSearchIndexStore().watch()
    await vi.advanceTimersByTimeAsync(11_000)
    expect(getIndexes).toHaveBeenCalledTimes(polls ? 3 : 1)
  })

  it('stops when the change is over', async () => {
    getIndexes.mockResolvedValueOnce([index('building', 1)]).mockResolvedValue([index('active')])
    await useSearchIndexStore().watch()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(getIndexes).toHaveBeenCalledTimes(2)
  })

  it('does not poll unless it is watched, nor after it was, even if an answer comes later', async () => {
    getIndexes.mockResolvedValue([index('building')])
    const store = useSearchIndexStore()
    await store.load()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(getIndexes).toHaveBeenCalledTimes(1)

    const answer = store.watch()
    store.unwatch()
    await answer
    await vi.advanceTimersByTimeAsync(60_000)
    expect(getIndexes).toHaveBeenCalledTimes(2)
  })

  it('never has two requests under way, and asks again after the one that is', async () => {
    let answer: (indexes: IndexStatus[]) => void = () => {}
    getIndexes.mockImplementation(() => new Promise((resolve) => { answer = resolve }))
    const store = useSearchIndexStore()
    store.watch()
    await vi.advanceTimersByTimeAsync(60_000)
    const afterChange = store.load()
    await vi.advanceTimersByTimeAsync(0)
    expect(getIndexes).toHaveBeenCalledTimes(1)

    answer([index('building', 5, true)])
    await vi.advanceTimersByTimeAsync(0)
    expect(getIndexes).toHaveBeenCalledTimes(2)
    answer([index('building', 5)])
    await afterChange
    expect(store.building?.paused).toBe(false)
  })

  it('keeps the last state when a poll fails, says so, and goes on', async () => {
    getIndexes.mockResolvedValueOnce([index('building', 1)]).mockRejectedValueOnce(outage).mockResolvedValue([index('active')])
    const store = useSearchIndexStore()
    await store.watch()
    await vi.advanceTimersByTimeAsync(5_000)
    expect(store.indexes[0].state).toBe('building')
    expect(store.error).toEqual(outage)

    await vi.advanceTimersByTimeAsync(5_000)
    expect(store.indexes[0].state).toBe('active')
    expect(store.error).toBeNull()
  })
})
