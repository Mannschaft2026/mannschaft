<script setup lang="ts">
import type { RegistrationResponse } from '~/types/event'
import { formatDateTime, regStatusLabel, regStatusSeverity } from '~/utils/eventFormat'

defineProps<{
  registrations: RegistrationResponse[]
  canEdit: boolean
}>()

const emit = defineEmits<{
  approve: [regId: number]
  reject: [regId: number]
}>()
const { t } = useI18n()
</script>

<template>
  <DataTable :value="registrations" data-key="id" row-hover>
    <Column header="ID" field="id" style="width: 80px" />
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.user_id')" style="width: 120px">
      <template #body="{ data }">
        {{ data.userId || data.guestName || '—' }}
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.status')" style="width: 120px">
      <template #body="{ data }">
        <Tag class="whitespace-nowrap" :value="regStatusLabel(data.status, t)" :severity="regStatusSeverity(data.status)" />
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.quantity')" field="quantity" style="width: 80px" />
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.note')" field="note" style="min-width: 150px">
      <template #body="{ data }">
        {{ data.note || '—' }}
      </template>
    </Column>
    <Column header-class="whitespace-nowrap" :header="$t('event.page.column.registered')" style="width: 160px">
      <template #body="{ data }">
        {{ formatDateTime(data.createdAt) }}
      </template>
    </Column>
    <Column v-if="canEdit" header-class="whitespace-nowrap" :header="$t('event.page.column.actions')" style="width: 120px">
      <template #body="{ data }">
        <div v-if="data.status === 'PENDING'" class="flex gap-1">
          <Button
            icon="pi pi-check"
            text
            rounded
            size="small"
            severity="success"
            @click="emit('approve', data.id)"
          />
          <Button
            icon="pi pi-times"
            text
            rounded
            size="small"
            severity="danger"
            @click="emit('reject', data.id)"
          />
        </div>
      </template>
    </Column>
    <template #empty>
      <DashboardEmptyState icon="pi pi-users" :message="$t('event.page.empty.participants')" />
    </template>
  </DataTable>
</template>
