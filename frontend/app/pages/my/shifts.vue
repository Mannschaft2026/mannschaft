<script setup lang="ts">
import type { ShiftRequestResponse } from '~/types/shift'
import { preferenceToColor, preferenceToI18nKey } from '~/utils/shiftPreference'

definePageMeta({ middleware: 'auth' })

const { getMyShiftRequests } = useShiftApi()
const { showError } = useNotification()
const { t } = useI18n()

const shifts = ref<ShiftRequestResponse[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const res = await getMyShiftRequests()
    shifts.value = res
  } catch {
    showError(t('shift.myShifts.fetchError'))
  } finally {
    loading.value = false
  }
}

onMounted(() => load())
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
    <PageLoading v-if="loading" size="40px" />
    <div v-else class="flex flex-col gap-3">
      <SectionCard v-for="s in shifts" :key="s.id" :data-testid="`my-shift-request-${s.id}`">
        <div class="flex items-center justify-between">
          <h3 class="text-sm font-semibold">{{ s.slotDate }}</h3>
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
  </div>
</template>
