<script setup lang="ts">
const props = defineProps<{
  teamId: string
}>()

const queueApi = useQueueApi()
const notification = useNotification()
const { t } = useI18n()

interface Counter {
  id: number
  name: string
  isActive: boolean
  currentTicket: string | null
}

const counters = ref<Counter[]>([])
const loading = ref(true)

async function load() {
  loading.value = true
  try {
    const res = await queueApi.getCounters(props.teamId)
    counters.value = res.data as Counter[]
  } catch {
    // 取得失敗時は空表示にフォールバック
    counters.value = []
  } finally {
    loading.value = false
  }
}

async function callNext(counterId: number) {
  try {
    const res = await queueApi.callNextTicket(props.teamId, counterId)
    const ticket = res.data as { ticketNumber: string }
    notification.success(t('queue.admin.called', { ticket: ticket.ticketNumber }))
    await load()
  } catch {
    notification.error(t('queue.admin.call_failed'))
  }
}

async function cancelTicket(counterId: number, ticketNumber: string) {
  try {
    await queueApi.ticketAction(props.teamId, counterId, { action: 'CANCEL' })
    notification.success(t('queue.admin.cancelled', { ticket: ticketNumber }))
    await load()
  } catch {
    notification.error(t('queue.admin.cancel_failed'))
  }
}

onMounted(load)
</script>

<template>
  <div>
    <h3 class="mb-3 text-lg font-semibold">{{ $t('queue.counter_control') }}</h3>
    <div v-if="loading"><Skeleton v-for="i in 3" :key="i" height="4rem" class="mb-2" /></div>
    <div v-else-if="counters.length > 0" class="space-y-3">
      <div
        v-for="counter in counters"
        :key="counter.id"
        class="flex flex-wrap items-center gap-4 rounded-lg border border-surface-300 p-4 dark:border-surface-600"
      >
        <div class="min-w-32 flex-1">
          <p class="font-medium">{{ counter.name }}</p>
          <p v-if="counter.currentTicket" class="text-sm text-primary">
            {{ $t('queue.admin.serving', { ticket: counter.currentTicket }) }}
          </p>
          <p v-else class="text-sm text-surface-400">{{ $t('queue.admin.idle') }}</p>
        </div>
        <div class="flex flex-wrap gap-2">
          <Button
            :label="$t('queue.admin.call_next')"
            icon="pi pi-megaphone"
            size="small"
            @click="callNext(counter.id)"
          />
          <Button
            v-if="counter.currentTicket"
            :label="$t('button.cancel')"
            icon="pi pi-times"
            severity="danger"
            size="small"
            outlined
            @click="cancelTicket(counter.id, counter.currentTicket)"
          />
        </div>
      </div>
    </div>
    <DashboardEmptyState v-else icon="pi pi-desktop" :message="$t('queue.admin.empty')" />
  </div>
</template>
