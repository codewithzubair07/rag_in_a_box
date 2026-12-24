<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useSearchIndexStore } from '@/stores/searchIndex'
import { isHttpStatus, toAppError, type AppError } from '@/composables/useApiError'
import type { IndexStatus, RebuildEstimate } from '@/types/api'
import * as indexApi from '@/api/searchIndex'
import ErrorAlert from '@/components/ErrorAlert.vue'

const store = useSearchIndexStore()

const states = {
  active: { order: 0, label: 'Active', color: 'success', icon: 'mdi-check-circle' },
  building: { order: 1, label: 'Being built', color: 'info', icon: 'mdi-progress-wrench' },
  retired: { order: 2, label: 'Retired', color: undefined, icon: 'mdi-archive' }
}
const indexes = computed(() =>
  [...store.indexes].sort((a, b) => states[a.state].order - states[b.state].order || b.id - a.id)
)

// Vuetify gives the focus back only to a dialog's own activator
let opener: HTMLElement | null = null
const rememberFocus = () => { opener = document.activeElement as HTMLElement | null }
const returnFocus = () => opener?.focus()

const busy = ref(false)
const actionError = ref<AppError | null>(null)

/** Do it and show the new state. Returns what went wrong. */
async function run(action: () => Promise<void>): Promise<AppError | null> {
  busy.value = true
  try {
    await action()
    return null
  } catch (e) {
    return toAppError(e)
  } finally {
    // Also after an error: after a timeout it can have been done
    await store.load()
    busy.value = false
  }
}

async function setPaused(index: IndexStatus, paused: boolean) {
  actionError.value = await run(() => (paused ? indexApi.pauseRebuild(index.id) : indexApi.resumeRebuild(index.id)))
}

async function retry(index: IndexStatus, documentId?: string) {
  actionError.value = await run(() => indexApi.retryFailed(index.id, documentId))
}

// Rebuild: the estimate, then the start
const estimateDialog = ref(false)
const estimate = ref<RebuildEstimate | null>(null)
const estimateError = ref<AppError | null>(null)
const acceptMissing = ref(false)
let estimateRequest = new AbortController()

async function openEstimate() {
  if (!estimateDialog.value) rememberFocus()
  estimateRequest.abort()
  const request = (estimateRequest = new AbortController())
  estimate.value = null
  estimateError.value = null
  acceptMissing.value = false
  estimateDialog.value = true
  try {
    const result = await indexApi.estimateRebuild(request.signal)
    if (!request.signal.aborted) estimate.value = result
  } catch (e) {
    if (!request.signal.aborted) estimateError.value = toAppError(e)
  }
}

watch(estimateDialog, (open) => {
  if (!open) estimateRequest.abort()
})

async function startRebuild() {
  const confirmed = estimate.value
  if (!confirmed) return
  const error = await run(() => indexApi.startRebuild(confirmed, confirmed.documentsWithoutText > 0 && acceptMissing.value))
  if (error) {
    // What was confirmed may not be true any more: starting needs a new estimate
    estimate.value = null
    estimateError.value = error
  } else {
    estimateDialog.value = false
  }
}

// Switch to an index, cancel or remove it: each after a confirmation
const confirmDialog = ref(false)
const confirming = ref<{ action: 'switch' | 'cancel' | 'remove'; id: number }>({ action: 'switch', id: 0 })
const confirmError = ref<AppError | null>(null)
/** The server refused to switch, as documents wait. */
const incomplete = ref(false)

function askFor(action: 'switch' | 'cancel' | 'remove', index: IndexStatus) {
  rememberFocus()
  confirming.value = { action, id: index.id }
  confirmError.value = null
  incomplete.value = false
  confirmDialog.value = true
}

async function proceed(evenIfIncomplete = false) {
  const { action, id } = confirming.value
  const error = await run(() =>
    action === 'switch' ? indexApi.activateIndex(id, evenIfIncomplete) : indexApi.removeIndex(id)
  )
  confirmError.value = error
  confirmDialog.value = error !== null
  const now = store.indexes.find((i) => i.id === id)
  incomplete.value = action === 'switch' && isHttpStatus(error, 409) && now?.state !== 'active' && !!now?.waiting
}

