import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import type { IngestionRunListResponse, IngestionSource, IngestionStatus } from '@/types/api'
import type { AppError } from '@/composables/useApiError'

vi.mock('@/api/ingestion', () => ({ getStatus: vi.fn(), getRuns: vi.fn() }))

import * as ingestionApi from '@/api/ingestion'
import { useIngestionStore } from '../ingestion'

const getStatus = vi.mocked(ingestionApi.getStatus)
const getRuns = vi.mocked(ingestionApi.getRuns)

const source = (running: boolean, schedule: object | null = null, name = 'docs') =>
  ({ name, enabled: true, running, schedule }) as IngestionSource
const status = (...sources: IngestionSource[]) => ({ sources }) as IngestionStatus
const noRuns: IngestionRunListResponse = { runs: [], total: 0, page: 1, pageSize: 20 }
const outage: AppError = { code: 'NETWORK_ERROR', message: 'Unable to connect', retryable: true }

describe('ingestion store', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    setActivePinia(createPinia())
    getStatus.mockReset()
    getRuns.mockReset().mockResolvedValue(noRuns)
  })

  afterEach(() => {
    useIngestionStore().unwatch()
    vi.useRealTimers()
  })

  it.each([
    ['runs', source(true), 3],
    ['waits', source(false, { waiting: true }), 3],
    ['has documents to index', { ...source(false), documentsWaiting: 1 }, 3],
    ['is idle', source(false, { waiting: false }), 1]
  ])('when a source %s, it refreshes as often as that needs', async (_, state, refreshes) => {
    getStatus.mockResolvedValue(status(state))
    await useIngestionStore().watch()
    await vi.advanceTimersByTimeAsync(11_000)
    expect(getStatus).toHaveBeenCalledTimes(refreshes)
    expect(getRuns).toHaveBeenCalledTimes(refreshes)
  })

  it('still notices a scheduled run when nothing runs', async () => {
    getStatus.mockResolvedValueOnce(status(source(false))).mockResolvedValue(status(source(true)))
    const store = useIngestionStore()
    await store.watch()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(store.sources[0].running).toBe(true)
  })

  it('does not refresh after it was watched, even if an answer comes later', async () => {
    getStatus.mockResolvedValue(status(source(true)))
    const store = useIngestionStore()
    const answer = store.watch()
    store.unwatch()
    await answer
    await vi.advanceTimersByTimeAsync(120_000)
    expect(getStatus).toHaveBeenCalledTimes(1)
  })

  it('never has two refreshes under way, and needs one for all that ask meanwhile', async () => {
    let answer: (s: IngestionStatus) => void = () => {}
    getStatus.mockImplementation(() => new Promise((resolve) => { answer = resolve }))
    const store = useIngestionStore()
    store.watch()
    await vi.advanceTimersByTimeAsync(120_000)
    store.load()
    store.load()
    const refreshed = store.load()
    await vi.advanceTimersByTimeAsync(0)
    expect(getStatus).toHaveBeenCalledTimes(1)

    answer(status(source(true)))
    await vi.advanceTimersByTimeAsync(0)
    expect(getStatus).toHaveBeenCalledTimes(2)
    answer(status(source(false)))
    await refreshed
    expect(getStatus).toHaveBeenCalledTimes(2)
    expect(store.sources[0].running).toBe(false)
  })

  it('shows a changed source as the server answered it, not as an older refresh saw it', async () => {
    getStatus.mockResolvedValueOnce(status(source(false), source(false, null, 'other')))
    const store = useIngestionStore()
    await store.load()

    let answer: (s: IngestionStatus) => void = () => {}
    getStatus.mockImplementationOnce(() => new Promise((resolve) => { answer = resolve })).mockRejectedValue(outage)
    store.load()
    await vi.advanceTimersByTimeAsync(0)
    const changed = store.changed(source(false, { paused: true }))
    answer(status(source(false, { paused: false }), source(false, null, 'other')))
    await changed
    expect(store.sources.map((s) => [s.name, s.schedule?.paused])).toEqual([['docs', true], ['other', undefined]])
    expect(store.error).toEqual(outage)
  })

  it('refreshes often while a run was asked for, and once more when it ended', async () => {
    getStatus.mockResolvedValue(status(source(false)))
    const store = useIngestionStore()
    await store.watch()
    let end: (result: string) => void = () => {}
    const run = store.request('docs', () => new Promise<string>((resolve) => { end = resolve }))
    await vi.advanceTimersByTimeAsync(5_000)
    expect(getStatus).toHaveBeenCalledTimes(3)
    expect(store.requested.has('docs')).toBe(true)

    end('done')
    expect(await run).toBe('done')
    expect(getStatus).toHaveBeenCalledTimes(4)
    expect(store.requested.size).toBe(0)
  })

  it('asks the server for the source and the page of the history, and keeps both', async () => {
    getStatus.mockResolvedValue(status(source(true)))
    const store = useIngestionStore()
    await store.watch()
    expect(getRuns).toHaveBeenLastCalledWith(null, 1, 20)
    await store.showHistory('docs', 3)
    expect(getRuns).toHaveBeenLastCalledWith('docs', 3, 20)
    await vi.advanceTimersByTimeAsync(5_000)
    expect(getRuns).toHaveBeenCalledTimes(3)
    expect(getRuns).toHaveBeenLastCalledWith('docs', 3, 20)
    await store.showHistory(null)
    expect(getRuns).toHaveBeenLastCalledWith(null, 1, 20)
  })

  it('keeps the last state when a refresh fails, says so, and goes on', async () => {
    getStatus.mockResolvedValueOnce(status(source(true))).mockRejectedValueOnce(outage).mockResolvedValue(status(source(false)))
    const store = useIngestionStore()
    await store.watch()
    await vi.advanceTimersByTimeAsync(5_000)
    expect(store.sources[0].running).toBe(true)
    expect(store.error).toEqual(outage)

    await vi.advanceTimersByTimeAsync(5_000)
    expect(store.sources[0].running).toBe(false)
    expect(store.error).toBeNull()
  })
})
