<script setup lang="ts">
import { onMounted, computed } from 'vue'
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useStatsStore } from '@/stores/stats'
import { useSearchIndexStore } from '@/stores/searchIndex'
import { StatsCardSkeleton } from '@/components/skeletons'
import { CollectionBarChart, ChunkDistributionChart } from '@/components/charts'

const router = useRouter()
const auth = useAuthStore()
const statsStore = useStatsStore()
const indexStore = useSearchIndexStore()

const stats = computed(() => statsStore.stats)
const chunkSizes = computed(() => statsStore.chunkSizes)
const avgChunks = computed(() =>
  stats.value?.documentCount ? stats.value.chunkCount / stats.value.documentCount : 0
)
const collections = computed(() => statsStore.stats?.collections ?? [])
const loading = computed(() => statsStore.loading)
const indexOutdated = computed(() => auth.isAdmin && !!indexStore.active?.index.warnings.length)
const hasData = computed(() => stats.value !== null)
const hasCollections = computed(() => collections.value.length > 0)

onMounted(() => {
  statsStore.fetchStats()
  if (auth.isAdmin) {
    statsStore.fetchChunkSizes()
    indexStore.load()
  }
})

function navigateTo(path: string) {
  router.push(path)
}
</script>

<template>
  <div>
    <h1 class="text-headline-large mb-6">Dashboard</h1>

    <v-alert v-if="indexOutdated" type="warning" variant="tonal" class="mb-6" data-testid="index-notice">
      <div class="d-flex flex-wrap align-center ga-4 text-high-emphasis">
        <span>The search index does not match the configuration.</span>
        <v-btn size="small" variant="outlined" @click="navigateTo('/search-index')">Show the search index</v-btn>
      </div>
    </v-alert>

    <!-- Stats Cards - Skeleton -->
    <StatsCardSkeleton v-if="loading && !hasData" :count="4" />

    <!-- Stats Cards - Content -->
    <v-row v-else>
      <v-col cols="12" sm="6" md="3">
        <v-card class="pa-4" color="primary" variant="tonal" @click="navigateTo('/documents')">
          <div class="d-flex align-center">
            <v-icon size="48" class="mr-4">mdi-file-document-multiple</v-icon>
            <div>
              <div class="text-headline-large">{{ stats?.documentCount ?? 0 }}</div>
              <div class="text-body-large">Documents</div>
            </div>
          </div>
        </v-card>
      </v-col>

      <v-col cols="12" sm="6" md="3">
        <v-card class="pa-4" color="secondary" variant="tonal" @click="navigateTo('/visibility')">
          <div class="d-flex align-center">
            <v-icon size="48" class="mr-4">mdi-puzzle</v-icon>
            <div>
              <div class="text-headline-large">{{ stats?.chunkCount ?? 0 }}</div>
              <div class="text-body-large">Chunks</div>
            </div>
          </div>
        </v-card>
      </v-col>

      <v-col cols="12" sm="6" md="3">
        <v-card class="pa-4" color="accent" variant="tonal" @click="navigateTo('/config/collections')">
          <div class="d-flex align-center">
            <v-icon size="48" class="mr-4">mdi-folder-multiple</v-icon>
            <div>
              <div class="text-headline-large">{{ collections.length }}</div>
              <div class="text-body-large">Collections</div>
            </div>
          </div>
        </v-card>
      </v-col>

      <v-col cols="12" sm="6" md="3">
        <v-card class="pa-4" color="info" variant="tonal">
          <div class="d-flex align-center">
            <v-icon size="48" class="mr-4">mdi-chart-bar</v-icon>
            <div>
              <div class="text-headline-large">{{ avgChunks.toFixed(1) }}</div>
              <div class="text-body-large">Avg Chunks/Doc</div>
            </div>
          </div>
        </v-card>
      </v-col>
    </v-row>

    <!-- Quick Actions -->
    <h2 class="text-headline-small mt-8 mb-4">Quick Actions</h2>
    <v-row>
      <v-col cols="12" sm="6" md="3">
        <v-btn
          block
          color="primary"
          size="large"
          prepend-icon="mdi-upload"
          @click="navigateTo('/documents/upload')"
        >
          Upload Document
        </v-btn>
      </v-col>
      <v-col cols="12" sm="6" md="3">
        <v-btn
          block
          color="secondary"
          size="large"
          prepend-icon="mdi-cog"
          @click="navigateTo('/config/runtime')"
        >
          Configure
        </v-btn>
      </v-col>
      <v-col cols="12" sm="6" md="3">
        <v-btn
          block
          color="accent"
          size="large"
          prepend-icon="mdi-scissors-cutting"
          @click="navigateTo('/chunking')"
        >
          Chunking Preview
        </v-btn>
      </v-col>
      <v-col cols="12" sm="6" md="3">
        <v-btn
          block
          color="info"
          size="large"
          prepend-icon="mdi-database-import"
          @click="navigateTo('/ingestion')"
        >
          Run Ingestion
        </v-btn>
      </v-col>
    </v-row>

    <!-- Analytics Charts -->
    <h2 class="text-headline-small mt-8 mb-4">Analytics</h2>
    <v-row>
      <!-- Collection Statistics Bar Chart -->
      <v-col cols="12" md="8">
        <v-card class="pa-4">
          <h3 class="text-body-large font-weight-medium mb-4">Documents & Chunks by Collection</h3>
          <v-skeleton-loader v-if="loading && !hasCollections" type="image" height="300" />
          <CollectionBarChart v-else-if="hasCollections" :collections="collections" />
          <div v-else class="text-center text-grey py-8">
            No collection data available
          </div>
        </v-card>
      </v-col>

      <!-- Chunk Distribution Doughnut Chart -->
      <v-col cols="12" md="4">
        <v-card class="pa-4">
          <h3 class="text-body-large font-weight-medium mb-4">Chunk Distribution</h3>
          <v-skeleton-loader v-if="loading && !hasCollections" type="image" height="250" />
          <ChunkDistributionChart v-else-if="hasCollections" :collections="collections" />
          <div v-else class="text-center text-grey py-8">
            No chunk data available
          </div>
        </v-card>
      </v-col>
    </v-row>

    <!-- Chunk Size Distribution (administrators only) -->
    <div v-if="auth.isAdmin" class="mt-8">
      <h2 class="text-headline-small mb-4">Chunk Size Distribution</h2>

      <!-- Skeleton for distribution -->
      <v-card v-if="loading && !hasData" class="pa-4">
        <v-row>
          <v-col v-for="i in 4" :key="i" cols="6" sm="3">
            <div class="text-center">
              <v-skeleton-loader type="heading" class="mx-auto mb-1" width="60px" />
              <v-skeleton-loader type="text" class="mx-auto" width="80px" />
            </div>
          </v-col>
        </v-row>
      </v-card>

      <!-- Content -->
      <v-card v-else-if="chunkSizes" class="pa-4">
        <v-row>
          <v-col cols="6" sm="3">
            <div class="text-center">
              <div class="text-title-large">{{ chunkSizes.min }}</div>
              <div class="text-body-small">Min Size</div>
            </div>
          </v-col>
          <v-col cols="6" sm="3">
            <div class="text-center">
              <div class="text-title-large">{{ chunkSizes.max }}</div>
              <div class="text-body-small">Max Size</div>
            </div>
          </v-col>
          <v-col cols="6" sm="3">
            <div class="text-center">
              <div class="text-title-large">{{ chunkSizes.avg.toFixed(0) }}</div>
              <div class="text-body-small">Average Size</div>
            </div>
          </v-col>
          <v-col cols="6" sm="3">
            <div class="text-center">
              <div class="text-title-large">{{ chunkSizes.median }}</div>
              <div class="text-body-small">Median Size</div>
            </div>
          </v-col>
        </v-row>
      </v-card>

      <!-- Empty state -->
      <v-card v-else class="pa-4 text-center text-grey">
        No chunk data available yet
      </v-card>
    </div>
  </div>
</template>
