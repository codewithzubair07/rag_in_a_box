import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import type { IngestionFailure } from '@/types/api'
import FailedDocuments from '../FailedDocuments.vue'

const failure = (n: number): IngestionFailure => ({ document: `doc-${n}.pdf`, error: `reason ${n}` })
const show = (documentsFailed: number | null, failures: IngestionFailure[]) =>
  mount(FailedDocuments, { props: { run: { documentsFailed, failures } } })

describe('FailedDocuments', () => {
  it('names each document and why it failed, closed at first', () => {
    const wrapper = show(2, [failure(1), failure(2)])

    expect(wrapper.get('details').attributes('open')).toBeUndefined()
    expect(wrapper.get('summary').text()).toBe('Why 2 document(s) failed')
    expect(wrapper.findAll('li').map((li) => li.text())).toEqual(['doc-1.pdf: reason 1', 'doc-2.pdf: reason 2'])
    expect(wrapper.text()).not.toContain('more')
  })

  it('says how many it does not name', () => {
    const wrapper = show(1250, [failure(1), failure(2)])

    expect(wrapper.get('summary').text()).toBe(`Why ${(1250).toLocaleString()} document(s) failed`)
    expect(wrapper.text()).toContain(`And ${(1248).toLocaleString()} more.`)
  })

  it.each([
    ['nothing failed', 0],
    ['the run did not reach its end', null],
    ['the run is from before the reasons were recorded', 3]
  ])('shows nothing if %s', (_, documentsFailed) => {
    expect(show(documentsFailed, []).find('details').exists()).toBe(false)
  })

  it('shows a document that failed twice both times, and what the server sent as text', () => {
    const page = 'https://docs.example.com/a?token=****'
    const wrapper = show(2, [{ document: page, error: 'HTTP 403' }, { document: page, error: '<img src=x onerror=alert(1)>' }])

    expect(wrapper.findAll('li')).toHaveLength(2)
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('<img src=x onerror=alert(1)>')
  })
})
