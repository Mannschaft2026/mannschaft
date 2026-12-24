<script setup lang="ts">
import type { OnboardingProgress } from '~/types/onboarding'

definePageMeta({
  middleware: 'auth',
})

const { t } = useI18n()
const onboardingApi = useOnboardingApi()
const notification = useNotification()

const progresses = ref<OnboardingProgress[]>([])
const loading = ref(true)

async function loadProgresses() {
  loading.value = true
  try {
    progresses.value = await onboardingApi.listMyProgresses()
  } catch {
    notification.error(t('onboarding.mine.load_failed'))
  } finally {
    loading.value = false
  }
}

async function handleComplete(progressId: number, stepId: number) {
  try {
    await onboardingApi.completeStep(progressId, stepId)
    notification.success(t('onboarding.mine.step_completed'))
    await loadProgresses()
  } catch {
    notification.error(t('onboarding.mine.step_failed'))
  }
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
          @complete="handleComplete"
        />
      </div>

      <div v-if="completedProgresses.length > 0" class="mt-8 space-y-6">
        <h2 class="text-lg font-semibold text-surface-500">{{ $t('onboarding.mine.done_heading') }}</h2>
        <OnboardingChecklist
          v-for="progress in completedProgresses"
          :key="progress.id"
          :progress="progress"
          @complete="handleComplete"
        />
      </div>
    </template>
  </div>
</template>
