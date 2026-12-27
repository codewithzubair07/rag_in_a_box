import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type { AppError } from '@/composables/useApiError'
import type { IngestResult } from '@/types/api'

const push = vi.fn()
vi.mock('vue-router', () => ({ useRouter: () => ({ push }) }))
const post = vi.fn()
vi.mock('@/api/client', () => ({ default: { post: (...args: unknown[]) => post(...args) } }))
const notify = vi.hoisted(() => ({ success: vi.fn(), warning: vi.fn() }))
vi.mock('@/composables/useNotification', () => ({ useNotification: () => notify }))

import Upload from '../Upload.vue'

/** The answer of `POST /ingest/url`, with `counts` in place of its zeros. */
function result(counts: Partial<IngestResult>) {
  return {
    data: {
      sourceName: 'url-ingest',
      sourceType: 'url',
      documentsAdded: 0,
      documentsUpdated: 0,
      documentsDeleted: 0,
      documentsUnchanged: 0,
      documentsFailed: 0,
      durationMs: 5,
      error: null,
      failures: [],
      ...counts
    }
  }
}

async function submitUrl(url: string, collection = '') {
  const wrapper = mount(Upload, { global: { plugins: [createPinia()] } })
  await wrapper.findAll('[role="tab"]').find((t) => t.text() === 'URL')!.trigger('click')
  await flushPromises()
  await wrapper.get('input[placeholder="https://example.com/document.html"]').setValue(url)
  await wrapper.get('input[placeholder="default"]').setValue(collection)
  await wrapper.findAll('button').find((b) => b.text() === 'Ingest URL')!.trigger('click')
  await flushPromises()
  return wrapper
}

describe('Upload view, from a URL', () => {
  beforeEach(() => {
    vi.resetAllMocks()
  })

  it('sends the URL as the list the server takes', async () => {
    post.mockResolvedValue(result({ documentsAdded: 1 }))

    const wrapper = await submitUrl(' https://example.com/a ')

    expect(post.mock.calls[0].slice(0, 2)).toEqual([
      '/ingest/url',
      { urls: ['https://example.com/a'], metadata: undefined }
    ])
    expect(wrapper.text()).toContain('Success! Redirecting...')
  })

  it('counts a page that has not changed as a success', async () => {
    post.mockResolvedValue(result({ documentsUnchanged: 1 }))

    expect((await submitUrl('https://example.com/a')).text()).toContain('Success! Redirecting...')
  })

  it.each([
    ['could not be fetched', { documentsFailed: 1 }, 'could not fetch or store this page'],
    ['has no text', {}, 'no text was found on this page']
  ])('shows a page that %s as a failure', async (_, counts, message) => {
    post.mockResolvedValue(result(counts))

    const wrapper = await submitUrl('https://example.com/a')

    expect(wrapper.text()).toContain(message)
    expect(wrapper.text()).not.toContain('Success!')
  })

  it.each([
    ['HTTP 404: Not Found', 'fetch or store this page: HTTP 404: Not Found. Check that'],
    ["Collection 'missing' does not exist.", "fetch or store this page: Collection 'missing' does not exist. Check that"]
  ])('says why a page failed: %s', async (error, message) => {
    post.mockResolvedValue(result({ documentsFailed: 1, failures: [{ document: 'https://example.com/a', error }] }))

    expect((await submitUrl('https://example.com/a')).text()).toContain(message)
  })

  it('shows why the server refused a URL', async () => {
    const refused: AppError = {
      code: 'VALIDATION_ERROR',
      message: "URL 'https://example.com/?token=****' refused: Host is not allowed",
      statusCode: 400,
      retryable: false
    }
    post.mockRejectedValue(refused)

    const wrapper = await submitUrl('https://example.com/?token=abc')

    expect(wrapper.text()).toContain(refused.message)
    expect(wrapper.text()).not.toContain('Success!')
  })

  it('sends the collection as metadata', async () => {
    post.mockResolvedValue(result({ documentsAdded: 1 }))

    await submitUrl('https://example.com/a', 'team')

    expect(post.mock.calls[0][1]).toEqual({ urls: ['https://example.com/a'], metadata: { collection: 'team' } })
  })
})

describe('Upload view, of a document that is not indexed yet', () => {
  const message = 'Stored, but not searchable yet: it is indexed in the background'
  const answer = (indexed: boolean) => ({ data: { documentId: 'doc', chunks: 0, message: indexed ? 'Indexed' : message, indexed } })

  beforeEach(() => {
    vi.resetAllMocks()
  })

  it('says why as the server does, for a text', async () => {
    const wrapper = mount(Upload, { global: { plugins: [createPinia()] } })
    await wrapper.get('textarea').setValue('Some text')
    const submit = () => wrapper.findAll('button').find((b) => b.text() === 'Create Document')!.trigger('click')

    post.mockResolvedValue(answer(false))
    await submit()
    await flushPromises()
    expect(notify.warning).toHaveBeenCalledExactlyOnceWith(message)
    expect(notify.success).not.toHaveBeenCalled()
  })

  it('says why as the server does, if one of several files waits', async () => {
    const wrapper = mount(Upload, { global: { plugins: [createPinia()] } })
    await wrapper.findAll('[role="tab"]').find((t) => t.text() === 'File Upload')!.trigger('click')
    await flushPromises()
    const input = wrapper.get<HTMLInputElement>('input[type="file"]')
    Object.defineProperty(input.element, 'files', { value: [new File(['a'], 'a.txt'), new File(['b'], 'b.txt')] })
    await input.trigger('change')

    post.mockResolvedValueOnce(answer(false)).mockResolvedValueOnce(answer(true))
    await wrapper.findAll('button').find((b) => b.text() === 'Upload 2 Files')!.trigger('click')
    await flushPromises()
    expect(post).toHaveBeenCalledTimes(2)
    expect(notify.warning).toHaveBeenCalledExactlyOnceWith(message)
    expect(notify.success).not.toHaveBeenCalled()
  })
})
