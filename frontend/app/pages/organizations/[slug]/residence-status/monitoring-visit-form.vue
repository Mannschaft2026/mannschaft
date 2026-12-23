<script setup lang="ts">
import { datePickerInputDescription, useDatePickerManualValidation } from '~/composables/useDatePickerManualValidation'
import type { ContactResult, MonitoringVisitCreateRequest } from '~/types/residenceStatus'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { createVisit } = useMonitoringVisitApi()

// フォーム状態
const visitedAt = ref<Date | null>(new Date())
const { invalid: visitedAtInvalid, listeners: visitedAtListeners } =
  useDatePickerManualValidation('mm/dd/yy', { showTime: true })
const { invalid: nextVisitInvalid, listeners: nextVisitListeners } =
  useDatePickerManualValidation('mm/dd/yy')
const contactResult = ref<ContactResult>('MET')
const considerationMemo = ref<string>('')
const nextVisitRecommendedAt = ref<Date | null>(null)
const residentRegistryIdInput = ref<string>('')
const dwellingUnitIdInput = ref<string>('')
const committeeIdInput = ref<string>('')

const submitting = ref(false)

// ContactResult の選択肢
const CONTACT_RESULTS: ContactResult[] = [
  'MET',
  'NO_RESPONSE',
  'MAILBOX_ABNORMAL',
  'METER_ABNORMAL',
  'NEIGHBOR_INFO',
  'REFUSED',
  'OTHER',
]
const contactResultOptions = computed(() =>
  CONTACT_RESULTS.map(value => ({ label: t(`residence_status.contact_results.${value}`), value })),
)

// 送信処理
async function handleSubmit() {
  const date = visitedAt.value
  if (!date || visitedAtInvalid.value || nextVisitInvalid.value) return
  if (!residentRegistryIdInput.value || !dwellingUnitIdInput.value || !committeeIdInput.value) {
    return
  }

  submitting.value = true
  try {
    const payload: MonitoringVisitCreateRequest = {
      committeeId: Number(committeeIdInput.value),
      residentRegistryId: Number(residentRegistryIdInput.value),
      dwellingUnitId: Number(dwellingUnitIdInput.value),
      subjectUserId: 0, // TODO: 実際のサブジェクトユーザーIDを設定できるよう拡張予定
      visitorUserId: 0, // TODO: 実際の訪問者ユーザーIDを設定できるよう拡張予定
      visitedAt: date.toISOString(),
      contactResult: contactResult.value,
      considerationMemo: considerationMemo.value || null,
      // BE の nextVisitRecommendedAt は LocalDate。UTC 基準の toISOString() では日付が 1 日ずれる
      nextVisitRecommendedAt: nextVisitRecommendedAt.value
        ? toLocalDateString(nextVisitRecommendedAt.value)
        : null,
    }

    await createVisit(orgSlug.value, payload)
    await navigateTo(`/organizations/${orgSlug.value}/residence-status/dashboard`)
  }
  catch (e) {
    console.error('訪問記録作成エラー:', e)
  }
  finally {
    submitting.value = false
  }
}

function handleCancel() {
  navigateTo(`/organizations/${orgSlug.value}/residence-status/dashboard`)
}
const monitoringVisitedAtDescription = datePickerInputDescription('monitoring-visited-at-error')
const monitoringNextVisitDescription = datePickerInputDescription('monitoring-next-visit-error')
</script>

