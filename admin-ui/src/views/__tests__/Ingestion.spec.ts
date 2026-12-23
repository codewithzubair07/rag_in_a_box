import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'

const { get, post, notify } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  notify: { success: vi.fn(), warning: vi.fn(), error: vi.fn() }
}))
vi.mock('@/api/client', () => ({ default: { get, post } }))
vi.mock('@/composables/useNotification', () => ({ useNotification: () => notify }))

import Ingestion from '../Ingestion.vue'

const failed = {
  sourceName: 'docs/a',
  sourceType: 'url',
  documentsAdded: 0,
  documentsUpdated: 0,
  documentsDeleted: 0,
  documentsUnchanged: 0,
  documentsFailed: 1,
  durationMs: 5,
  error: null
}

describe('Ingestion view', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    get.mockResolvedValue({
      data: {
        running: false,
        lastResults: [],
        sources: [{ name: 'docs/a', sourceType: 'url', enabled: true, config: {} }]
      }
    })
  })

  it('does not report a source as complete when its documents failed', async () => {
    const wrapper = mount(Ingestion, { global: { plugins: [createPinia()] } })
    await flushPromises()

    post.mockResolvedValue({ data: failed })
    await wrapper.get('.v-list-item button').trigger('click')
    await flushPromises()
    expect(post).toHaveBeenLastCalledWith('/ingest/run/docs%2Fa')
    expect(notify.warning).toHaveBeenLastCalledWith('docs/a: 1 document(s) failed, 0 processed.')

    post.mockResolvedValue({ data: [failed] })
    await wrapper.findAll('button').find((b) => b.text() === 'Run All Sources')!.trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith(
      'Ingestion completed with errors in 1 source(s). 0 documents processed.'
    )
    expect(notify.success).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
