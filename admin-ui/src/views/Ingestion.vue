<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import * as ingestionApi from '@/api/ingestion'
import type { IngestionRun, IngestionRunState, IngestionSource, IngestResult, ScheduleRequest } from '@/types/api'
import { useIngestionStore } from '@/stores/ingestion'
import { useWebSocketStore } from '@/stores/websocket'
import { useNotification } from '@/composables/useNotification'
import { isHttpStatus, toAppError, type AppError } from '@/composables/useApiError'
import ErrorAlert from '@/components/ErrorAlert.vue'
import FailedDocuments from '@/components/FailedDocuments.vue'

const notification = useNotification()
const wsStore = useWebSocketStore()
const store = useIngestionStore()

const findSource = (name: string) => store.sources.find((s) => s.name === name)

// Vuetify gives the focus back only to a dialog's own activator
let opener: HTMLElement | null = null
const rememberFocus = () => { opener = document.activeElement as HTMLElement | null }
const returnFocus = () => opener?.focus()

const actionError = ref<AppError | null>(null)

// Runs. The server knows best what can run, so it is asked, also while the source is being run

/** A run ends before its documents are indexed. */
const stored = (count: number) => `${count} documents stored${count ? ', to be indexed in the background' : ''}.`

async function runAllSources() {
  actionError.value = null
  try {
    const results = await store.request(null, ingestionApi.runAllSources)
    const totalDocs = results.reduce((sum, r) => sum + r.documentsAdded + r.documentsUpdated, 0)
    const notStarted = results.filter(r => r.notStarted)
    const cancelled = results.filter(r => r.cancelled)
    const failures = results.filter(r => (r.error || r.documentsFailed > 0) && !r.notStarted && !r.cancelled).length
    const heldBack = results.filter(r => r.removalsHeldBackReason).length
    const names = (some: IngestResult[]) => some.map(r => r.sourceName).join(', ')

    const problems = [
      failures > 0 && `Ingestion completed with errors in ${failures} source(s).`,
      heldBack > 0 && `Removals held back in ${heldBack} source(s).`,
      cancelled.length > 0 && `Cancelled: ${names(cancelled)}.`,
      notStarted.length > 0 && `Not started, as another run has them: ${names(notStarted)}.`
    ].filter(Boolean)
    if (problems.length > 0) {
      notification.warning(`${problems.join(' ')} ${stored(totalDocs)}`)
    } else {
      notification.success(`Ingestion complete! ${stored(totalDocs)}`)
    }
  } catch (e) {
    actionError.value = toAppError(e)
  }
}

async function runSingleSource(name: string, options?: { maxRemovals: number } | { followUp: true }) {
  actionError.value = null
  try {
    const result = await store.request(name, () => ingestionApi.runSource(name, options))
    if ('message' in result) {
      notification.info(`${name}: ${result.message}.`)
      return
    }
    const totalDocs = result.documentsAdded + result.documentsUpdated

    if (result.cancelled) {
      notification.info(`${name}: the run was cancelled. What it stored stays.`)
    } else if (result.error) {
      notification.error(`${name} failed: ${result.error}`)
    } else if (result.documentsFailed > 0) {
      notification.warning(`${name}: ${result.documentsFailed} document(s) failed. ${stored(totalDocs)}`)
    } else if (result.removalsHeldBack > 0) {
      notification.warning(`${name}: ${result.removalsHeldBack} removal(s) held back. ${stored(totalDocs)}`)
    } else if (result.removalsHeldBackReason) {
      notification.warning(`${name}: ${result.removalsHeldBackReason}. ${stored(totalDocs)}`)
    } else {
      notification.success(`${name} complete! ${stored(totalDocs)}`)
    }
  } catch (e) {
    const error = toAppError(e)
    // A follow-up run cannot take over an approval of removals
    if (isHttpStatus(error, 409) && !options) askFor('followUp', name, error.message)
    else actionError.value = error
  }
}