onMounted(() => store.watch())
onUnmounted(() => {
  store.unwatch()
  estimateRequest.abort()
})

const count = (n: number) => n.toLocaleString()
const documents = (n: number) => (n === 1 ? '1 document' : `${count(n)} documents`)

function percent(index: IndexStatus): number {
  const total = index.done + index.waiting
  return total ? Math.floor((100 * index.done) / total) : 100
}

function provider(index: IndexStatus): string {
  const { embeddingProvider, embeddingBaseUrl } = index.index
  if (!embeddingProvider) return 'an unknown provider'
  return embeddingBaseUrl ? `${embeddingProvider} at ${embeddingBaseUrl}` : embeddingProvider
}

function model(name: string | null, dimensions: number | null): string {
  if (!name) return 'Unknown'
  return dimensions ? `${name} (${dimensions} dimensions)` : name
}

function chunking(c: { chunkingStrategy: string | null; chunkSize: number | null; chunkOverlap: number | null }): string {
  return c.chunkingStrategy ? `${c.chunkingStrategy}, size ${c.chunkSize}, overlap ${c.chunkOverlap}` : 'Unknown'
}

function facts(index: IndexStatus): [string, string][] {
  return [
    ['Embedding model', model(index.index.embeddingModel, index.index.embeddingDimensions)],
    ['Provider', provider(index)],
    ['Default chunking', chunking(index.index)],
    ['Up to date', documents(index.done)],
    ['Waiting', documents(index.waiting) + (index.failed ? `, ${count(index.failed)} of them failed so far` : '')],
    ['Without a stored text', documents(index.withoutText)],
    [`${states[index.state].label} since`, new Date(index.since).toLocaleString()]
  ]
}

const estimateFacts = computed((): [string, string][] => {
  const e = estimate.value
  if (!e) return []
  return [
    ['Embedding model', model(e.embeddingModel, e.embeddingDimensions)],
    ['Default chunking', chunking(e)],
    ['Documents', count(e.documents)],
    ['Characters', count(e.characters)],
    ['Chunks', `about ${count(e.chunks)}`],
    ['Calls to the provider', `about ${count(e.embeddingCalls)}${e.chunkingStrategy === 'semantic' ? ', and more for the semantic chunking' : ''}`]
  ]
})

/** For screen readers: in steps of ten percent, as each change is read out. */
const announcement = computed(() => {
  if (store.building) {
    const { id, paused } = store.building
    return `Index ${id} is ${paused ? 'paused' : 'being built'}, ${Math.floor(percent(store.building) / 10) * 10} percent done`
  }
  return store.active ? `Index ${store.active.id} is active` : ''
})
</script>

