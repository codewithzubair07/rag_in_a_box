import client from './client'
import type { IngestionStatus, IngestResult } from '@/types/api'

export async function getStatus(): Promise<IngestionStatus> {
  const response = await client.get<IngestionStatus>('/ingest/status')
  return response.data
}

export async function runAllSources(): Promise<IngestResult[]> {
  const response = await client.post<IngestResult[]>('/ingest/run')
  return response.data
}

export async function runSource(sourceName: string): Promise<IngestResult> {
  const response = await client.post<IngestResult>(`/ingest/run/${encodeURIComponent(sourceName)}`)
  return response.data
}

/** Also resolves when the page failed or was empty: see the counts. The result does not say why. */
export async function ingestUrl(url: string, metadata?: Record<string, string>): Promise<IngestResult> {
  const response = await client.post<IngestResult>('/ingest/url', { urls: [url], metadata }, {
    // The server tries a page that does not answer three times, 30 seconds each
    timeout: 120000
  })
  return response.data
}