// Confirmations: cancel a run, or run once more after the one that is in the way
const confirmDialog = ref(false)
const confirming = ref<{ action: 'cancel' | 'followUp'; source: string; reason?: string }>({ action: 'cancel', source: '' })
const confirmError = ref<AppError | null>(null)
const busy = ref(false)

function askFor(action: 'cancel' | 'followUp', source: string, reason?: string) {
  rememberFocus()
  confirming.value = { action, source, reason }
  confirmError.value = null
  confirmDialog.value = true
}

function runAfterwards() {
  confirmDialog.value = false
  runSingleSource(confirming.value.source, { followUp: true })
}

async function cancelRun() {
  busy.value = true
  confirmError.value = null
  try {
    const { source, message } = await ingestionApi.cancelRun(confirming.value.source)
    notification.info(`${source}: ${message}.`)
    confirmDialog.value = false
  } catch (e) {
    confirmError.value = toAppError(e)
  } finally {
    await store.load()
    busy.value = false
  }
}

// Held-back removals
const removalDialog = ref(false)
const removalToApprove = ref({ source: '', count: 0 })

function askToRemove(run: IngestionRun) {
  rememberFocus()
  removalToApprove.value = { source: run.source, count: run.removalsHeldBack ?? 0 }
  removalDialog.value = true
}

function removeHeldBack() {
  removalDialog.value = false
  runSingleSource(removalToApprove.value.source, { maxRemovals: removalToApprove.value.count })
}

// Pause and schedule. The server answers with the source as it is then
const pausing = ref<string | null>(null)

async function setPaused(source: IngestionSource, paused: boolean) {
  pausing.value = source.name
  actionError.value = null
  try {
    await store.changed(await ingestionApi.setPaused(source.name, paused))
  } catch (e) {
    actionError.value = toAppError(e)
    await store.load()
  } finally {
    pausing.value = null
  }
}

const scheduleDialog = ref(false)
const scheduleError = ref<AppError | null>(null)
// Copies: a refresh does not touch what is typed here
const scheduleForm = ref({ source: '', schedule: '', timeZone: '' })
/** The configured schedule, if another one applies. */
const replacedSchedule = computed(() => {
  const schedule = findSource(scheduleForm.value.source)?.schedule
  return schedule?.origin === 'api' ? schedule.configured : null
})

function openSchedule(source: IngestionSource) {
  rememberFocus()
  scheduleForm.value = { source: source.name, schedule: source.schedule!.schedule, timeZone: source.schedule!.timeZone }
  scheduleError.value = null
  scheduleDialog.value = true
}

async function changeSchedule(request: () => Promise<IngestionSource>) {
  busy.value = true
  scheduleError.value = null
  try {
    await store.changed(await request())
    scheduleDialog.value = false
  } catch (e) {
    scheduleError.value = toAppError(e)
    await store.load()
  } finally {
    busy.value = false
  }
}

function saveSchedule() {
  const { source, schedule, timeZone } = scheduleForm.value
  return changeSchedule(() => ingestionApi.setSchedule(source, { schedule, timeZone: timeZone.trim() || undefined }))
}

const resetSchedule = () => changeSchedule(() => ingestionApi.resetSchedule(scheduleForm.value.source))

// Texts

function getSourceIcon(sourceType: string): string {
  switch (sourceType) {
    case 'directory': return 'mdi-folder'
    case 'url': return 'mdi-web'
    case 'database': return 'mdi-database'
    default: return 'mdi-file-document'
  }
}

function getSourceColor(sourceType: string): string {
  switch (sourceType) {
    case 'directory': return 'primary'
    case 'url': return 'secondary'
    case 'database': return 'accent'
    default: return 'grey'
  }
}

