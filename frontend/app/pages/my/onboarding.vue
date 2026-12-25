<script setup lang="ts">
import type { OnboardingProgressDetail } from '~/types/onboarding'
import { getApiErrorCode } from '~/utils/loadError'

definePageMeta({
  middleware: 'auth',
})

const { t } = useI18n()
const onboardingApi = useOnboardingApi()
const notification = useNotification()

const progresses = ref<OnboardingProgressDetail[]>([])
/** 初回の読み込み中だけ true。完了後の再読込では画面を差し替えず、表示位置を保つ。 */
const loading = ref(true)
const completingStepId = ref<number | null>(null)

async function loadProgresses() {
  try {
    progresses.value = await onboardingApi.listMyProgresses()
  } catch {
    notification.error(t('onboarding.mine.load_failed'))
  } finally {
    loading.value = false
  }
}

async function handleComplete(progressId: number, stepId: number) {
  if (completingStepId.value !== null) return
  completingStepId.value = stepId
  try {
    await onboardingApi.completeStep(progressId, stepId)
    notification.success(t('onboarding.mine.step_completed'))
  } catch (e) {
    // 既に完了（別の端末・自動完了）は失敗ではないので、再読込で最新の状態を見せるだけにする
    if (getApiErrorCode(e) !== 'ONBOARDING_009') notification.error(t('onboarding.mine.step_failed'))
  }
  await loadProgresses()
  completingStepId.value = null
}

const activeProgresses = computed(() => progresses.value.filter((p) => p.status === 'IN_PROGRESS'))
const completedProgresses = computed(() =>
  progresses.value.filter((p) => p.status !== 'IN_PROGRESS'),
)

onMounted(loadProgresses)
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <PageHeader :title="$t('onboarding.title')" back-to="/my" />

    <PageLoading v-if="loading" />

    <template v-else-if="progresses.length === 0">
      <DashboardEmptyState icon="pi-check-circle" :message="$t('onboarding.mine.empty')" />
    </template>

    <template v-else>
      <div v-if="activeProgresses.length > 0" class="space-y-6">
        <h2 class="text-lg font-semibold">{{ $t('onboarding.mine.active_heading') }}</h2>
        <OnboardingChecklist
          v-for="progress in activeProgresses"
          :key="progress.id"
          :progress="progress"
          :completing-step-id="completingStepId"
          @complete="handleComplete"
        />
      </div>

      <div v-if="completedProgresses.length > 0" class="mt-8 space-y-6">
        <h2 class="text-lg font-semibold text-surface-500">{{ $t('onboarding.mine.done_heading') }}</h2>
        <OnboardingChecklist
          v-for="progress in completedProgresses"
          :key="progress.id"
          :progress="progress"
          :completing-step-id="completingStepId"
          @complete="handleComplete"
        />
      </div>
    </template>
  </div>
</template>
