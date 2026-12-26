<script setup lang="ts">
import type { TimetableItemResponse } from '~/types/event'
import { formatDateTime } from '~/utils/eventFormat'

defineProps<{
  timetableItems: TimetableItemResponse[]
}>()
</script>

<template>
  <DataTable :value="timetableItems" data-key="id" row-hover>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.item_title')" field="title" style="min-width: 200px" />
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.speaker')" field="speaker" style="width: 150px">
      <template #body="{ data }">
        {{ data.speaker || '—' }}
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.start')" style="width: 160px">
      <template #body="{ data }">
        {{ formatDateTime(data.startAt) }}
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.end')" style="width: 160px">
      <template #body="{ data }">
        {{ formatDateTime(data.endAt) }}
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.location')" field="location" style="width: 150px">
      <template #body="{ data }">
        {{ data.location || '—' }}
      </template>
    </Column>
    <template #empty>
      <DashboardEmptyState icon="pi pi-clock" :message="$t('event.page.empty.timetable')" />
    </template>
  </DataTable>
</template>
