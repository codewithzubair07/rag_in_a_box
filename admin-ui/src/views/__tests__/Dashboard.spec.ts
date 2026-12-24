import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { setActivePinia, createPinia } from 'pinia'
import type { IndexStatus, VisibilityStats } from '@/types/api'
import { useAuthStore } from '@/stores/auth'

vi.mock('@/api/visibility', () => ({ getStats: vi.fn(), getVisibilityStats: vi.fn() }))
vi.mock('@/api/searchIndex', () => ({ getIndexes: vi.fn() }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))

import * as visibilityApi from '@/api/visibility'
import * as indexApi from '@/api/searchIndex'
import Dashboard from '../Dashboard.vue'

const api = vi.mocked(visibilityApi)

async function mountAs(isAdmin: boolean, warnings: string[] = []) {
  vi.mocked(indexApi.getIndexes).mockResolvedValue([{ id: 1, state: 'active', waiting: 0, index: { warnings } }] as unknown as IndexStatus[])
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
  it('tells an administrator that the index does not match the configuration', async () => {
    expect((await mountAs(true)).find('[data-testid="index-notice"]').exists()).toBe(false)
    setActivePinia(createPinia())
    expect((await mountAs(true, ['other model'])).find('[data-testid="index-notice"]').exists()).toBe(true)
  })

  it('does not ask for the indexes for a non-admin', async () => {
    await mountAs(false, ['other model'])
    expect(indexApi.getIndexes).not.toHaveBeenCalled()
  })
})
