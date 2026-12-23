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

  it('shows removals held back, and approves that number after a confirmation', async () => {
    const reason = 'Removed nothing: the source listed no documents, and has 12 in the index'
    const heldBack = { ...failed, documentsFailed: 0, removalsHeldBack: 12, removalsHeldBackReason: reason }
    const status = (result: object) => ({
      data: {
        running: false,
        lastResults: [result],
        sources: [{ name: 'docs/a', sourceType: 'directory', enabled: true, config: {} }]
      }
    })
    get.mockResolvedValue(status(heldBack))
    // Vuetify teleports the dialog otherwise
    const VDialog = { props: ['modelValue'], template: '<div v-if="modelValue" class="dialog"><slot /></div>' }
    const wrapper = mount(Ingestion, { global: { plugins: [createPinia()], stubs: { VDialog } } })
    await flushPromises()
    const click = async (text: string) => {
      await wrapper.findAll('button').find((b) => b.text() === text)!.trigger('click')
      await flushPromises()
    }

    expect(wrapper.get('.v-alert').text()).toContain('12 removal(s) held back.')
    expect(wrapper.get('.v-alert').text()).toContain(reason)
    expect(wrapper.get('tbody').text()).toContain('Removals held back')

    await click('Review removal')
    expect(wrapper.get('.dialog').text()).toContain('Remove 12 document(s)?')
    await click('Cancel')
    expect(post).not.toHaveBeenCalled()

    await click('Review removal')
    const removed = { ...heldBack, documentsDeleted: 12, removalsHeldBack: 0, removalsHeldBackReason: null }
    post.mockResolvedValue({ data: removed })
    get.mockResolvedValue(status(removed))
    await click('Remove up to 12')
    expect(post).toHaveBeenCalledExactlyOnceWith('/ingest/run/docs%2Fa?maxRemovals=12')
    expect(notify.success).toHaveBeenCalled()
    expect(wrapper.find('.v-alert').exists()).toBe(false)
    wrapper.unmount()
  })

  it('warns when a run held back removals', async () => {
    const heldBack = { ...failed, documentsFailed: 0, removalsHeldBack: 12, removalsHeldBackReason: 'why' }
    const wrapper = mount(Ingestion, { global: { plugins: [createPinia()] } })
    await flushPromises()

    post.mockResolvedValue({ data: heldBack })
    await wrapper.get('.v-list-item button').trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith('docs/a: 12 removal(s) held back, 0 documents processed.')

    post.mockResolvedValue({ data: [heldBack] })
    await wrapper.findAll('button').find((b) => b.text() === 'Run All Sources')!.trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith('Removals held back in 1 source(s). 0 documents processed.')
    expect(notify.success).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
