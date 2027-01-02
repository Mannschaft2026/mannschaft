<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { components } from '~/types/generated'
import type { ShiftRequestResponse } from '~/types/shift'
import { preferenceToColor, preferenceToI18nKey } from '~/utils/shiftPreference'

definePageMeta({ middleware: 'auth' })

const { getMyShiftRequests, listMySwapRequests } = useShiftApi()
const { handleApiError } = useErrorHandler()

const shifts = ref<ShiftRequestResponse[]>([])
const loading = ref(true)
const loadFailed = ref(false)
const swaps = ref<components['schemas']['SwapRequestResponse'][]>([])
const swapsLoading = ref(true)
const swapsFailed = ref(false)
const { formatDateTime } = useDatetime()

const swapStatusKeys: Record<string, string> = {
  PENDING: 'shift.swap.list.statusPending',
  OPEN_CALL: 'shift.myShifts.swapStatusOpenCall',
  CLAIMED: 'shift.myShifts.swapStatusClaimed',
  ACCEPTED: 'shift.swap.list.statusAccepted',
  APPROVED: 'shift.swap.list.statusApproved',
  REJECTED: 'shift.swap.list.statusRejected',
  CANCELLED: 'shift.swap.list.statusCancelled',
}

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await getMyShiftRequests()
    shifts.value = res
  } catch (error) {
    loadFailed.value = true
    handleApiError(error)
  } finally {
    loading.value = false
  }
}

async function loadSwaps() {
  swapsLoading.value = true
  swapsFailed.value = false
  try {
    swaps.value = await listMySwapRequests()
  } catch (error) {
    swapsFailed.value = true
    handleApiError(error)
  } finally {
    swapsLoading.value = false
  }
}

onMounted(() => {
  void load()
  void loadSwaps()
})
const { locale } = useI18n()
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('shift.myShifts.title')" back-to="/my" />
      <NuxtLink to="/my/shift-request">
        <Button
          :label="$t('shift.changeRequest.submit')"
          icon="pi pi-plus"
          severity="secondary"
          outlined
          size="small"
        />
      </NuxtLink>
    </div>
    <section :aria-label="$t('shift.myShifts.requestsTitle')" data-testid="my-requests">
    <h2 class="mb-3 text-base font-semibold">{{ $t('shift.myShifts.requestsTitle') }}</h2>
    <PageLoading v-if="loading" size="40px" />
    <DashboardErrorState v-else-if="loadFailed" :message="$t('shift.myShifts.fetchError')" testid="requests-error" @retry="load" />
    <div v-else class="flex flex-col gap-3">
      <SectionCard v-for="s in shifts" :key="s.id" :data-testid="`my-shift-request-${s.id}`">
        <div class="flex items-center justify-between">
          <h3 class="text-sm font-semibold">{{ formatNumericLocalDate(s.slotDate, locale) }}</h3>
          <span
            :class="preferenceToColor(s.preference)"
            class="rounded border px-2 py-0.5 text-xs font-medium"
            >{{ $t(preferenceToI18nKey(s.preference)) }}</span
          >
        </div>
        <p
          v-if="s.inputSource === 'ADMIN'"
          class="mt-1 inline-flex items-center gap-1 rounded bg-amber-100 px-1.5 py-0.5 text-xs text-amber-800 dark:bg-amber-900/40 dark:text-amber-200"
          :data-testid="`my-shift-admin-input-${s.id}`"
        >
          <i class="pi pi-user-edit text-xs" />
          {{ $t('shift.myShifts.adminInput') }}
        </p>
        <p v-if="s.note" class="mt-1 text-xs text-surface-400">{{ s.note }}</p>
        <p
          v-if="s.scheduleDeleted"
          class="mt-2 inline-flex items-center gap-1 text-xs text-surface-500"
          :data-testid="`my-shift-schedule-deleted-${s.id}`"
        >
          <i class="pi pi-trash text-xs" />
          {{ $t('shift.myShifts.scheduleDeleted') }}
        </p>
        <!-- スケジュール ID がある場合は変更依頼リンクを表示 -->
        <NuxtLink
          v-if="s.scheduleId && !s.scheduleDeleted"
          :to="`/shift/${s.scheduleId}`"
          class="mt-2 inline-flex items-center gap-1 text-xs text-primary-600 hover:underline"
        >
          <i class="pi pi-arrow-right text-xs" />
          {{ $t('shift.changeRequest.submit') }}
        </NuxtLink>
      </SectionCard>
      <DashboardEmptyState
        v-if="shifts.length === 0"
        icon="pi-clock"
        :message="$t('shift.myShifts.empty')"
      />
    </div>
    </section>
    <section class="mt-6" :aria-label="$t('shift.myShifts.swapsTitle')" data-testid="my-swaps">
      <h2 class="mb-3 text-base font-semibold">{{ $t('shift.myShifts.swapsTitle') }}</h2>
      <PageLoading v-if="swapsLoading" size="40px" />
      <DashboardErrorState v-else-if="swapsFailed" :message="$t('shift.myShifts.swapsFetchError')" testid="swaps-error" @retry="loadSwaps" />
      <div v-else class="flex flex-col gap-3">
        <SectionCard v-for="swap in swaps" :key="swap.id" :data-testid="`my-swap-request-${swap.id}`">
          <p v-if="swap.status" class="text-sm font-semibold">{{ $t(swapStatusKeys[swap.status] ?? swap.status) }}</p>
          <p v-if="swap.reason" class="mt-1 whitespace-pre-wrap break-words text-sm">{{ swap.reason }}</p>
          <time v-if="swap.createdAt" :datetime="swap.createdAt" class="mt-1 block text-xs text-surface-500">{{ formatDateTime(swap.createdAt) }}</time>
        </SectionCard>
        <DashboardEmptyState v-if="swaps.length === 0" icon="pi-clock" :message="$t('shift.myShifts.swapsEmpty')" />
      </div>
    </section>
  </div>
</template>
