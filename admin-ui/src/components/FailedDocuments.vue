<script setup lang="ts">
import { computed } from 'vue'
import type { IngestionRun } from '@/types/api'

/** Which documents of a run failed, and why. Nothing if the run names none: then only their number is known. */
const props = defineProps<{
  run: Pick<IngestionRun, 'documentsFailed' | 'failures'>
}>()

const total = computed(() => Math.max(props.run.documentsFailed ?? 0, props.run.failures.length))
const others = computed(() => total.value - props.run.failures.length)
</script>

<template>
  <details v-if="run.failures.length" class="failed-documents text-body-small mt-1">
    <summary>Why {{ total.toLocaleString() }} document(s) failed</summary>
    <ul>
      <!-- A document can be listed twice -->
      <li v-for="(failure, i) in run.failures" :key="i">
        <strong>{{ failure.document }}</strong>: {{ failure.error }}
      </li>
    </ul>
    <p v-if="others" class="mt-1">
      And {{ others.toLocaleString() }} more. The server log has the reasons for the first 100 of a run.
    </p>
  </details>
</template>

<style scoped>
/* Addresses and errors from the server can be long, without spaces */
.failed-documents {
  overflow-wrap: anywhere;
}

summary {
  cursor: pointer;
}

ul {
  padding-inline-start: 20px;
}
</style>