function formatDuration(run: IngestionRun): string | null {
  if (!run.endedAt) return null
  const ms = Date.parse(run.endedAt) - Date.parse(run.startedAt)
  if (ms < 1000) return `${ms}ms`
  if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`
  return `${(ms / 60000).toFixed(1)}m`
}

/** In the reader's time zone, which it names. */
function formatDate(date: string | null | undefined): string {
  if (!date) return '-'
  return new Date(date).toLocaleString(undefined, {
    year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', timeZoneName: 'short'
  })
}

interface Badge { label: string; icon: string; color?: string }

const states: Record<IngestionRunState, Badge> = {
  running: { label: 'Running', icon: 'mdi-progress-clock', color: 'info' },
  succeeded: { label: 'Succeeded', icon: 'mdi-check-circle', color: 'success' },
  succeeded_with_failures: { label: 'Some documents failed', icon: 'mdi-alert', color: 'warning' },
  failed: { label: 'Failed', icon: 'mdi-alert-circle', color: 'error' },
  cancelled: { label: 'Cancelled', icon: 'mdi-cancel' },
  interrupted: { label: 'Interrupted', icon: 'mdi-lan-disconnect' }
}

const triggers = { schedule: 'Schedule', startup: 'Server start', manual: 'On request', manual_all: 'Run of all sources' }

const origins = { source: 'from its own configuration', default: 'the default of all sources', api: 'changed by an administrator' }

function badges(source: IngestionSource): Badge[] {
  const badges: Badge[] = []
  if (!source.enabled) badges.push({ label: 'Disabled', icon: 'mdi-minus-circle-outline' })
  if (source.running) badges.push(states.running)
  if (source.schedule?.waiting) badges.push({ label: 'Waiting', icon: 'mdi-timer-sand', color: 'info' })
  if (source.schedule?.paused) badges.push({ label: 'Paused', icon: 'mdi-pause' })
  return badges.length ? badges : [{ label: 'Idle', icon: 'mdi-sleep' }]
}

function scheduleText({ schedule, timeZone }: ScheduleRequest): string {
  if (schedule.toLowerCase() === 'off') return 'No scheduled runs'
  // The time zone means nothing to an interval
  return /^\d+\s*[smhd]$/i.test(schedule) ? `Every ${schedule}` : `${schedule} (${timeZone})`
}

function nextRunText({ running, schedule }: IngestionSource): string {
  if (!schedule) return '-'
  const due = schedule.paused ? 'None while it is paused' : schedule.nextRun ? formatDate(schedule.nextRun) : 'None'
  if (!schedule.waiting) return due
  return `${running ? 'Once more after this run' : 'As soon as it can'}. Next due: ${due}`
}

/** What the run did, null if that is not known. */
function changes(run: IngestionRun): string | null {
  if (run.documentsAdded === null) return null
  const parts = [
    [run.documentsAdded, 'added'], [run.documentsUpdated, 'updated'], [run.documentsDeleted, 'deleted'], [run.documentsFailed, 'failed']
  ].filter(([n]) => n).map(([n, what]) => `${n} ${what}`)
  return parts.join(', ') || 'no changes'
}

function notes(run: IngestionRun): string {
  return [
    run.removalsHeldBack ? `Removals held back: ${run.removalsHeldBack}. ${run.removalsHeldBackReason ?? ''}` : run.removalsHeldBackReason,
    run.error,
    run.state === 'cancelled' && 'What it stored stays.'
  ].filter(Boolean).map((note) => String(note).trim().replace(/([^.!?])$/, '$1.')).join(' ')
}

const counts = ['documentsAdded', 'documentsUpdated', 'documentsDeleted', 'documentsUnchanged', 'documentsFailed'] as const

// Also sources that are not configured any more, and one-shot requests, once they are seen
const historySources = computed(() => {
  const seen = [store.historySource, ...(store.history?.runs.map((r) => r.source) ?? [])].filter((s) => s !== null)
  return [...new Set([...store.sources.map((s) => s.name), ...seen])]
})
const historyPages = computed(() => (store.history ? Math.ceil(store.history.total / store.history.pageSize) : 0))

/** For screen readers, which read out each change. */
const announcement = computed(() => {
  if (!store.status) return ''
  const running = store.sources.filter((s) => s.running).map((s) => s.name)
  return running.length ? `Running: ${running.join(', ')}` : 'No source is running'
})

onMounted(() => store.watch())
onUnmounted(() => store.unwatch())
// The server tells when a run starts or ends
watch(() => wsStore.ingestionProgress, () => store.load(), { deep: true })
</script>

<template>
  <div>
    <div class="d-flex flex-wrap align-center ga-2 mb-6">
      <h1 class="text-headline-large">Ingestion Dashboard</h1>
      <v-spacer></v-spacer>
      <v-chip
        v-if="wsStore.isConnected"
        color="success"
        size="small"
        variant="outlined"
        class="mr-2"
      >
        <v-icon start size="small">mdi-access-point</v-icon>
        <span class="text-high-emphasis">Live</span>
      </v-chip>
      <v-btn color="primary" @click="runAllSources" :loading="store.requested.has(null)">
        <v-icon start>mdi-play</v-icon>
        Run All Sources
      </v-btn>
    </div>

    <div class="sr-only" role="status">{{ announcement }}</div>

    <ErrorAlert :error="actionError" class="server-text" dismissible @dismiss="actionError = null" />
    <ErrorAlert :error="store.error" :on-retry="store.load" />
    <p v-if="store.error && store.refreshedAt" class="mb-4">
      The state could not be refreshed. What you see is from {{ store.refreshedAt.toLocaleTimeString() }}.
    </p>

    <!-- Overall Status Card -->
    <v-card class="mb-4">
      <v-card-title class="d-flex align-center">
        <v-icon start>mdi-information</v-icon>
        System Status
        <v-spacer></v-spacer>
        <v-btn icon size="small" aria-label="Refresh" @click="store.load()" :loading="store.loading">
          <v-icon>mdi-refresh</v-icon>
        </v-btn>
      </v-card-title>
      <v-card-text>
        <v-row>
          <v-col cols="6" sm="3">
            <div class="text-body-small text-medium-emphasis">Status</div>
            <v-chip v-if="store.status" :color="store.status.running ? 'info' : 'success'" size="small">
              <v-icon start size="small">{{ store.status.running ? 'mdi-loading mdi-spin' : 'mdi-check-circle' }}</v-icon>
              <span class="text-high-emphasis">{{ store.status.running ? 'Running' : 'Idle' }}</span>
            </v-chip>
            <template v-else>-</template>
          </v-col>
          <v-col cols="6" sm="3">
            <div class="text-body-small text-medium-emphasis">Sources</div>
            <div class="text-body-large">
              {{ store.sources.filter(s => s.enabled).length }} / {{ store.sources.length }} enabled
            </div>
          </v-col>
          <v-col cols="6" sm="3">
            <div class="text-body-small text-medium-emphasis">Last Run</div>
            <div class="text-body-medium">{{ formatDate(store.status?.lastRun) }}</div>
          </v-col>
          <v-col cols="6" sm="3">
            <div class="text-body-small text-medium-emphasis">Next Scheduled</div>
            <div class="text-body-medium">{{ formatDate(store.status?.nextScheduledRun) }}</div>
          </v-col>
        </v-row>
      </v-card-text>
    </v-card>

    <!-- Sources List -->
    <v-card class="mb-4">
      <v-card-title tag="h2">
        <v-icon start>mdi-source-branch</v-icon>
        Ingestion Sources
      </v-card-title>

      <v-skeleton-loader v-if="store.loading && !store.status" type="list-item@3"></v-skeleton-loader>

      <v-list v-else-if="store.sources.length">
        <template v-for="(source, index) in store.sources" :key="source.name">
          <v-divider v-if="index > 0"></v-divider>

          <v-list-item class="py-4" :data-testid="`source-${source.name}`">
            <div class="d-flex flex-wrap align-center ga-2">
              <v-avatar :color="getSourceColor(source.sourceType)" size="32">
                <v-icon color="white" size="small">{{ getSourceIcon(source.sourceType) }}</v-icon>
              </v-avatar>
              <h3 class="text-body-large font-weight-medium server-text">{{ source.name }}</h3>
              <v-chip v-for="badge in badges(source)" :key="badge.label" size="small" :color="badge.color" :prepend-icon="badge.icon">
                <span class="text-high-emphasis">{{ badge.label }}</span>
              </v-chip>
            </div>

            <div class="text-body-small text-medium-emphasis server-text mt-2">
              {{ [source.sourceType, ...Object.entries(source.config).map(([key, value]) => `${key}: ${value}`)].join(' · ') }}
            </div>

            <v-progress-linear
              v-if="source.running"
              indeterminate
              color="primary"
              :aria-label="`${source.name} is running`"
              height="6"
              rounded
              class="mt-2"
            ></v-progress-linear>

            <v-table density="compact" class="facts mt-2">
              <tbody>
                <tr>
                  <th scope="row">Last run</th>
                  <td class="server-text">
                    <template v-if="source.lastRun">
                      <v-chip
                        size="small"
                        :color="states[source.lastRun.state].color"
                        :prepend-icon="states[source.lastRun.state].icon"
                        class="mr-2"
                      >
                        <span class="text-high-emphasis">{{ states[source.lastRun.state].label }}</span>
                      </v-chip>
                      {{ [formatDate(source.lastRun.startedAt), formatDuration(source.lastRun), changes(source.lastRun)].filter(Boolean).join(' · ') }}
                      <!-- Removals held back have an alert below -->
                      <div v-if="!source.lastRun.removalsHeldBack && notes(source.lastRun)">{{ notes(source.lastRun) }}</div>
                      <FailedDocuments :run="source.lastRun" />
                    </template>
                    <template v-else>None yet</template>
                  </td>
                </tr>
                <tr>
                  <th scope="row">Schedule</th>
                  <td class="server-text">
                    <template v-if="source.schedule">
                      {{ scheduleText(source.schedule) }}<template v-if="source.schedule.origin">, {{ origins[source.schedule.origin] }}</template>
                      <div v-if="source.schedule.origin === 'api'">Configured: {{ scheduleText(source.schedule.configured) }}</div>
                    </template>
                    <template v-else>None: the source is disabled in the configuration</template>
                  </td>
                </tr>
                <tr v-if="source.schedule">
                  <th scope="row">Next run</th>
                  <td>{{ nextRunText(source) }}</td>
                </tr>
                <tr v-if="source.documentsWaiting">
                  <th scope="row">To be indexed</th>
                  <td>
                    {{ source.documentsWaiting.toLocaleString() }} stored document(s) wait
                    <template v-if="source.documentsFailed">
                      · <router-link to="/search-index">{{ source.documentsFailed.toLocaleString() }} failed so far</router-link>
                    </template>
                  </td>
                </tr>
              </tbody>
            </v-table>

            <v-alert
              v-if="source.lastRun?.removalsHeldBack"
              type="warning"
              variant="tonal"
              density="compact"
              class="mt-2"
            >
              <div class="text-high-emphasis server-text">
                <strong>{{ source.lastRun.removalsHeldBack }} removal(s) held back.</strong>
                {{ source.lastRun.removalsHeldBackReason }}
              </div>
              <v-btn
                v-if="source.enabled"
                size="small"
                variant="outlined"
                class="mt-2 text-high-emphasis"
                :disabled="source.running"
                @click="askToRemove(source.lastRun)"
              >
                Review removal
              </v-btn>
            </v-alert>

            <div v-if="source.enabled || source.running" class="d-flex flex-wrap ga-2 mt-2">
              <v-btn
                v-if="source.enabled"
                size="small"
                variant="tonal"
                color="primary"
                prepend-icon="mdi-play"
                :aria-label="`Run ${source.name}`"
                :loading="store.requested.has(source.name) && !source.running"
                @click="runSingleSource(source.name)"
              >
                Run
              </v-btn>
              <v-btn
                v-if="source.running"
                size="small"
                variant="tonal"
                prepend-icon="mdi-stop"
                :aria-label="`Cancel run of ${source.name}`"
                @click="askFor('cancel', source.name)"
              >
                Cancel run
              </v-btn>
              <template v-if="source.schedule">
                <v-btn
                  size="small"
                  variant="tonal"
                  :prepend-icon="source.schedule.paused ? 'mdi-play-pause' : 'mdi-pause'"
                  :aria-label="`${source.schedule.paused ? 'Resume' : 'Pause'} ${source.name}`"
                  :loading="pausing === source.name"
                  @click="setPaused(source, !source.schedule.paused)"
                >
                  {{ source.schedule.paused ? 'Resume' : 'Pause' }}
                </v-btn>
                <v-btn
                  size="small"
                  variant="tonal"
                  prepend-icon="mdi-calendar-clock"
                  :aria-label="`Schedule of ${source.name}`"
                  @click="openSchedule(source)"
                >
                  Schedule
                </v-btn>
              </template>
            </div>
          </v-list-item>
        </template>
      </v-list>

      <div v-else-if="store.status" class="text-center pa-8 text-medium-emphasis">
        <v-icon size="64" class="mb-4">mdi-database-import-outline</v-icon>
        <p>No ingestion sources configured</p>
        <p class="text-body-small">Add sources in your application.conf</p>
      </div>
    </v-card>

    <!-- History -->
    <v-card v-if="store.history" data-testid="history">
      <v-card-title tag="h2">
        <v-icon start>mdi-history</v-icon>
        Run History
      </v-card-title>
      <v-card-text>
        <v-select
          :model-value="store.historySource"
          :items="historySources"
          label="Source"
          placeholder="All sources"
          persistent-placeholder
          clearable
          hide-details
          density="compact"
          max-width="400"
          class="mb-4"
          @update:model-value="store.showHistory($event ?? null)"
        ></v-select>

        <v-table v-if="store.history.runs.length" density="compact">
          <thead>
            <tr>
              <th scope="col">Result</th>
              <th scope="col">Source</th>
              <th scope="col">Started</th>
              <th scope="col">Started by</th>
              <th scope="col">Duration</th>
              <th scope="col" class="text-right">Added</th>
              <th scope="col" class="text-right">Updated</th>
              <th scope="col" class="text-right">Deleted</th>
              <th scope="col" class="text-right">Unchanged</th>
              <th scope="col" class="text-right">Failed</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="run in store.history.runs" :key="run.id" :data-testid="`run-${run.id}`">
              <td class="result server-text">
                <v-chip size="small" :color="states[run.state].color" :prepend-icon="states[run.state].icon">
                  <span class="text-high-emphasis">{{ states[run.state].label }}</span>
                </v-chip>
                <div v-if="notes(run)" class="text-body-small mt-1">{{ notes(run) }}</div>
                <FailedDocuments :run="run" />
              </td>
              <td class="source-name server-text">{{ run.source }}</td>
              <td class="text-no-wrap">{{ formatDate(run.startedAt) }}</td>
              <td class="text-no-wrap">{{ triggers[run.trigger] }}</td>
              <td>{{ formatDuration(run) ?? '-' }}</td>
              <td v-for="count in counts" :key="count" class="text-right">{{ run[count] ?? '-' }}</td>
            </tr>
          </tbody>
        </v-table>
        <p v-else>No runs</p>

        <p v-if="store.history.runs.some((r) => r.documentsAdded === null)" class="text-body-small text-medium-emphasis mt-2">
          - means not known: only a run that reached its end has counts.
        </p>

        <v-pagination
          v-if="historyPages > 1"
          :model-value="store.historyPage"
          :length="historyPages"
          :total-visible="5"
          class="mt-4"
          @update:model-value="store.showHistory(store.historySource, $event)"
        ></v-pagination>
      </v-card-text>
    </v-card>

    <!-- Held-back Removal Confirmation Dialog -->
    <v-dialog v-model="removalDialog" max-width="450" aria-labelledby="removal-title" @after-leave="returnFocus">
      <v-card>
        <v-card-title id="removal-title">Remove {{ removalToApprove.count }} document(s)?</v-card-title>
        <v-card-text>
          <p>
            <strong>{{ removalToApprove.source }}</strong> is run again, and may remove up to
            <strong>{{ removalToApprove.count }}</strong> document(s) that it no longer lists.
            If there are more, none are removed.
          </p>
          <p class="text-error mt-2">Check the source first: to get the documents back, they must be embedded again.</p>
        </v-card-text>
        <v-card-actions>
          <v-spacer></v-spacer>
          <v-btn @click="removalDialog = false">Cancel</v-btn>
          <v-btn color="error" @click="removeHeldBack">Remove up to {{ removalToApprove.count }}</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- Cancel a run, or run once more afterwards -->
    <v-dialog v-model="confirmDialog" max-width="560" :persistent="busy" aria-labelledby="confirm-title" @after-leave="returnFocus">
      <v-card>
        <v-card-title id="confirm-title" class="text-wrap server-text">
          {{ confirming.action === 'cancel' ? `Cancel the run of ${confirming.source}?` : `${confirming.source} cannot run now` }}
        </v-card-title>
        <v-card-text class="server-text">
          <template v-if="confirming.action === 'cancel'">
            <p>The run stops after the document it is at. What it stored stays.</p>
            <p v-if="findSource(confirming.source)?.schedule?.waiting" class="mt-2">
              The source is also waiting to run once more. That run still begins.
            </p>
          </template>
          <template v-else>
            <p>{{ confirming.reason }}</p>
            <p class="mt-2">The server can run it once more as soon as that is possible, so that no change is missed.</p>
          </template>
          <ErrorAlert :error="confirmError" class="mt-4" />
        </v-card-text>
        <v-card-actions>
          <v-spacer></v-spacer>
          <v-btn :disabled="busy" @click="confirmDialog = false">Close</v-btn>
          <v-btn v-if="confirming.action === 'cancel'" color="error" :loading="busy" @click="cancelRun">Cancel the run</v-btn>
          <v-btn v-else color="primary" @click="runAfterwards">Run once more afterwards</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- Schedule -->
    <v-dialog v-model="scheduleDialog" max-width="560" :persistent="busy" aria-labelledby="schedule-title" @after-leave="returnFocus">
      <v-card>
        <v-form @submit.prevent="saveSchedule">
          <v-card-title id="schedule-title" class="text-wrap server-text">Schedule of {{ scheduleForm.source }}</v-card-title>
          <v-card-text>
            <ErrorAlert :error="scheduleError" class="server-text" />
            <v-text-field
              v-model="scheduleForm.schedule"
              label="Schedule"
              hint="Cron (0 5 * * *), hourly, daily, weekly, an interval (30m, 6h, 1d), or off"
              persistent-hint
              autofocus
              class="mb-4"
            ></v-text-field>
            <v-text-field
              v-model="scheduleForm.timeZone"
              label="Time zone"
              hint="For cron, hourly, daily and weekly: Europe/London, UTC or +02:00. Empty: the configured one"
              persistent-hint
            ></v-text-field>
            <p class="mt-4">It applies on every server, also after a restart, until it is changed again.</p>
            <p v-if="replacedSchedule" class="mt-2 server-text">Configured: {{ scheduleText(replacedSchedule) }}</p>
          </v-card-text>
          <v-card-actions class="flex-wrap">
            <v-btn v-if="replacedSchedule" :disabled="busy" @click="resetSchedule">Use the configured one</v-btn>
            <v-spacer></v-spacer>
            <v-btn :disabled="busy" @click="scheduleDialog = false">Close</v-btn>
            <v-btn type="submit" color="primary" :loading="busy">Save</v-btn>
          </v-card-actions>
        </v-form>
      </v-card>
    </v-dialog>
  </div>
</template>

<style scoped>
/* Names, addresses and errors from the server can be long, without spaces */
.server-text {
  overflow-wrap: anywhere;
}

.facts th {
  width: 100px;
}

.facts td,
.result {
  padding-block: 4px !important;
}

.source-name {
  min-width: 140px;
}

.result {
  min-width: 220px;
}
</style>
