import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type { AppError } from '@/composables/useApiError'
import type { IngestionRun, IngestionSource, SourceSchedule } from '@/types/api'

const { get, post, put, del, notify } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  del: vi.fn(),
  notify: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() }
}))
vi.mock('@/api/client', () => ({ default: { get, post, put, delete: del } }))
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
  error: null,
  removalsHeldBack: 0,
  notStarted: false,
  cancelled: false,
  failures: [{ document: 'https://example.com/a', error: 'HTTP 404: Not Found' }]
}
const complete = { ...failed, documentsAdded: 2, documentsFailed: 0, failures: [] }

const run = (state: IngestionRun['state'], overrides: Partial<IngestionRun> = {}): IngestionRun => ({
  id: 1, source: 'docs/a', sourceType: 'url', trigger: 'schedule', state,
  startedAt: '2026-01-15T10:30:00Z', endedAt: '2026-01-15T10:30:05Z',
  documentsAdded: 0, documentsUpdated: 0, documentsDeleted: 0, documentsUnchanged: 7, documentsFailed: 0,
  removalsHeldBack: 0, removalsHeldBackReason: null, error: null, failures: [], ...overrides
})
const unknownCounts = {
  documentsAdded: null, documentsUpdated: null, documentsDeleted: null, documentsUnchanged: null, documentsFailed: null,
  removalsHeldBack: null
}

const schedule = (overrides: Partial<SourceSchedule> = {}): SourceSchedule => ({
  schedule: 'daily', timeZone: 'Europe/London', origin: 'default', configured: { schedule: 'daily', timeZone: 'Europe/London' },
  paused: false, nextRun: '2026-01-16T00:00:00Z', waiting: false, ...overrides
})
const source = (overrides: Partial<IngestionSource> = {}): IngestionSource => ({
  name: 'docs/a', sourceType: 'url', enabled: true, config: {}, running: false, lastRun: null, schedule: schedule(),
  documentsWaiting: 0, documentsFailed: 0, ...overrides
})

/** What the server answers to the refreshes from now on. */
function serve(sources: IngestionSource[], runs: IngestionRun[] = [], total = runs.length) {
  get.mockImplementation((path: string) => Promise.resolve({
    data: path === '/ingest/runs'
      ? { runs, total, page: 1, pageSize: 20 }
      : { running: sources.some((s) => s.running), lastResults: [], sources }
  }))
}

const refusal = (statusCode: number, message: string): AppError => ({ code: 'REFUSED', message, statusCode, retryable: false })
const untilTheEnd = { timeout: 0 }

// Vuetify teleports the dialog otherwise
const VDialog = { props: ['modelValue'], template: '<div v-if="modelValue" class="dialog"><slot /></div>' }
let wrapper: VueWrapper

async function mountPage() {
  wrapper = mount(Ingestion, { global: { plugins: [createPinia()], stubs: { VDialog, RouterLink: { template: '<a><slot /></a>' } } } })
  await flushPromises()
}

const button = (text: string, within = '') => wrapper.findAll(`${within} button`).find((b) => b.text() === text)

async function click(text: string, within = '') {
  await button(text, within)!.trigger('click')
  await flushPromises()
}

