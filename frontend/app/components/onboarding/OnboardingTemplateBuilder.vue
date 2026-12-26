<script setup lang="ts">
import type {
  OnboardingTemplate,
  OnboardingPreset,
  CreateTemplateRequest,
  CreateStepRequest,
  OnboardingStepType,
} from '~/types/onboarding'

const props = defineProps<{
  template?: OnboardingTemplate
  presets?: OnboardingPreset[]
  saving?: boolean
}>()

const { t } = useI18n()
const emit = defineEmits<{
  save: [data: CreateTemplateRequest]
  cancel: []
}>()

/** 編集中のステップ。key は並べ替えで入力が混ざらないための行の識別子。 */
interface DraftStep {
  key: number
  title: string
  description: string
  stepType: OnboardingStepType
  /** 読み込んだときの種別。種別を変えていなければ参照先をそのまま送り返す。 */
  originalType: OnboardingStepType | null
  referenceId: number | null
  referenceUrl: string
  deadlineOffsetDays: number | null
}

let nextKey = 0
function toDraft(step: {
  title: string
  description: string | null
  stepType: OnboardingStepType
  referenceId?: number | null
  referenceUrl: string | null
  deadlineOffsetDays: number | null
}): DraftStep {
  return {
    key: nextKey++,
    title: step.title,
    description: step.description ?? '',
    stepType: step.stepType,
    originalType: step.stepType,
    referenceId: step.referenceId ?? null,
    referenceUrl: step.referenceUrl ?? '',
    deadlineOffsetDays: step.deadlineOffsetDays,
  }
}

const bySortOrder = <T extends { sortOrder: number }>(list: T[]) =>
  [...list].sort((a, b) => a.sortOrder - b.sortOrder)

// 編集対象の切り替えは、親が key を変えて部品を作り直すことで反映する。
const form = ref({
  name: props.template?.name ?? '',
  description: props.template?.description ?? '',
  welcomeMessage: props.template?.welcomeMessage ?? '',
  deadlineDays: props.template?.deadlineDays ?? (null as number | null),
  reminderDaysBefore: props.template?.reminderDaysBefore ?? (null as number | null),
  isOrderEnforced: props.template?.isOrderEnforced ?? false,
  isAdminNotifiedOnComplete: props.template?.isAdminNotifiedOnComplete ?? true,
  isTimelinePostedOnComplete: props.template?.isTimelinePostedOnComplete ?? false,
})
const presetId = ref<number | undefined>()

const steps = ref<DraftStep[]>(bySortOrder(props.template?.steps ?? []).map(toDraft))

// 選択肢は表示中の言語切替に追従させる
const stepTypeOptions = computed<{ label: string; value: OnboardingStepType }[]>(() => [
  { label: t('onboarding.step_type.MANUAL'), value: 'MANUAL' },
  { label: t('onboarding.step_type.URL'), value: 'URL' },
  { label: t('onboarding.step_type.FORM'), value: 'FORM' },
  { label: t('onboarding.step_type.KNOWLEDGE_BASE'), value: 'KNOWLEDGE_BASE' },
  { label: t('onboarding.step_type.PROFILE_COMPLETION'), value: 'PROFILE_COMPLETION' },
])

function addStep() {
  steps.value.push({
    key: nextKey++,
    title: '',
    description: '',
    stepType: 'MANUAL',
    originalType: null,
    referenceId: null,
    referenceUrl: '',
    deadlineOffsetDays: null,
  })
}

function removeStep(index: number) {
  steps.value.splice(index, 1)
}

function moveStep(index: number, direction: -1 | 1) {
  const target = index + direction
  if (target < 0 || target >= steps.value.length) return
  const temp = steps.value[index]!
  steps.value[index] = steps.value[target]!
  steps.value[target] = temp
}

function loadPreset(preset: OnboardingPreset) {
  presetId.value = preset.id
  form.value.name = preset.name
  form.value.description = preset.description ?? ''
  form.value.welcomeMessage = preset.welcomeMessage ?? ''
  form.value.deadlineDays = preset.deadlineDays
  form.value.isOrderEnforced = preset.isOrderEnforced
  steps.value = bySortOrder(preset.steps).map(toDraft)
}

const optionalText = (value: string) => (value.trim() ? value : null)

function toStepRequest(step: DraftStep, sortOrder: number): CreateStepRequest {
  // 種別を変えたステップは、変えた後の種別に関係する参照先だけを送る。
  const unchanged = step.stepType === step.originalType
  return {
    title: step.title.trim(),
    description: optionalText(step.description),
    stepType: step.stepType,
    referenceId: unchanged ? step.referenceId : null,
    referenceUrl: unchanged || step.stepType === 'URL' ? step.referenceUrl.trim() || null : null,
    deadlineOffsetDays: step.deadlineOffsetDays,
    sortOrder,
  }
}

function handleSave() {
  if (!canSave.value || props.saving) return
  emit('save', {
    ...form.value,
    name: form.value.name.trim(),
    description: optionalText(form.value.description),
    welcomeMessage: optionalText(form.value.welcomeMessage),
    ...(presetId.value === undefined ? {} : { presetId: presetId.value }),
    steps: steps.value.map(toStepRequest),
  })
}

const canSave = computed(
  () => !!form.value.name.trim() && steps.value.length > 0 && steps.value.every(s => s.title.trim()),
)
</script>

