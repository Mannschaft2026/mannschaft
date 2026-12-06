<script setup lang="ts">
import type { ChartRecordSummary as Chart } from '~/types/chart'
import { CHART_CAN_MANAGE_KEY, CHART_PIN_BUSY_KEY } from '~/utils/chartRecord'

defineProps<{
  charts: Chart[]
  loading?: boolean
  totalRecords?: number
}>()

const emit = defineEmits<{
  select: [chart: Chart]
  create: []
  /** ピンの切り替え。反転後の値を決められるよう、現在の isPinned を含む行ごと渡す */
  pin: [chart: Chart]
  page: [event: { page: number }]
}>()

const { t } = useI18n()
const { formatCalendarDay } = useDatetime()
// 管理操作（新規・ピン）は ADMIN/DEPUTY_ADMIN だけ。ページが provide しないときは出さない
const canManage = inject(CHART_CAN_MANAGE_KEY, computed(() => false))
// ピン送信中は押せなくする（二重送信の防止。ページが provide する）
const pinBusy = inject(CHART_PIN_BUSY_KEY, computed(() => false))
</script>

<template>
  <div class="min-w-0">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <h3 class="text-lg font-semibold">{{ t('chartRecord.list.title') }}</h3>
      <Button
        v-if="canManage"
        data-testid="chart-list-create"
        :label="t('chartRecord.list.create')"
        icon="pi pi-plus"
        @click="emit('create')"
      />
    </div>
    <DataTable
      :value="charts"
      :loading="loading"
      :lazy="true"
      :paginator="!!totalRecords"
      :rows="20"
      :total-records="totalRecords"
      data-key="id"
      striped-rows
      @page="(e: { page: number }) => emit('page', e)"
      @row-click="(e: { data: Chart }) => emit('select', e.data)"
    >
      <template #empty>
        <div data-testid="chart-list-empty" class="py-8 text-center text-surface-500">{{ t('chartRecord.list.empty') }}</div>
      </template>
      <Column :header="t('chartRecord.list.pin')" style="width: 50px">
        <template #body="{ data }">
          <Button
            v-if="canManage"
            :data-testid="`chart-pin-${data.id}`"
            :icon="data.isPinned ? 'pi pi-star-fill' : 'pi pi-star'"
            :aria-label="t('chartRecord.list.pinToggle')"
            :disabled="pinBusy"
            size="small"
            text
            :severity="data.isPinned ? 'warn' : 'secondary'"
            @click.stop="emit('pin', data)"
          />
          <i
            v-else-if="data.isPinned"
            class="pi pi-star-fill text-yellow-500"
            :aria-label="t('chartRecord.list.pinned')"
          />
        </template>
      </Column>
      <Column :header="t('chartRecord.list.customer')">
        <template #body="{ data }">
          <span :data-testid="`chart-customer-${data.id}`">{{ data.customerDisplayName || t('chartRecord.fallback.customer') }}</span>
        </template>
      </Column>
      <Column :header="t('chartRecord.list.visitDate')">
        <template #body="{ data }">
          {{ formatCalendarDay(data.visitDate) }}
        </template>
      </Column>
      <Column :header="t('chartRecord.list.staff')">
        <template #body="{ data }">
          <span :data-testid="`chart-staff-${data.id}`">{{ data.staffDisplayName || t('chartRecord.fallback.staff') }}</span>
        </template>
      </Column>
      <Column :header="t('chartRecord.list.chiefComplaint')">
        <template #body="{ data }">
          <span class="line-clamp-1 text-sm">{{ data.chiefComplaint || '-' }}</span>
        </template>
      </Column>
    </DataTable>
  </div>
</template>