<template>
  <div class="flex flex-col gap-6 p-6 max-w-2xl mx-auto">
    <div class="flex items-center gap-4">
      <Button
        icon="pi pi-arrow-left"
        text
        severity="secondary"
        @click="handleCancel"
      />
      <h1 class="text-2xl font-bold">
        {{ $t('residence_status.visit_form.title') }}
      </h1>
    </div>

    <div class="flex flex-col gap-5 border rounded p-6 bg-white dark:bg-surface-800">
      <!-- 訪問日時 -->
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium">{{ $t('residence_status.common.visited_at') }} <span class="text-red-500">*</span></label>
        <DatePicker
          v-model="visitedAt"
          show-time
          hour-format="24"
          class="w-full"
          :invalid="visitedAtInvalid || !visitedAt"
          :pt="monitoringVisitedAtDescription"
          v-on="visitedAtListeners"
        />
        <small v-if="visitedAtInvalid || !visitedAt" id="monitoring-visited-at-error" class="text-sm text-red-600" role="alert">
          {{ $t('common.dateTimeInputInvalid') }}
        </small>
      </div>

      <!-- 接触結果 -->
      <div class="flex flex-col gap-2">
        <label class="text-sm font-medium">{{ $t('residence_status.common.contact_result') }} <span class="text-red-500">*</span></label>
        <div class="flex flex-wrap gap-2">
          <div
            v-for="option in contactResultOptions"
            :key="option.value"
            class="flex items-center gap-2 cursor-pointer"
          >
            <RadioButton
              v-model="contactResult"
              :input-id="`contact-result-${option.value}`"
              :value="option.value"
            />
            <label
              :for="`contact-result-${option.value}`"
              class="cursor-pointer text-sm"
            >
              {{ option.label }}
            </label>
          </div>
        </div>
      </div>

      <!-- 考慮メモ（任意） -->
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium">{{ $t('residence_status.visit_form.memo') }} <span class="text-gray-400 text-xs">{{ $t('residence_status.visit_form.memo_hint') }}</span></label>
        <Textarea
          v-model="considerationMemo"
          rows="4"
          :maxlength="2000"
          class="w-full"
          :placeholder="$t('residence_status.visit_form.memo_placeholder')"
        />
        <div class="text-xs text-gray-400 text-right">
          {{ considerationMemo.length }} / 2000
        </div>
      </div>

      <!-- 次回推奨訪問日（任意） -->
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium">{{ $t('residence_status.common.next_visit') }} <span class="text-gray-400 text-xs">{{ $t('residence_status.visit_form.optional') }}</span></label>
        <DatePicker
          v-model="nextVisitRecommendedAt"
          class="w-full"
          show-button-bar
          :invalid="nextVisitInvalid"
          :pt="monitoringNextVisitDescription"
          v-on="nextVisitListeners"
        />
        <small v-if="nextVisitInvalid" id="monitoring-next-visit-error" class="text-sm text-red-600" role="alert">
          {{ $t('common.dateInputInvalid') }}
        </small>
      </div>

      <div class="grid grid-cols-1 md:grid-cols-3 gap-4">
        <!-- 居住者台帳ID -->
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('residence_status.common.resident_registry_id') }} <span class="text-red-500">*</span></label>
          <InputText
            v-model="residentRegistryIdInput"
            type="number"
            :placeholder="$t('residence_status.visit_form.resident_registry_id_placeholder')"
            class="w-full"
          />
        </div>

        <!-- 住戸ユニットID -->
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('residence_status.visit_form.dwelling_unit_id') }} <span class="text-red-500">*</span></label>
          <InputText
            v-model="dwellingUnitIdInput"
            type="number"
            :placeholder="$t('residence_status.visit_form.dwelling_unit_id_placeholder')"
            class="w-full"
          />
        </div>

        <!-- 委員会ID -->
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('residence_status.common.committee_id') }} <span class="text-red-500">*</span></label>
          <InputText
            v-model="committeeIdInput"
            type="number"
            :placeholder="$t('residence_status.visit_form.committee_id_placeholder')"
            class="w-full"
          />
        </div>
      </div>
    </div>

    <!-- フォームアクション -->
    <div class="flex items-center justify-end gap-3">
      <Button
        :label="$t('button.cancel')"
        severity="secondary"
        outlined
        @click="handleCancel"
      />
      <Button
        :label="$t('residence_status.visit_form.submit')"
        icon="pi pi-check"
        :loading="submitting"
        :disabled="!residentRegistryIdInput || !dwellingUnitIdInput || !committeeIdInput"
        @click="handleSubmit"
      />
    </div>
  </div>
</template>
