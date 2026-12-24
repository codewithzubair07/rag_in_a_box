import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { toAppError, type AppError } from '@/composables/useApiError'
import type { IndexStatus } from '@/types/api'
import * as indexApi from '@/api/searchIndex'

const POLL_MS = 5000

/** The search indexes (administrators only), refreshed while they are watched and something changes. */
export const useSearchIndexStore = defineStore('searchIndex', () => {
  const indexes = ref<IndexStatus[]>([])
  const loading = ref(false)
  /** Why the last refresh failed. `indexes` then still has the state before it. */
  const error = ref<AppError | null>(null)
  const refreshedAt = ref<Date | null>(null)

  const active = computed(() => indexes.value.find((i) => i.state === 'active'))
  const building = computed(() => indexes.value.find((i) => i.state === 'building'))
  const changing = computed(() => indexes.value.some((i) => !i.paused && (i.state === 'building' || i.waiting > 0)))

  let watched = false
  let timer: ReturnType<typeof setTimeout> | undefined
  let last: Promise<void> = Promise.resolve()

  async function refresh() {
    clearTimeout(timer)
    loading.value = true
    try {
      indexes.value = await indexApi.getIndexes()
      refreshedAt.value = new Date()
      error.value = null
    } catch (e) {
      error.value = toAppError(e)
    } finally {
      loading.value = false
      if (watched && changing.value) timer = setTimeout(load, POLL_MS)
    }
  }

  /** Refresh after any refresh that is under way, as that one can have the state from before a change. */
  function load(): Promise<void> {
    last = last.then(refresh)
    return last
  }

  function watch(): Promise<void> {
    watched = true
    return load()
  }

  function unwatch() {
    watched = false
    clearTimeout(timer)
  }

  return { indexes, loading, error, refreshedAt, active, building, load, watch, unwatch }
})
