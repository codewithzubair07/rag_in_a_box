import { describe, it, expect, beforeEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import type { ChatMessageRecord, ChatSession } from '@/types/api'

vi.mock('@/api/chat', () => ({ sendMessage: vi.fn(), sendMessageStream: vi.fn(), getSession: vi.fn() }))

import * as chatApi from '@/api/chat'
import { useChatStore } from '../chat'

const api = vi.mocked(chatApi)

const session: ChatSession = {
  id: 's1', collectionPattern: '*', messageCount: 0, createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z', isArchived: false
}
const record = (id: string, role: 'user' | 'assistant'): ChatMessageRecord => ({
  id, sessionId: 's1', role, content: role, createdAt: '2026-01-01T00:00:00Z', messageIndex: 0
})

describe('chat store', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    useChatStore().currentSession = { ...session }
  })

  it('keeps on the answer whether it uses keyword matches only', async () => {
    const store = useChatStore()
    api.sendMessage.mockResolvedValue({
      userMessage: record('m1', 'user'), assistantMessage: { ...record('m2', 'assistant'), citations: [2, 1] }, keywordOnly: true
    })
    await store.sendMessageNonStreaming('q')
    expect(store.messages.map((m) => m.keywordOnly)).toEqual([undefined, true])
    expect(store.messages.map((m) => m.citations)).toEqual([undefined, [2, 1]])
  })

  it('keeps it for a streamed answer too', async () => {
    const store = useChatStore()
    api.sendMessageStream.mockImplementation((_session, _request, callbacks) => {
      callbacks.onStart?.('q1', 'm1')
      callbacks.onAnswer?.('An answer.', true, [2, 1])
      callbacks.onComplete?.('q1', 0)
      return new AbortController()
    })
    await store.sendMessageStreaming('q')
    expect(store.messages.map((m) => m.keywordOnly)).toEqual([undefined, true])
    expect(store.messages.map((m) => m.citations)).toEqual([undefined, [2, 1]])
  })

  it('preserves citations on historical messages, distinguishing missing and empty', async () => {
    const store = useChatStore()
    api.getSession.mockResolvedValue({
      session, messages: [
        { ...record('m1', 'user'), citations: null },
        { ...record('m2', 'assistant'), citations: [2, 1] },
        { ...record('m3', 'assistant'), citations: [] },
        record('m4', 'assistant')
      ]
    })
    await store.selectSession('s1')
    expect(store.messages.map((m) => m.citations)).toEqual([undefined, [2, 1], [], undefined])
  })
})
