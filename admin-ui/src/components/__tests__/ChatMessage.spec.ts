import { describe, it, expect, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ChatMessage from '../ChatMessage.vue'
import type { ChatMessage as Message } from '@/types/api'

vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))

const answer: Message = { id: 'm1', role: 'assistant', content: 'An answer.', timestamp: new Date() }
const notice = (message: Message) => mount(ChatMessage, { props: { message } }).find('[data-test="keyword-only"]')

describe('ChatMessage', () => {
  it('says so when an answer uses keyword matches only', () => {
    expect(notice({ ...answer, keywordOnly: true }).text()).toContain('keyword matches only')
  })

  it('shows no such notice on other answers, or on stored ones, where it is not known', () => {
    expect(notice({ ...answer, keywordOnly: false }).exists()).toBe(false)
    expect(notice(answer).exists()).toBe(false)
  })
})
