import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type { AppError } from '@/composables/useApiError'

const push = vi.fn()
vi.mock('vue-router', () => ({ useRouter: () => ({ push }) }))
const post = vi.fn()
vi.mock('@/api/client', () => ({ default: { post: (...args: unknown[]) => post(...args) } }))

import Upload from '../Upload.vue'

/** The answer of `POST /ingest/url`, with `counts` in place of its zeros. */
function result(counts: Record<string, number>) {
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
      ...counts
    }
  }
}

async function submitUrl(url: string) {
  const wrapper = mount(Upload, { global: { plugins: [createPinia()] } })
  await wrapper.findAll('[role="tab"]').find((t) => t.text() === 'URL')!.trigger('click')
  await flushPromises()
  await wrapper.get('input[placeholder="https://example.com/document.html"]').setValue(url)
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
    ['could not be fetched', { documentsFailed: 1 }, 'could not fetch or index this page'],
    ['has no text', {}, 'no text was found on this page']
  ])('shows a page that %s as a failure', async (_, counts, message) => {
    post.mockResolvedValue(result(counts))

    const wrapper = await submitUrl('https://example.com/a')

    expect(wrapper.text()).toContain(message)
    expect(wrapper.text()).not.toContain('Success!')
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

  it('does not offer a collection, which the endpoint does not take', async () => {
    const wrapper = mount(Upload, { global: { plugins: [createPinia()] } })
    expect(wrapper.text()).toContain('Collection (optional)')

    await wrapper.findAll('[role="tab"]').find((t) => t.text() === 'URL')!.trigger('click')

    expect(wrapper.text()).not.toContain('Collection (optional)')
  })
})
