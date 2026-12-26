<script setup lang="ts">
import type { MemberResponse } from '~/types/member'
import { MAX_STEPS, STEP_NAME_MAX, newStepDraft, type StepDraft, type StepErrors } from '~/utils/workflowStepDraft'

/** 承認ステップの設定欄（作成・編集で共通）。 */
const steps = defineModel<StepDraft[]>({ required: true })

const props = defineProps<{
  /** 承認者にできる在籍メンバー。取得できていない間は null。 */
  members: MemberResponse[] | null
  loading: boolean
  errors: Record<number, StepErrors>
  /** ステップ件数のエラー。 */
  countError?: string
}>()

const { t } = useI18n()
const uid = useId()

/** 選択済みだがメンバー一覧に無い承認者も選択肢に残し、黙って消さない。 */
function optionsOf(step: StepDraft) {
  if (!props.members) return []
  const options = props.members.map((m) => ({ userId: m.userId, label: m.displayName }))
  return [
    ...options,
    ...absentIds(step).map((id) => ({ userId: id, label: t('workflow.step.absent_option', { id }) })),
  ]
}

function absentIds(step: StepDraft): number[] {
  if (!props.members) return []
  return step.approverUserIds.filter((id) => !props.members!.some((m) => m.userId === id))
}

function add() {
  steps.value = [...steps.value, newStepDraft()]
}

function remove(index: number) {
  steps.value = steps.value.filter((_, i) => i !== index)
}

function move(index: number, offset: -1 | 1) {
  const next = [...steps.value]
  const [moved] = next.splice(index, 1)
  next.splice(index + offset, 0, moved!)
  steps.value = next
}
</script>

<template>
  <fieldset class="min-w-0">
    <legend class="mb-2 text-sm font-medium">
      {{ $t('workflow.step.heading') }} <span class="text-red-500">*</span>
    </legend>
    <div class="mb-2 flex flex-wrap items-center gap-2">
      <Button
        :label="$t('workflow.step.add')"
        icon="pi pi-plus"
        size="small"
        outlined
        :disabled="steps.length >= MAX_STEPS"
        @click="add"
      />
      <span class="text-xs text-surface-500">{{ $t('workflow.step.max') }}</span>
    </div>
    <small v-if="countError" class="mb-2 block text-red-500">{{ countError }}</small>

    <div class="flex flex-col gap-3">
      <div
        v-for="(step, index) in steps"
        :key="step.key"
        data-testid="workflow-step"
        class="flex min-w-0 flex-col gap-3 rounded-lg border p-3"
      >
        <div class="flex flex-wrap items-center justify-between gap-2">
          <span class="font-medium">{{ $t('workflow.step.number', { number: index + 1 }) }}</span>
          <div class="flex gap-1">
            <Button
              icon="pi pi-arrow-up"
              text
              rounded
              size="small"
              :aria-label="$t('workflow.step.move_up')"
              :disabled="index === 0"
              @click="move(index, -1)"
            />
            <Button
              icon="pi pi-arrow-down"
              text
              rounded
              size="small"
              :aria-label="$t('workflow.step.move_down')"
              :disabled="index === steps.length - 1"
              @click="move(index, 1)"
            />
            <Button
              icon="pi pi-trash"
              text
              rounded
              size="small"
              severity="danger"
              :aria-label="$t('workflow.step.remove')"
              :disabled="steps.length === 1"
              @click="remove(index)"
            />
          </div>
        </div>

        <div>
          <label :for="`${uid}-name-${step.key}`" class="mb-1 block text-sm font-medium"
            >{{ $t('workflow.step.name') }} <span class="text-red-500">*</span></label
          >
          <InputText
            :id="`${uid}-name-${step.key}`"
            v-model="step.name"
            class="w-full"
            :maxlength="STEP_NAME_MAX"
            :invalid="!!errors[step.key]?.name"
          />
          <small v-if="errors[step.key]?.name" class="text-red-500">{{ errors[step.key]?.name }}</small>
        </div>

        <div class="min-w-0">
          <label :for="`${uid}-approvers-${step.key}`" class="mb-1 block text-sm font-medium"
            >{{ $t('workflow.step.approvers') }} <span class="text-red-500">*</span></label
          >
          <MultiSelect
            v-model="step.approverUserIds"
            :input-id="`${uid}-approvers-${step.key}`"
            :options="optionsOf(step)"
            option-label="label"
            option-value="userId"
            display="chip"
            filter
            :loading="loading"
            :disabled="!members"
            :invalid="!!errors[step.key]?.approvers"
            :placeholder="$t('workflow.step.approvers_placeholder')"
            overlay-class="w-min max-w-[calc(100vw-2rem)]"
            class="w-full min-w-0"
            :pt="{
              label: { class: 'flex-wrap' },
              pcChip: { root: { class: 'max-w-full min-w-0' }, label: { class: 'min-w-0 [overflow-wrap:anywhere]' } },
            }"
          >
            <template #option="{ option }">
              <span class="min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ option.label }}</span>
            </template>
          </MultiSelect>
          <small v-if="step.roleBased && step.approverUserIds.length === 0" class="block text-orange-500">{{
            $t('workflow.step.role_based')
          }}</small>
          <small v-if="absentIds(step).length > 0" class="block text-orange-500">{{
            $t('workflow.step.absent_warning')
          }}</small>
          <small v-if="errors[step.key]?.approvers" class="block text-red-500">{{ errors[step.key]?.approvers }}</small>
        </div>

        <fieldset>
          <legend class="mb-1 text-sm font-medium">{{ $t('workflow.step.condition') }}</legend>
          <div class="flex flex-wrap gap-4">
            <div v-for="type in (['ALL', 'ANY'] as const)" :key="type" class="flex items-center gap-2">
              <RadioButton
                v-model="step.approvalType"
                :input-id="`${uid}-${type}-${step.key}`"
                :name="`${uid}-condition-${step.key}`"
                :value="type"
              />
              <label :for="`${uid}-${type}-${step.key}`" class="text-sm">{{
                $t(type === 'ALL' ? 'workflow.step.all' : 'workflow.step.any')
              }}</label>
            </div>
          </div>
          <small v-if="errors[step.key]?.condition" class="text-red-500">{{ errors[step.key]?.condition }}</small>
        </fieldset>
      </div>
    </div>
  </fieldset>
</template>
