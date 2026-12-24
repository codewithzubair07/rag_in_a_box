import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { toAppError, type AppError } from '@/composables/useApiError'
import type { IngestionRunListResponse, IngestionSource, IngestionStatus } from '@/types/api'
import * as ingestionApi from '@/api/ingestion'

const ACTIVE_POLL_MS = 5000
// A schedule or another administrator can start a run at any time
const IDLE_POLL_MS = 30000
const PAGE_SIZE = 20

/** The ingestion sources and a page of their history (administrators only), refreshed while they are watched. */
export const useIngestionStore = defineStore('ingestion', () => {
  const status = ref<IngestionStatus | null>(null)
  const history = ref<IngestionRunListResponse | null>(null)
  /** What to show of the history: the runs of this source, or of all. */
  const historySource = ref<string | null>(null)
  const historyPage = ref(1)
  const loading = ref(false)
  /** Why the last refresh failed. `status` and `history` are then from before it. */
  const error = ref<AppError | null>(null)
  const refreshedAt = ref<Date | null>(null)
  /** The sources that this page asked to run and has no answer for, null for all of them. The answer comes when the run ends. */
  const requested = ref(new Set<string | null>())

  const sources = computed(() => status.value?.sources ?? [])
  const active = computed(() => requested.value.size > 0 || sources.value.some((s) => s.running || s.schedule?.waiting || s.documentsWaiting > 0))

  let watched = false
  let timer: ReturnType<typeof setTimeout> | undefined
  let last: Promise<void> = Promise.resolve()
  let next: Promise<void> | undefined

  async function refresh() {
    next = undefined
    clearTimeout(timer)
    loading.value = true
    try {
      const [newStatus, newHistory] = await Promise.all([
        ingestionApi.getStatus(),
        ingestionApi.getRuns(historySource.value, historyPage.value, PAGE_SIZE)
      ])
      status.value = newStatus
      history.value = newHistory
      refreshedAt.value = new Date()
      error.value = null
    } catch (e) {
      error.value = toAppError(e)
    } finally {
      loading.value = false
      if (watched) timer = setTimeout(load, active.value ? ACTIVE_POLL_MS : IDLE_POLL_MS)
    }
  }

  /** Refresh after any refresh that is under way, as that one can have the state from before a change. */
  function load(): Promise<void> {
    next ??= last = last.then(refresh)
    return next
  }

  /** Show a source as the server answered it, then refresh. */
  function changed(source: IngestionSource): Promise<void> {
    last = last.then(() => {
      if (status.value) status.value.sources = sources.value.map((s) => (s.name === source.name ? source : s))
    })
    next = undefined
    return load()
  }

  /** Send a request to run `source`, null for all. Resolves with its answer, once that is on screen too. */
  async function request<T>(source: string | null, run: () => Promise<T>): Promise<T> {
    requested.value.add(source)
    try {
      const answer = run()
      void load()
      return await answer
    } finally {
      requested.value.delete(source)
      await load()
    }
  }

  function showHistory(source: string | null, page = 1): Promise<void> {
    historySource.value = source
    historyPage.value = page
    return load()
  }

  function watch(): Promise<void> {
    watched = true
    return load()
  }

  function unwatch() {
    watched = false
    clearTimeout(timer)
  }

  return {
    status, sources, history, historySource, historyPage, loading, error, refreshedAt, requested,
    load, changed, request, showHistory, watch, unwatch
  }
})
