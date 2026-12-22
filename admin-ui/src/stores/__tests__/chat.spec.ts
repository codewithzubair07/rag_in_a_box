import { describe, it, expect, beforeEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import type { ChatMessageRecord, ChatSession } from '@/types/api'

vi.mock('@/api/chat', () => ({ sendMessage: vi.fn(), sendMessageStream: vi.fn() }))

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
      userMessage: record('m1', 'user'), assistantMessage: record('m2', 'assistant'), keywordOnly: true
    })
    await store.sendMessageNonStreaming('q')
    expect(store.messages.map((m) => m.keywordOnly)).toEqual([undefined, true])
  })

  it('keeps it for a streamed answer too', async () => {
    const store = useChatStore()
    api.sendMessageStream.mockImplementation((_session, _request, callbacks) => {
      callbacks.onStart?.('q1', 'm1')
      callbacks.onAnswer?.('An answer.', true)
      callbacks.onComplete?.('q1', 0)
      return new AbortController()
    })
    await store.sendMessageStreaming('q')
    expect(store.messages.map((m) => m.keywordOnly)).toEqual([undefined, true])
  })
})
