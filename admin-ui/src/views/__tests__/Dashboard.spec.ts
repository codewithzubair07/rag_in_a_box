import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { setActivePinia, createPinia } from 'pinia'
import type { VisibilityStats } from '@/types/api'
import { useAuthStore } from '@/stores/auth'

vi.mock('@/api/visibility', () => ({ getStats: vi.fn(), getVisibilityStats: vi.fn() }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))

import * as visibilityApi from '@/api/visibility'
import Dashboard from '../Dashboard.vue'

const api = vi.mocked(visibilityApi)

async function mountAs(isAdmin: boolean) {
  const auth = useAuthStore()
  auth.mode = { mode: 'basic', authRequired: true, methods: [], oauthLoginUrl: null }
  auth.user = { isAdmin } as typeof auth.user
  api.getStats.mockResolvedValue({
    documentCount: 4,
    chunkCount: 10,
    vectorCount: 10,
    collections: [{ name: 'docs', documentCount: 4, chunkCount: 10 }]
  })
  api.getVisibilityStats.mockResolvedValue({
    chunkSizeDistribution: { min: 12, max: 987, avg: 400, median: 410, p90: 900, buckets: [] }
  } as unknown as VisibilityStats)
  const wrapper = mount(Dashboard, {
    global: { stubs: { CollectionBarChart: true, ChunkDistributionChart: true } }
  })
  await flushPromises()
  return wrapper
}

describe('Dashboard view', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.resetAllMocks()
  })

  it('shows a non-admin the counts of what they may read, without the admin-only API', async () => {
    const wrapper = await mountAs(false)

    expect(wrapper.findAll('.text-headline-large').slice(1).map((e) => e.text())).toEqual(['4', '10', '1', '2.5'])
    expect(api.getVisibilityStats).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('Chunk Size Distribution')
  })

  it('shows an administrator the chunk sizes too', async () => {
    const wrapper = await mountAs(true)

    expect(wrapper.findAll('.text-headline-large').slice(1).map((e) => e.text())).toEqual(['4', '10', '1', '2.5'])
    expect(wrapper.text()).toContain('Chunk Size Distribution')
    expect(wrapper.text()).toContain('987')
  })
})
