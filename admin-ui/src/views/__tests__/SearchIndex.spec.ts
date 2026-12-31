import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { setActivePinia, createPinia } from 'pinia'
import type { AppError } from '@/composables/useApiError'
import type { IndexStatus, RebuildEstimate } from '@/types/api'

vi.mock('@/api/searchIndex', () => ({
  getIndexes: vi.fn(),
  estimateRebuild: vi.fn(),
  startRebuild: vi.fn(),
  pauseRebuild: vi.fn(),
  resumeRebuild: vi.fn(),
  activateIndex: vi.fn(),
  removeIndex: vi.fn(),
  retryFailed: vi.fn()
}))

import * as indexApi from '@/api/searchIndex'
import SearchIndex from '../SearchIndex.vue'

const api = vi.mocked(indexApi)

// Renders the dialog's content in place (Vuetify teleports it otherwise)
const VDialogStub = {
  props: ['modelValue'],
  template: '<div v-if="modelValue" class="dialog"><slot /></div>'
}

function index(id: number, state: IndexStatus['state'], overrides: Partial<IndexStatus> = {}): IndexStatus {
  return {
    id, state, paused: false, since: '2026-01-01T00:00:00Z', done: 10, waiting: 0, failed: 0, withoutText: 0,
    oldestWaitingSince: null, failures: [],
    index: {
      id, embeddingProvider: 'openai', embeddingModel: `model-${id}`, embeddingDimensions: 1536, embeddingBaseUrl: null,
      embeddingBaseUrlUsable: true, chunkingStrategy: 'sentence', chunkSize: 800, chunkOverlap: 150,
      createdAt: '2026-01-01T00:00:00Z', embeddingMatches: true, chunkingMatches: true, warnings: []
    },
    ...overrides
  }
}

const estimate: RebuildEstimate = {
  embeddingProvider: 'voyage', address: 'https://voyage.example/v1', destination: '9f2c4e', embeddingModel: 'voyage-3', embeddingDimensions: 1024,
  chunkingStrategy: 'sentence', chunkSize: 800, chunkOverlap: 150, documents: 5, characters: 12000, chunks: 20,
  embeddingCalls: 6, documentsWithoutText: 0, withoutTextExamples: []
}

const conflict = (message: string): AppError => ({ code: 'CONFLICT', message, statusCode: 409, retryable: false })

let wrapper: VueWrapper

async function mountWith(...indexes: IndexStatus[]) {
  api.getIndexes.mockResolvedValue(indexes)
  wrapper = mount(SearchIndex, { global: { stubs: { VDialog: VDialogStub } } })
  await flushPromises()
}

const button = (text: string) => wrapper.findAll('button').find((b) => b.text() === text)

async function click(text: string) {
  await button(text)!.trigger('click')
  await flushPromises()
}

