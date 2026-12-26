import client from './client'
import type { IndexesResponse, IndexStatus, RebuildEstimate } from '@/types/api'

// The estimate reads the text of every document, and a switch or a removal waits for writes and searches
const slow = { timeout: 300000 }

export async function getIndexes(): Promise<IndexStatus[]> {
  const response = await client.get<IndexesResponse>('/index')
  return response.data.indexes
}

export async function estimateRebuild(signal?: AbortSignal): Promise<RebuildEstimate> {
  const response = await client.get<RebuildEstimate>('/index/estimate', { ...slow, signal })
  return response.data
}

/** Refused if the server that answers would send the documents elsewhere than the estimate says. */
export async function startRebuild(estimate: RebuildEstimate, acceptMissingDocuments: boolean): Promise<void> {
  const { embeddingProvider, address, destination, embeddingModel } = estimate
  await client.post('/index/rebuild', { acceptMissingDocuments, embeddingProvider, address, destination, embeddingModel }, slow)
}

export async function pauseRebuild(id: number): Promise<void> {
  await client.put(`/index/${id}/pause`)
}

export async function resumeRebuild(id: number): Promise<void> {
  await client.put(`/index/${id}/resume`)
}

export async function activateIndex(id: number, evenIfIncomplete: boolean): Promise<void> {
  await client.put(`/index/${id}/activate`, { evenIfIncomplete }, slow)
}

/** Try a failed document again now, or all without an id. */
export async function retryFailed(id: number, documentId?: string): Promise<void> {
  await client.post(`/index/${id}/retry`, { documentId })
}

export async function removeIndex(id: number): Promise<void> {
  await client.delete(`/index/${id}`, slow)
}
