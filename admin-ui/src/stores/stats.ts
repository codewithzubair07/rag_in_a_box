import { defineStore } from 'pinia'
import { getErrorMessage } from '@/composables/useApiError'
import { ref } from 'vue'
import type { ChunkSizeDistribution, Stats } from '@/types/api'
import * as visibilityApi from '@/api/visibility'

export const useStatsStore = defineStore('stats', () => {
  const stats = ref<Stats | null>(null)
  const chunkSizes = ref<ChunkSizeDistribution | null>(null)
  const loading = ref(false)
  const error = ref<string | null>(null)

  async function fetchStats() {
    loading.value = true
    error.value = null
    try {
      stats.value = await visibilityApi.getStats()
    } catch (e) {
      error.value = getErrorMessage(e)
    } finally {
      loading.value = false
    }
  }

  /** Administrators only: the visibility API covers every document. */
  async function fetchChunkSizes() {
    try {
      chunkSizes.value = (await visibilityApi.getVisibilityStats()).chunkSizeDistribution
    } catch (e) {
      console.error('Failed to fetch chunk sizes', e)
    }
  }

  return {
    stats,
    chunkSizes,
    loading,
    error,
    fetchStats,
    fetchChunkSizes
  }
})