describe('Search Index view', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.resetAllMocks()
  })

  afterEach(() => wrapper.unmount())

  describe('rebuild', () => {
    it('estimates only when asked, says where the texts go, and starts only after that', async () => {
      await mountWith(index(1, 'active'))
      expect(api.estimateRebuild).not.toHaveBeenCalled()

      let answer: (e: RebuildEstimate) => void = () => {}
      api.estimateRebuild.mockReturnValue(new Promise((resolve) => { answer = resolve }))
      await click('Estimate a rebuild')
      expect(wrapper.get('.dialog').text()).toContain('The server reads the text of every document')
      expect(button('Send the documents and rebuild')).toBeUndefined()

      answer(estimate)
      await flushPromises()
      expect(wrapper.get('.dialog').text()).toContain('sent to voyage at https://voyage.example/v1. This can cost money')
      expect(api.startRebuild).not.toHaveBeenCalled()

      await click('Send the documents and rebuild')
      expect(api.startRebuild).toHaveBeenCalledExactlyOnceWith(estimate, false)
      expect(wrapper.find('.dialog').exists()).toBe(false)
    })

    it('goes on without documents only after a separate confirmation', async () => {
      await mountWith(index(1, 'active'))
      api.estimateRebuild.mockResolvedValue({ ...estimate, documentsWithoutText: 3, withoutTextExamples: ['old-1', '<b>old-2</b>'] })
      await click('Estimate a rebuild')

      expect(wrapper.get('.dialog').text()).toContain('old-1, <b>old-2</b>, …')
      const checkbox = wrapper.get<HTMLInputElement>('.dialog input[type=checkbox]')
      expect(checkbox.element.checked).toBe(false)
      await click('Send the documents and rebuild')
      expect(api.startRebuild).not.toHaveBeenCalled()

      await checkbox.setValue(true)
      await click('Send the documents and rebuild')
      expect(api.startRebuild).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ documentsWithoutText: 3 }), true)
    })

    it('shows why there is no estimate, and offers no start', async () => {
      await mountWith(index(1, 'active'))
      api.estimateRebuild.mockRejectedValue({
        code: 'VALIDATION_ERROR', message: 'The configured embedding model cannot be used: no key', statusCode: 400, retryable: false
      })
      await click('Estimate a rebuild')
      expect(wrapper.get('.dialog').text()).toContain('cannot be used: no key')
      expect(button('Send the documents and rebuild')).toBeUndefined()
    })

    it('needs a new estimate after the start was refused', async () => {
      await mountWith(index(1, 'active'))
      api.estimateRebuild.mockResolvedValue(estimate)
      api.startRebuild.mockRejectedValue(conflict('2 documents have no stored text'))
      await click('Estimate a rebuild')
      await click('Send the documents and rebuild')
      expect(wrapper.get('.dialog').text()).toContain('2 documents have no stored text')
      expect(button('Send the documents and rebuild')).toBeUndefined()
    })

    it('ignores an estimate whose dialog was closed', async () => {
      await mountWith(index(1, 'active'))
      let answer: (e: RebuildEstimate) => void = () => {}
      api.estimateRebuild.mockReturnValueOnce(new Promise((resolve) => { answer = resolve })).mockReturnValueOnce(new Promise(() => {}))
      await click('Estimate a rebuild')
      await click('Close')
      expect(api.estimateRebuild.mock.calls[0][0]?.aborted).toBe(true)
      await click('Estimate a rebuild')
      answer(estimate)
      await flushPromises()
      expect(button('Send the documents and rebuild')).toBeUndefined()
    })
  })

  it('tries one failed document or all again, and shows why it could not', async () => {
    await mountWith(index(1, 'active', { waiting: 2, failed: 2, failures: ['a', 'b'].map((documentId) => ({ documentId, error: 'EmbeddingError (400)' })) }))
    await wrapper.get('[aria-label="Try b again"]').trigger('click')
    await flushPromises()
    expect(api.retryFailed).toHaveBeenLastCalledWith(1, 'b')
    expect(api.getIndexes).toHaveBeenCalledTimes(2)

    api.retryFailed.mockRejectedValue(conflict('is being indexed now'))
    await click('Try all again now')
    expect(api.retryFailed).toHaveBeenLastCalledWith(1, undefined)
    expect(wrapper.text()).toContain('is being indexed now')
  })

  describe('while an index is built', () => {
    const building = index(2, 'building', {
      done: 7, waiting: 3, failed: 12, failures: [{ documentId: '<img src=x>', error: 'EmbeddingError (400)' }]
    })

    it('shows the progress and the failures as text, and offers no second rebuild', async () => {
      await mountWith(index(1, 'active'), building)
      const card = wrapper.get('[data-testid="index-building"]')
      expect(card.text()).toContain('70% done')
      expect(card.text()).toContain('<img src=x>: EmbeddingError (400)')
      expect(card.text()).toContain('and 11 more')
      expect(card.find('img').exists()).toBe(false)
      expect(wrapper.get('[role=status]').text()).toBe('Index 2 is being built, 70 percent done')
      expect(button('Estimate a rebuild')).toBeUndefined()
    })

    it('pauses and resumes, and shows why it could not', async () => {
      await mountWith(index(1, 'active'), building)
      api.getIndexes.mockResolvedValue([index(1, 'active'), { ...building, paused: true }])
      await click('Pause')
      expect(api.pauseRebuild).toHaveBeenCalledExactlyOnceWith(2)

      api.resumeRebuild.mockRejectedValue(conflict('Index 2 is not being built'))
      await click('Resume')
      expect(wrapper.text()).toContain('Index 2 is not being built')
    })

    it('cancels only after a confirmation', async () => {
      await mountWith(index(1, 'active'), building)
      await click('Cancel the rebuild')
      expect(api.removeIndex).not.toHaveBeenCalled()
      await wrapper.get('.dialog').findAll('button').find((b) => b.text() === 'Cancel the rebuild')!.trigger('click')
      expect(api.removeIndex).toHaveBeenCalledExactlyOnceWith(2)
    })

    it('switches without the waiting documents only after the server refused, and only if told to', async () => {
      await mountWith(index(1, 'active'), building)
      await click('Switch now')
      expect(api.activateIndex).not.toHaveBeenCalled()
      expect(button('Switch anyway')).toBeUndefined()

      api.activateIndex.mockRejectedValueOnce(conflict('3 documents are not up to date in index 2'))
      await click('Switch')
      expect(api.activateIndex.mock.calls).toEqual([[2, false]])
      expect(wrapper.get('.dialog').text()).toContain('3 documents are not up to date in index 2')

      await click('Switch anyway')
      expect(api.activateIndex.mock.calls).toEqual([[2, false], [2, true]])
      expect(wrapper.find('.dialog').exists()).toBe(false)
    })

    it('does not offer to switch anyway when the refusal has another reason', async () => {
      await mountWith(index(1, 'active'), building)
      await click('Switch now')
      api.getIndexes.mockResolvedValue([index(2, 'active'), index(1, 'retired')])
      api.activateIndex.mockRejectedValue(conflict('Index 2 is active already'))
      await click('Switch')
      expect(wrapper.get('.dialog').text()).toContain('active already')
      expect(button('Switch anyway')).toBeUndefined()
    })
  })

  describe('a retired index', () => {
    it('says who still gets the documents, and is removed only after a confirmation', async () => {
      await mountWith(index(2, 'active'), index(1, 'retired'))
      expect(wrapper.get('[data-testid="index-retired"]').text()).toContain('every new or changed document is also sent to openai')

      await click('Remove')
      expect(api.removeIndex).not.toHaveBeenCalled()
      expect(wrapper.get('.dialog').text()).toContain('There is no way back')
      expect(wrapper.get('.dialog').text()).toContain('older versions of this server')

      api.removeIndex.mockRejectedValue(conflict('Index 1 was active until a minute ago'))
      await wrapper.get('.dialog').findAll('button').find((b) => b.text() === 'Remove')!.trigger('click')
      await flushPromises()
      expect(api.removeIndex).toHaveBeenCalledExactlyOnceWith(1)
      expect(wrapper.get('.dialog').text()).toContain('until a minute ago')
    })
  })

  it('shows what does not match, and when the state could not be refreshed', async () => {
    const outdated = index(1, 'active')
    outdated.index.warnings = ['The index was built with openai/model-1']
    await mountWith(outdated)
    expect(wrapper.text()).toContain('The index was built with openai/model-1')

    api.getIndexes.mockRejectedValue({ code: 'NETWORK_ERROR', message: 'Unable to connect', retryable: true })
    await click('Refresh')
    expect(wrapper.text()).toContain('Unable to connect')
    expect(wrapper.text()).toContain('What you see is from')
    expect(wrapper.find('[data-testid="index-active"]').exists()).toBe(true)
  })

  it('stops polling when the page is left', async () => {
    vi.useFakeTimers()
    try {
      await mountWith(index(2, 'building'))
      wrapper.unmount()
      await vi.advanceTimersByTimeAsync(60_000)
      expect(api.getIndexes).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })
})
