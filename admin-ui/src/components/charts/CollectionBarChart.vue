<script setup lang="ts">
import { computed } from 'vue'
import { useTheme } from 'vuetify'
import { Bar } from 'vue-chartjs'
import {
  Chart as ChartJS,
  Title,
  Tooltip,
  Legend,
  BarElement,
  CategoryScale,
  LinearScale
} from 'chart.js'
import type { CollectionStats } from '@/types/api'

ChartJS.register(Title, Tooltip, Legend, BarElement, CategoryScale, LinearScale)

const props = defineProps<{
  collections: CollectionStats[]
}>()

const theme = useTheme()
// Chart.js draws on a canvas, so its text does not take the colour of the page
const textColor = computed(() => String(theme.current.value.colors['on-surface']))

const chartData = computed(() => ({
  labels: props.collections.map(c => c.name || 'default'),
  datasets: [
    {
      label: 'Documents',
      backgroundColor: '#1976D2',
      data: props.collections.map(c => c.documentCount)
    },
    {
      label: 'Chunks',
      backgroundColor: '#82B1FF',
      data: props.collections.map(c => c.chunkCount)
    }
  ]
}))

const chartOptions = computed(() => ({
  responsive: true,
  color: textColor.value,
  maintainAspectRatio: false,
  plugins: {
    legend: {
      position: 'top' as const
    }
  },
  scales: {
    x: {
      ticks: { color: textColor.value }
    },
    y: {
      beginAtZero: true,
      ticks: { color: textColor.value }
    }
  }
}))
</script>

<template>
  <div style="height: 300px">
    <Bar :data="chartData" :options="chartOptions" />
  </div>
</template>