describe('Ingestion view', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    serve([source()])
  })

  afterEach(() => wrapper.unmount())

  it('does not report a source as complete when its documents failed', async () => {
    await mountPage()

    post.mockResolvedValue({ data: failed })
    await wrapper.get('.v-list-item button').trigger('click')
    await flushPromises()
    expect(post).toHaveBeenLastCalledWith('/ingest/run/docs%2Fa', undefined, untilTheEnd)
    expect(notify.warning).toHaveBeenLastCalledWith('docs/a: 1 document(s) failed. 0 documents stored.')

    post.mockResolvedValue({ data: [failed] })
    await wrapper.findAll('button').find((b) => b.text() === 'Run All Sources')!.trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith(
      'Ingestion completed with errors in 1 source(s). 0 documents stored.'
    )
    expect(notify.success).not.toHaveBeenCalled()
  })

  it('shows removals held back, and approves that number after a confirmation', async () => {
    const reason = 'Removed nothing: the source listed no documents, and has 12 in the index'
    const heldBack = run('succeeded', { removalsHeldBack: 12, removalsHeldBackReason: reason })
    serve([source({ lastRun: heldBack })], [heldBack])
    await mountPage()

    expect(wrapper.get('.v-alert').text()).toContain('12 removal(s) held back.')
    expect(wrapper.get('.v-alert').text()).toContain(reason)
    expect(wrapper.get('[data-testid="history"] tbody').text()).toContain('Removals held back')

    await click('Review removal')
    expect(wrapper.get('.dialog').text()).toContain('Remove 12 document(s)?')
    await click('Cancel')
    expect(post).not.toHaveBeenCalled()

    await click('Review removal')
    post.mockResolvedValue({ data: { ...complete, documentsDeleted: 12 } })
    serve([source({ lastRun: run('succeeded', { documentsDeleted: 12 }) })])
    await click('Remove up to 12')
    expect(post).toHaveBeenCalledExactlyOnceWith('/ingest/run/docs%2Fa?maxRemovals=12', undefined, untilTheEnd)
    expect(notify.success).toHaveBeenCalled()
    expect(wrapper.find('.v-alert').exists()).toBe(false)
  })

  it('warns when a run held back removals', async () => {
    const heldBack = { ...failed, documentsFailed: 0, removalsHeldBack: 12, removalsHeldBackReason: 'why' }
    await mountPage()

    post.mockResolvedValue({ data: heldBack })
    await wrapper.get('.v-list-item button').trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith('docs/a: 12 removal(s) held back. 0 documents stored.')

    post.mockResolvedValue({ data: [heldBack] })
    await wrapper.findAll('button').find((b) => b.text() === 'Run All Sources')!.trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith('Removals held back in 1 source(s). 0 documents stored.')
    expect(notify.success).not.toHaveBeenCalled()
  })

  it('says why a run removed nothing when an approval would not help, and offers none', async () => {
    const reason = 'Removed nothing: 3 document(s) are not listed, but the crawl reached its limit of 500 pages (max-pages)'
    const incomplete = run('succeeded', { removalsHeldBackReason: reason })
    serve([source({ lastRun: incomplete })], [incomplete])
    await mountPage()
    expect(wrapper.get('.v-list-item').text()).toContain(reason)
    expect(wrapper.get('[data-testid="history"] tbody').text()).toContain(reason)
    expect(wrapper.find('.v-alert').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('Review removal')

    post.mockResolvedValue({ data: { ...complete, removalsHeldBackReason: reason } })
    await wrapper.get('.v-list-item button').trigger('click')
    await flushPromises()
    expect(notify.warning).toHaveBeenLastCalledWith(`docs/a: ${reason}. 2 documents stored, to be indexed in the background.`)
    expect(notify.success).not.toHaveBeenCalled()
  })

  it('shows how many documents wait to be indexed, and where to see those that failed', async () => {
    serve([source({ documentsWaiting: 12, documentsFailed: 2 }), source({ name: 'wiki' })])
    await mountPage()
    expect(wrapper.get('[data-testid="source-docs/a"]').text()).toMatch(/To be indexed\s*12 stored document\(s\) wait\s*·\s*2 failed so far/)
    expect(wrapper.get('[data-testid="source-wiki"]').text()).not.toContain('To be indexed')
  })

  describe('running all sources', () => {
    it('names the sources that were not started, and does not count them as failures', async () => {
      await mountPage()
      const notStarted = { ...failed, documentsFailed: 0, sourceName: 'wiki', error: 'already being ingested', notStarted: true }
      post.mockResolvedValue({ data: [complete, notStarted] })
      await click('Run All Sources')
      expect(notify.warning).toHaveBeenCalledExactlyOnceWith(
        'Not started, as another run has them: wiki. 2 documents stored, to be indexed in the background.'
      )
    })

    it('does not call a cancelled run a failure', async () => {
      await mountPage()
      post.mockResolvedValue({ data: [{ ...failed, documentsFailed: 0, error: 'The run was cancelled', cancelled: true }] })
      await click('Run All Sources')
      expect(notify.warning).toHaveBeenCalledExactlyOnceWith('Cancelled: docs/a. 0 documents stored.')
    })

    it('shows why none could be started', async () => {
      await mountPage()
      post.mockRejectedValue(refusal(409, 'already being ingested'))
      await click('Run All Sources')
      expect(wrapper.get('.v-alert').text()).toContain('already being ingested')
    })
  })

  describe('running a source', () => {
    it('offers a run afterwards when it cannot run now, and asks for it only if told to', async () => {
      serve([source({ running: true })])
      await mountPage()
      post.mockRejectedValueOnce(refusal(409, 'already being ingested by another run'))
      await click('Run')
      expect(wrapper.get('.dialog').text()).toContain('already being ingested by another run')
      expect(post).toHaveBeenCalledTimes(1)

      post.mockResolvedValue({ status: 202, data: { source: 'docs/a', message: 'The source runs once more as soon as it can' } })
      await click('Run once more afterwards')
      expect(post).toHaveBeenLastCalledWith('/ingest/run/docs%2Fa?followUp=true', undefined, untilTheEnd)
      expect(wrapper.find('.dialog').exists()).toBe(false)
      expect(notify.info).toHaveBeenCalledExactlyOnceWith('docs/a: The source runs once more as soon as it can.')
    })

    it('does not offer it in place of an approved removal, which it could not do', async () => {
      serve([source({ lastRun: run('succeeded', { removalsHeldBack: 3 }) })])
      await mountPage()
      post.mockRejectedValue(refusal(409, 'already being ingested'))
      await click('Review removal')
      await click('Remove up to 3')
      expect(wrapper.find('.dialog').exists()).toBe(false)
      expect(wrapper.text()).toContain('already being ingested')
    })

    it('tells a failed run, which the server answers with status 500, from a cancelled one', async () => {
      await mountPage()
      const answer = (error: string, cancelled = false) => ({ ...refusal(500, error), details: { ...failed, documentsFailed: 0, error, cancelled } })
      post.mockRejectedValueOnce(answer('no such directory'))
      await click('Run')
      expect(notify.error).toHaveBeenCalledExactlyOnceWith('docs/a failed: no such directory')

      post.mockRejectedValueOnce(answer('The run was cancelled by an administrator', true))
      await click('Run')
      expect(notify.error).toHaveBeenCalledTimes(1)
      expect(notify.info).toHaveBeenCalledExactlyOnceWith('docs/a: the run was cancelled. What it stored stays.')
    })

    it('cancels only after a confirmation that says what stays, and shows a refusal', async () => {
      await mountPage()
      expect(button('Cancel run')).toBeUndefined()
      wrapper.unmount()

      serve([source({ running: true })])
      await mountPage()
      await click('Cancel run')
      expect(wrapper.get('.dialog').text()).toContain('What it stored stays')
      expect(post).not.toHaveBeenCalled()

      post.mockRejectedValueOnce(refusal(409, "Source 'docs/a' has no run to cancel"))
      await click('Cancel the run')
      expect(wrapper.get('.dialog').text()).toContain('has no run to cancel')

      post.mockResolvedValue({ data: { source: 'docs/a', message: 'The run stops after the document it is at' } })
      await click('Cancel the run')
      expect(post).toHaveBeenLastCalledWith('/ingest/run/docs%2Fa/cancel')
      expect(wrapper.find('.dialog').exists()).toBe(false)
    })
  })

  describe('the schedule', () => {
    const card = () => wrapper.get('[data-testid="source-docs/a"]').text()

    it('says where it comes from, and when the source runs next, with a time zone', async () => {
      serve([source()])
      await mountPage()
      expect(card()).toContain('daily (Europe/London), the default of all sources')
      expect(card()).toMatch(/Next run.*2026.*(GMT|UTC|[A-Z]{2,5})/)
      expect(card()).toContain('Idle')
      wrapper.unmount()

      serve([source({ running: true, schedule: schedule({ schedule: '6h', origin: 'source', waiting: true }) })])
      await mountPage()
      expect(card()).toContain('Every 6h, from its own configuration')
      expect(card()).toContain('Once more after this run')
      expect(card()).toContain('Running')
      expect(card()).toContain('Waiting')
      wrapper.unmount()

      serve([source({ schedule: schedule({ schedule: 'off', origin: null, nextRun: null }) })])
      await mountPage()
      expect(card()).toContain('No scheduled runs')
    })

    it('pauses and resumes, and shows what the server answered', async () => {
      await mountPage()
      const paused = source({ schedule: schedule({ paused: true, nextRun: null }) })
      post.mockResolvedValue({ data: paused })
      // Only the answer has the change
      get.mockRejectedValue(refusal(503, 'no database'))
      await click('Pause')
      expect(post).toHaveBeenLastCalledWith('/ingest/sources/docs%2Fa/pause')
      expect(card()).toContain('Paused')
      expect(card()).toContain('None while it is paused')

      post.mockRejectedValue(refusal(409, 'disabled in the configuration'))
      await click('Resume')
      expect(post).toHaveBeenLastCalledWith('/ingest/sources/docs%2Fa/resume')
      expect(wrapper.text()).toContain('disabled in the configuration')
    })

    it('is set in a dialog, which shows a refusal and keeps what was typed', async () => {
      await mountPage()
      await click('Schedule')
      const [expression, timeZone] = wrapper.findAll<HTMLInputElement>('.dialog input')
      expect([expression.element.value, timeZone.element.value]).toEqual(['daily', 'Europe/London'])
      await expression.setValue('every day')
      await timeZone.setValue('')

      // Another administrator changes it meanwhile
      serve([source({ schedule: schedule({ schedule: '1h', origin: 'api' }) })])
      await wrapper.get('[aria-label="Refresh"]').trigger('click')
      await flushPromises()
      expect(card()).toContain('Every 1h')
      expect([expression.element.value, timeZone.element.value]).toEqual(['every day', ''])

      put.mockRejectedValueOnce(refusal(400, "Invalid ingestion schedule 'every day'"))
      await wrapper.get('.dialog form').trigger('submit')
      await flushPromises()
      expect(put).toHaveBeenLastCalledWith('/ingest/sources/docs%2Fa/schedule', { schedule: 'every day', timeZone: undefined })
      expect(wrapper.get('.dialog').text()).toContain("Invalid ingestion schedule 'every day'")
      expect(expression.element.value).toBe('every day')

      const changed = source({ schedule: schedule({ schedule: '0 5 * * *', origin: 'api' }) })
      serve([changed])
      put.mockResolvedValue({ data: changed })
      await expression.setValue('0 5 * * *')
      await wrapper.get('.dialog form').trigger('submit')
      await flushPromises()
      expect(wrapper.find('.dialog').exists()).toBe(false)
      expect(card()).toContain('0 5 * * * (Europe/London), changed by an administrator')
      expect(card()).toContain('Configured: daily (Europe/London)')
    })

    it('goes back to the configured one, if another one applies', async () => {
      await mountPage()
      await click('Schedule')
      expect(button('Use the configured one')).toBeUndefined()
      wrapper.unmount()

      serve([source({ schedule: schedule({ schedule: '1h', origin: 'api' }) })])
      await mountPage()
      await click('Schedule')
      del.mockResolvedValue({ data: source() })
      serve([source()])
      await click('Use the configured one')
      expect(del).toHaveBeenCalledExactlyOnceWith('/ingest/sources/docs%2Fa/schedule')
      expect(wrapper.find('.dialog').exists()).toBe(false)
      expect(card()).toContain('the default of all sources')
    })
  })

  it('offers nothing for a disabled source', async () => {
    serve([source({ enabled: false, schedule: null, lastRun: run('succeeded', { removalsHeldBack: 3 }) })])
    await mountPage()
    const card = wrapper.get('[data-testid="source-docs/a"]')
    expect(card.text()).toContain('Disabled')
    expect(card.findAll('button')).toHaveLength(0)
  })

  describe('the history', () => {
    const row = (id: number) => wrapper.get(`[data-testid="run-${id}"]`)

    it('tells interrupted and cancelled runs from failed ones, and unknown counts from none', async () => {
      serve([source()], [
        run('succeeded', { id: 5, trigger: 'manual' }),
        run('failed', { ...unknownCounts, id: 4, error: 'no such directory' }),
        run('cancelled', { ...unknownCounts, id: 3 }),
        run('interrupted', { ...unknownCounts, id: 2, endedAt: null, error: 'The run was interrupted' }),
        run('succeeded_with_failures', { id: 1, documentsFailed: 2 })
      ])
      await mountPage()
      const cells = (id: number) => row(id).findAll('td').map((td) => td.text())
      const known = (id: number) => cells(id).filter((_, column) => column !== 2)
      expect(known(5)).toEqual(['Succeeded', 'docs/a', 'On request', '5.0s', '0', '0', '0', '7', '0'])
      expect(known(4)).toEqual(['Failedno such directory.', 'docs/a', 'Schedule', '5.0s', '-', '-', '-', '-', '-'])
      expect(known(3)).toEqual(['CancelledWhat it stored stays.', 'docs/a', 'Schedule', '5.0s', '-', '-', '-', '-', '-'])
      expect(known(2)).toEqual(['InterruptedThe run was interrupted.', 'docs/a', 'Schedule', '-', '-', '-', '-', '-', '-'])
      expect(cells(1)[0]).toBe('Some documents failed')
      const icons = [4, 3, 2].map((id) => row(id).get('.v-chip .v-icon').classes().join(' '))
      expect(new Set(icons).size).toBe(3)
    })

    it('says why documents failed, for the run they failed in and on the card of the source', async () => {
      const failures = [{ document: 'https://example.com/a', error: 'HTTP 404: Not Found' }]
      const partly = run('succeeded_with_failures', { id: 2, documentsFailed: 12, failures })
      serve([source({ lastRun: partly })], [partly, run('succeeded', { id: 1 })])
      await mountPage()

      for (const place of [row(2), wrapper.get('[data-testid="source-docs/a"]')]) {
        expect(place.get('summary').text()).toBe('Why 12 document(s) failed')
        expect(place.get('details').text()).toContain('https://example.com/a: HTTP 404: Not Found')
        expect(place.get('details').text()).toContain('And 11 more.')
      }
      expect(row(1).find('details').exists()).toBe(false)
    })

    it('asks the server for one source, and for another page', async () => {
      const gone = run('succeeded', { source: 'gone' })
      serve([source()], [gone], 45)
      await mountPage()
      const select = wrapper.getComponent({ name: 'VSelect' })
      expect(select.props('items')).toEqual(['docs/a', 'gone'])

      await wrapper.getComponent({ name: 'VPagination' }).vm.$emit('update:modelValue', 3)
      await flushPromises()
      expect(get).toHaveBeenLastCalledWith('/ingest/runs', { params: { source: undefined, page: 3, pageSize: 20 } })
      await select.vm.$emit('update:modelValue', 'gone')
      await flushPromises()
      expect(get).toHaveBeenLastCalledWith('/ingest/runs', { params: { source: 'gone', page: 1, pageSize: 20 } })
    })
  })

  it('shows when the state could not be refreshed, and keeps the last one', async () => {
    await mountPage()
    get.mockRejectedValue(refusal(503, 'no database'))
    await wrapper.get('[aria-label="Refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('no database')
    expect(wrapper.text()).toContain('What you see is from')
    expect(wrapper.find('[data-testid="source-docs/a"]').exists()).toBe(true)
  })

  it('stops refreshing when the page is left', async () => {
    vi.useFakeTimers()
    try {
      serve([source({ running: true })])
      await mountPage()
      wrapper.unmount()
      get.mockClear()
      await vi.advanceTimersByTimeAsync(120_000)
      expect(get).not.toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  })
})