<template>
  <div class="space-y-6">
    <!-- プリセット選択 -->
    <div
      v-if="presets && presets.length > 0 && !template"
      class="rounded-lg border border-surface-300 bg-surface-50 p-4 dark:border-surface-600 dark:bg-surface-800"
    >
      <p class="mb-2 text-sm font-medium">{{ $t('onboarding.builder.from_preset') }}</p>
      <div class="flex flex-wrap gap-2">
        <Button
          v-for="preset in presets"
          :key="preset.id"
          :label="preset.name"
          severity="secondary"
          size="small"
          outlined
          @click="loadPreset(preset)"
        />
      </div>
    </div>

    <!-- 基本情報 -->
    <div class="space-y-3">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('onboarding.template.name') }} *</label>
        <InputText
          v-model="form.name"
          class="w-full"
          maxlength="100"
          :placeholder="$t('onboarding.builder.name_placeholder')"
        />
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('onboarding.builder.description') }}</label>
        <Textarea v-model="form.description" class="w-full" rows="2" maxlength="500" />
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('onboarding.builder.welcome_message') }}</label>
        <Textarea v-model="form.welcomeMessage" class="w-full" rows="3" maxlength="1000" />
      </div>
      <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('onboarding.builder.deadline_days') }}</label>
          <InputNumber v-model="form.deadlineDays" class="w-full" :min="0" :max="365" :placeholder="$t('onboarding.builder.not_set')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('onboarding.builder.reminder_days') }}</label>
          <InputNumber
            v-model="form.reminderDaysBefore"
            class="w-full"
            :min="0"
            :max="365"
            :placeholder="$t('onboarding.builder.not_set')"
          />
        </div>
      </div>
      <div class="space-y-2">
        <div class="flex items-center gap-2">
          <ToggleSwitch v-model="form.isOrderEnforced" />
          <label class="text-sm">{{ $t('onboarding.builder.enforce_order') }}</label>
        </div>
        <div class="flex items-center gap-2">
          <ToggleSwitch v-model="form.isAdminNotifiedOnComplete" />
          <label class="text-sm">{{ $t('onboarding.builder.notify_admin') }}</label>
        </div>
        <div class="flex items-center gap-2">
          <ToggleSwitch v-model="form.isTimelinePostedOnComplete" />
          <label class="text-sm">{{ $t('onboarding.builder.post_timeline') }}</label>
        </div>
      </div>
    </div>

    <!-- ステップ管理 -->
    <div>
      <div class="mb-2 flex items-center justify-between">
        <label class="text-sm font-medium">{{ $t('onboarding.builder.steps', { count: steps.length }) }}</label>
        <Button
          :label="$t('onboarding.builder.add_step')"
          icon="pi pi-plus"
          size="small"
          severity="secondary"
          @click="addStep"
        />
      </div>
      <div class="space-y-3">
        <div
          v-for="(step, index) in steps"
          :key="step.key"
          data-step
          class="rounded-lg border border-surface-300 p-3 dark:border-surface-600"
        >
          <div class="mb-2 flex flex-wrap items-center gap-2">
            <span class="text-xs text-surface-400">{{ index + 1 }}</span>
            <InputText
              v-model="step.title"
              class="grow basis-40"
              maxlength="100"
              :placeholder="$t('onboarding.builder.step_title')"
              :aria-label="$t('onboarding.builder.step_title')"
            />
            <Select
              v-model="step.stepType"
              :options="stepTypeOptions"
              option-label="label"
              option-value="value"
              class="w-48"
              :aria-label="$t('onboarding.builder.step_type_label')"
            />
            <Button
              icon="pi pi-arrow-up"
              :aria-label="$t('onboarding.builder.move_up')"
              size="small"
              text
              severity="secondary"
              :disabled="index === 0"
              @click="moveStep(index, -1)"
            />
            <Button
              icon="pi pi-arrow-down"
              :aria-label="$t('onboarding.builder.move_down')"
              size="small"
              text
              severity="secondary"
              :disabled="index === steps.length - 1"
              @click="moveStep(index, 1)"
            />
            <Button
              icon="pi pi-trash"
              :aria-label="$t('onboarding.builder.remove_step')"
              size="small"
              text
              severity="danger"
              @click="removeStep(index)"
            />
          </div>
          <Textarea
            v-model="step.description"
            class="w-full"
            rows="2"
            maxlength="1000"
            :placeholder="$t('onboarding.builder.step_description')"
            :aria-label="$t('onboarding.builder.step_description')"
          />
          <InputText
            v-if="step.stepType === 'URL'"
            v-model="step.referenceUrl"
            class="mt-2 w-full"
            maxlength="500"
            placeholder="https://..."
            :aria-label="$t('onboarding.builder.reference_url')"
          />
        </div>
      </div>
      <p v-if="steps.length === 0" class="py-4 text-center text-sm text-surface-500">
        {{ $t('onboarding.builder.steps_empty') }}
      </p>
    </div>

    <!-- ボタン -->
    <div class="flex justify-end gap-2">
      <Button :label="$t('button.cancel')" severity="secondary" @click="emit('cancel')" />
      <Button
        :label="template ? $t('button.update') : $t('button.create')"
        icon="pi pi-check"
        :disabled="!canSave || saving"
        :loading="saving"
        @click="handleSave"
      />
    </div>
  </div>
</template>
