import client from './client'
import { isAppError } from '@/composables/useApiError'
import type {
  IngestionAccepted,
  IngestionRunListResponse,
  IngestionSource,
  IngestionStatus,
  IngestResult,
  ScheduleRequest
} from '@/types/api'

// Answered when the run ends, which can take hours
const untilTheEnd = { timeout: 0 }

export async function getStatus(): Promise<IngestionStatus> {
  const response = await client.get<IngestionStatus>('/ingest/status')
  return response.data
}

/** A page of the history of runs, newest first: of one source, or of all. */
export async function getRuns(source: string | null, page: number, pageSize: number): Promise<IngestionRunListResponse> {
  const response = await client.get<IngestionRunListResponse>('/ingest/runs', {
    params: { source: source ?? undefined, page, pageSize }
  })
  return response.data
}

export async function runAllSources(): Promise<IngestResult[]> {
  const response = await client.post<IngestResult[]>('/ingest/run', undefined, untilTheEnd)
  return response.data
}

/**
 * Run a source, and wait for the result. Also resolves when the run failed: `error` says why.
 *
 * `maxRemovals`: the run may remove up to that many documents, in place of the source's removal limit.
 * `followUp`: if the source cannot run now, it runs later, and the answer does not wait for that.
 */
export async function runSource(
  sourceName: string,
  options: { maxRemovals?: number } | { followUp: true } = {}
): Promise<IngestResult | IngestionAccepted> {
  const query = new URLSearchParams(Object.entries(options).map(([name, value]) => [name, String(value)])).toString()
  try {
    const response = await client.post<IngestResult | IngestionAccepted>(
      `/ingest/run/${encodeURIComponent(sourceName)}${query && `?${query}`}`, undefined, untilTheEnd
    )
    return response.data
  } catch (e) {
    // A run that failed is answered with status 500 and its result
    if (isAppError(e) && e.details && 'sourceName' in e.details) return e.details as unknown as IngestResult
    throw e
  }
}

export async function cancelRun(sourceName: string): Promise<IngestionAccepted> {
  const response = await client.post<IngestionAccepted>(`/ingest/run/${encodeURIComponent(sourceName)}/cancel`)
  return response.data
}

const sourcePath = (sourceName: string) => `/ingest/sources/${encodeURIComponent(sourceName)}`

// These answer with the source as it is then

export async function setSchedule(sourceName: string, schedule: ScheduleRequest): Promise<IngestionSource> {
  const response = await client.put<IngestionSource>(`${sourcePath(sourceName)}/schedule`, schedule)
  return response.data
}

/** Go back to the configured schedule. */
export async function resetSchedule(sourceName: string): Promise<IngestionSource> {
  const response = await client.delete<IngestionSource>(`${sourcePath(sourceName)}/schedule`)
  return response.data
}

export async function setPaused(sourceName: string, paused: boolean): Promise<IngestionSource> {
  const response = await client.post<IngestionSource>(`${sourcePath(sourceName)}/${paused ? 'pause' : 'resume'}`)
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
