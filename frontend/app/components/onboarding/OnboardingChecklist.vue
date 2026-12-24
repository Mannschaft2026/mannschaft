<script setup lang="ts">
import type { OnboardingProgressDetail, OnboardingStepProgress } from '~/types/onboarding'

const props = defineProps<{
  progress: OnboardingProgressDetail
  /** 完了操作中のステップ。操作中はすべての完了ボタンを無効にする。 */
  completingStepId?: number | null
}>()

const { t } = useI18n()
const emit = defineEmits<{
  complete: [progressId: number, stepId: number]
}>()

const progressPercent = computed(() => {
  if (props.progress.totalSteps === 0) return 0
  return Math.round((props.progress.completedSteps / props.progress.totalSteps) * 100)
})

const { formatDate } = useDatetime()

const statusSeverity = computed(() => {
  const map: Record<string, string> = { IN_PROGRESS: 'info', COMPLETED: 'success', SKIPPED: 'warn' }
  return map[props.progress.status] ?? 'info'
})

const statusLabel = computed(() => {
  const map: Record<string, string> = { IN_PROGRESS: t('onboarding.progress.status.IN_PROGRESS'), COMPLETED: t('onboarding.progress.status.COMPLETED'), SKIPPED: t('onboarding.progress.status.SKIPPED') }
  return map[props.progress.status] ?? props.progress.status
})

const scopeLabel = computed(() =>
  props.progress.scopeType === 'TEAM'
    ? t('onboarding.checklist.scope_team', { name: props.progress.scopeName })
    : t('onboarding.checklist.scope_organization', { name: props.progress.scopeName }),
)

/** 参照先の完了で自動的に完了するステップの案内 */
function autoCompleteHint(step: OnboardingStepProgress) {
  if (step.referenceId === null) return null
  if (step.stepType === 'FORM') return t('onboarding.checklist.auto_form')
  if (step.stepType === 'KNOWLEDGE_BASE') return t('onboarding.checklist.auto_knowledge')
  return null
}

/** http/https かサイト内の絶対パスだけをリンク先にする（javascript: や //host は弾く） */
function safeUrl(url: string | null) {
  if (!url) return null
  if (/^https?:\/\//i.test(url)) return url
  const base = 'https://site.invalid'
  return url.startsWith('/') && new URL(url, base).origin === base ? url : null
}

function stepIcon(stepType: string) {
  const map: Record<string, string> = {
    MANUAL: 'pi pi-check-square',
    URL: 'pi pi-external-link',
    FORM: 'pi pi-file-edit',
    KNOWLEDGE_BASE: 'pi pi-book',
    PROFILE_COMPLETION: 'pi pi-user',
  }
  return map[stepType] ?? 'pi pi-circle'
}
</script>

<template>
  <Card>
    <template #header>
      <div class="px-4 pt-4">
        <p class="mb-1 text-xs text-surface-500">{{ scopeLabel }}</p>
        <div class="mb-2 flex items-center justify-between gap-2">
          <h3 class="text-lg font-semibold">{{ progress.templateName ?? $t('onboarding.title') }}</h3>
          <Badge class="shrink-0 whitespace-nowrap" :value="statusLabel" :severity="statusSeverity" />
        </div>
        <p v-if="progress.welcomeMessage" class="mb-2 whitespace-pre-line text-sm">{{ progress.welcomeMessage }}</p>
        <ProgressBar :value="progressPercent" :show-value="true" class="mb-2" />
        <p class="text-sm text-surface-500">
          {{ $t('onboarding.checklist.steps_done', { done: progress.completedSteps, total: progress.totalSteps }) }}
        </p>
        <p v-if="progress.deadlineAt" class="text-xs text-surface-400">
          {{ $t('onboarding.checklist.deadline', { date: formatDate(progress.deadlineAt) }) }}
        </p>
      </div>
    </template>
    <template #content>
      <div class="space-y-3">
        <div
          v-for="step in progress.steps"
          :key="step.stepId"
          data-step
          class="flex items-start gap-3 rounded-lg p-3 transition-colors"
          :class="step.isCompleted ? 'bg-green-50 dark:bg-green-950/20' : 'bg-surface-50 dark:bg-surface-800'"
        >
          <div class="mt-0.5">
            <i v-if="step.isCompleted" class="pi pi-check-circle text-green-500" />
            <i v-else :class="stepIcon(step.stepType)" class="text-surface-400" />
          </div>
          <div class="min-w-0 flex-1 break-words">
            <p class="text-sm font-medium" :class="step.isCompleted ? 'line-through text-surface-400' : ''">
              {{ step.title }}
            </p>
            <p v-if="step.description" class="mt-1 whitespace-pre-line text-xs text-surface-500">
              {{ step.description }}
            </p>
            <template v-if="!step.isCompleted && progress.status === 'IN_PROGRESS'">
              <p v-if="step.deadlineAt" class="mt-1 text-xs text-surface-400">
                {{ $t('onboarding.checklist.deadline', { date: formatDate(step.deadlineAt) }) }}
              </p>
              <p v-if="step.isLocked" class="mt-1 text-xs text-surface-500">
                <i class="pi pi-lock mr-1" />{{ $t('onboarding.checklist.locked') }}
              </p>
              <p v-if="step.stepType === 'PROFILE_COMPLETION'" class="mt-1 text-xs text-surface-500">
                {{ $t('onboarding.checklist.profile_auto') }}
                <NuxtLink to="/settings/profile" class="ml-1 text-primary hover:underline">
                  {{ $t('onboarding.checklist.profile_link') }}
                </NuxtLink>
              </p>
              <p v-if="autoCompleteHint(step)" class="mt-1 text-xs text-surface-500">
                {{ autoCompleteHint(step) }}
              </p>
              <div class="mt-2 flex flex-wrap items-center gap-2">
                <a
                  v-if="safeUrl(step.referenceUrl)"
                  :href="safeUrl(step.referenceUrl)!"
                  target="_blank"
                  rel="noopener noreferrer"
                  class="text-xs text-primary hover:underline"
                >
                  <i class="pi pi-external-link mr-1" />{{ $t('onboarding.checklist.open_link') }}
                </a>
                <Button
                  v-if="step.canComplete"
                  :label="$t('onboarding.checklist.complete')"
                  icon="pi pi-check"
                  size="small"
                  severity="success"
                  outlined
                  :loading="completingStepId === step.stepId"
                  :disabled="completingStepId != null"
                  @click="emit('complete', progress.id, step.stepId)"
                />
              </div>
            </template>
          </div>
        </div>
      </div>
    </template>
  </Card>
</template>