<template>
  <div>
    <div class="d-flex flex-wrap align-center ga-2 mb-6">
      <h1 class="text-headline-large">Search Index</h1>
      <v-spacer></v-spacer>
      <v-btn variant="text" prepend-icon="mdi-refresh" :loading="store.loading" @click="store.load()">Refresh</v-btn>
    </div>

    <div class="sr-only" role="status">{{ announcement }}</div>

    <ErrorAlert :error="actionError" dismissible @dismiss="actionError = null" />
    <ErrorAlert :error="store.error" :on-retry="store.load" />
    <p v-if="store.error && store.refreshedAt" class="mb-4">
      The state could not be refreshed. What you see is from {{ store.refreshedAt.toLocaleTimeString() }}.
    </p>

    <v-skeleton-loader v-if="store.loading && !indexes.length" type="article"></v-skeleton-loader>

    <v-card v-for="index in indexes" :key="index.id" class="mb-6" :data-testid="`index-${index.state}`">
      <v-card-item>
        <v-card-title tag="h2">Index {{ index.id }}</v-card-title>
        <template #append>
          <v-chip v-if="index.paused" size="small" prepend-icon="mdi-pause" class="mr-2">Paused</v-chip>
          <v-chip size="small" :color="states[index.state].color" :prepend-icon="states[index.state].icon">
            {{ states[index.state].label }}
          </v-chip>
        </template>
      </v-card-item>

      <v-card-text>
        <v-alert
          v-for="warning in index.state === 'retired' ? [] : index.index.warnings"
          :key="warning"
          type="warning"
          variant="tonal"
          class="mb-4"
        >
          <span class="text-high-emphasis server-text">{{ warning }}</span>
        </v-alert>

        <template v-if="index.state === 'building'">
          <p class="mb-2">
            {{ percent(index) }}% done.
            {{ index.paused
              ? 'The rebuild is paused until you resume it.'
              : 'Searches go on with the active index. The servers switch to this one by themselves when no document waits any more.' }}
          </p>
          <v-progress-linear
            :model-value="percent(index)"
            :color="index.paused ? undefined : 'primary'"
            :aria-label="`Progress of index ${index.id}`"
            height="8"
            rounded
            class="mb-4"
          ></v-progress-linear>
        </template>

        <v-alert v-else-if="index.state === 'retired'" type="info" variant="tonal" class="mb-4">
          <div class="text-high-emphasis server-text">
            Kept so that you can go back. It takes disk space until you remove it.
            <template v-if="index.index.embeddingProvider">
              Until then, every new or changed document is also sent to <strong>{{ provider(index) }}</strong> for this index.
            </template>
          </div>
        </v-alert>

        <v-table density="compact">
          <tbody>
            <tr v-for="[label, value] in facts(index)" :key="label">
              <th scope="row">{{ label }}</th>
              <td class="server-text">{{ value }}</td>
            </tr>
          </tbody>
        </v-table>

        <p v-if="index.withoutText" class="mt-4">
          The text of {{ documents(index.withoutText) }} is not stored. They are missing or outdated in this index until they
          are sent again.
        </p>

        <template v-if="index.failures.length">
          <h3 class="text-title-medium mt-4 mb-2">Failed documents</h3>
          <p>
            The server tries them again by itself.
            <template v-if="index.state === 'building'">
              It does not switch while they fail: change or delete these documents, or switch without waiting for them.
            </template>
          </p>
          <ul class="ml-6 mt-2">
            <li v-for="failure in index.failures" :key="failure.documentId" class="server-text">
              <strong>{{ failure.documentId }}</strong>: {{ failure.error }}
              <v-btn size="small" variant="text" :disabled="busy" :aria-label="`Try ${failure.documentId} again`" @click="retry(index, failure.documentId)">
                Try again
              </v-btn>
            </li>
            <li v-if="index.failed > index.failures.length">and {{ count(index.failed - index.failures.length) }} more</li>
          </ul>
          <v-btn size="small" variant="tonal" class="mt-2" :disabled="busy" @click="retry(index)">Try all again now</v-btn>
        </template>
      </v-card-text>

      <v-card-actions class="flex-wrap">
        <v-btn v-if="index.state === 'active' && !store.building" color="primary" @click="openEstimate">
          Estimate a rebuild
        </v-btn>
        <template v-else-if="index.state === 'building'">
          <v-btn :disabled="busy" @click="setPaused(index, !index.paused)">{{ index.paused ? 'Resume' : 'Pause' }}</v-btn>
          <v-btn :disabled="busy" @click="askFor('switch', index)">Switch now</v-btn>
          <v-btn color="error" :disabled="busy" @click="askFor('cancel', index)">Cancel the rebuild</v-btn>
        </template>
        <template v-else-if="index.state === 'retired'">
          <v-btn :disabled="busy" @click="askFor('switch', index)">Go back to this index</v-btn>
          <v-btn color="error" :disabled="busy" @click="askFor('remove', index)">Remove</v-btn>
        </template>
      </v-card-actions>
    </v-card>

    <!-- Estimate, then start -->
    <v-dialog v-model="estimateDialog" max-width="640" :persistent="busy" scrollable aria-labelledby="estimate-title" @after-leave="returnFocus">
      <v-card>
        <v-card-title id="estimate-title">Rebuild the search index</v-card-title>
        <v-card-text>
          <ErrorAlert :error="estimateError" :on-retry="openEstimate" />
          <template v-if="estimate">
            <v-alert type="warning" variant="tonal" class="mb-4">
              <div class="text-high-emphasis server-text">
                The text of every document is sent to <strong>{{ estimate.embeddingProvider }}</strong> at
                <strong>{{ estimate.address }}</strong>. This can cost money.
              </div>
            </v-alert>
            <template v-if="estimate.documentsWithoutText">
              <v-alert type="warning" variant="tonal">
                <div class="text-high-emphasis server-text">
                  The text of {{ documents(estimate.documentsWithoutText) }} is not stored, so the new index would be without
                  them. <strong>They are not found any more after the switch</strong>, until you send them again:
                  {{ estimate.withoutTextExamples.join(', ') }}{{ estimate.documentsWithoutText > estimate.withoutTextExamples.length ? ', …' : '' }}
                </div>
              </v-alert>
              <v-checkbox
                v-model="acceptMissing"
                :label="`Rebuild without ${estimate.documentsWithoutText === 1 ? 'this document' : `these ${documents(estimate.documentsWithoutText)}`}`"
                hide-details
                class="mb-2"
              ></v-checkbox>
            </template>
            <v-table density="compact">
              <tbody>
                <tr v-for="[label, value] in estimateFacts" :key="label">
                  <th scope="row">{{ label }}</th>
                  <td class="server-text">{{ value }}</td>
                </tr>
              </tbody>
            </v-table>
            <p class="mt-4">
              The new index is built next to the active one, which is searched meanwhile. When it is complete, the servers
              switch to it by themselves. The database needs room for both.
            </p>
          </template>
          <div v-else-if="!estimateError" role="status">
            <p class="mb-4">The server reads the text of every document for the estimate. This can take minutes. Nothing is sent to the provider.</p>
            <v-progress-linear indeterminate color="primary" aria-label="Estimating"></v-progress-linear>
          </div>
        </v-card-text>
        <v-card-actions>
          <v-spacer></v-spacer>
          <v-btn :disabled="busy" @click="estimateDialog = false">Close</v-btn>
          <v-btn
            v-if="estimate"
            color="primary"
            :loading="busy"
            :disabled="estimate.documentsWithoutText > 0 && !acceptMissing"
            @click="startRebuild"
          >
            Send the documents and rebuild
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- Switch, cancel or remove -->
    <v-dialog v-model="confirmDialog" max-width="560" :persistent="busy" aria-labelledby="confirm-title" @after-leave="returnFocus">
      <v-card>
        <v-card-title id="confirm-title">
          {{ { switch: 'Switch to', cancel: 'Cancel building', remove: 'Remove' }[confirming.action] }} index {{ confirming.id }}
        </v-card-title>
        <v-card-text>
          <p v-if="confirming.action === 'switch'">
            Every server searches index {{ confirming.id }} from now on. The index that is active now is kept, so that you can go back.
          </p>
          <p v-else-if="confirming.action === 'cancel'">
            What has been built of this index is deleted. To build it again, every document has to be sent to the provider
            again. The active index stays as it is.
          </p>
          <template v-else>
            <p>The index is deleted. <strong>There is no way back to it afterwards.</strong></p>
            <p v-if="confirming.id === 1" class="mt-4">
              Index 1 is the only one that older versions of this server know. Once it is removed, they stop working: they find
              nothing and cannot store a document. Do not remove it while such a server runs, or if you may go back to an older
              version.
            </p>
          </template>
          <ErrorAlert :error="confirmError" class="mt-4 server-text" />
          <p v-if="incomplete">
            If you switch anyway, the waiting documents are not found, or with their old text, until they are indexed.
          </p>
        </v-card-text>
        <v-card-actions>
          <v-spacer></v-spacer>
          <v-btn :disabled="busy" @click="confirmDialog = false">Close</v-btn>
          <v-btn v-if="incomplete" color="error" :loading="busy" @click="proceed(true)">Switch anyway</v-btn>
          <v-btn v-else-if="confirming.action === 'switch'" color="primary" :loading="busy" @click="proceed()">Switch</v-btn>
          <v-btn v-else color="error" :loading="busy" @click="proceed()">
            {{ confirming.action === 'cancel' ? 'Cancel the rebuild' : 'Remove' }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
  </div>
</template>

<style scoped>
/* Ids, addresses and errors from the server can be long, without spaces */
.server-text {
  overflow-wrap: anywhere;
}
</style>
