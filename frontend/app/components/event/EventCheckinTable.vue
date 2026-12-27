<script setup lang="ts">
import type { CheckinResponse } from '~/types/event'
import { checkinTypeLabel, formatDateTime } from '~/utils/eventFormat'

defineProps<{
  checkins: CheckinResponse[]
}>()
const { t } = useI18n()
</script>

<template>
  <DataTable :value="checkins" data-key="id" row-hover>
    <Column header="ID" field="id" style="width: 80px" />
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.type')" field="checkinType" style="width: 120px">
      <template #body="{ data }">
        <span class="whitespace-nowrap">{{ checkinTypeLabel(data.checkinType, t) }}</span>
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.checked_in_at')" style="width: 200px">
      <template #body="{ data }">
        {{ formatDateTime(data.checkedInAt) }}
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.note')" field="note" style="min-width: 150px">
      <template #body="{ data }">
        {{ data.note || '—' }}
      </template>
    </Column>
    <template #empty>
      <DashboardEmptyState icon="pi pi-sign-in" :message="$t('event.page.empty.checkins')" />
    </template>
  </DataTable>
</template>
