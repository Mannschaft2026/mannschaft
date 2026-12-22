<script setup lang="ts">
import dayjs from 'dayjs'
import type {
  ChartRecordDetail,
  ChartStaffCandidate,
  CreateChartRecordRequest,
  UpdateChartRecordRequest,
} from '~/types/chart'
import type { MemberResponse } from '~/types/member'
import { parseDatePickerDate, toLocalDateString } from '~/utils/localDate'

/**
 * カルテの作成・編集フォーム（CMP-261204-1816）。
 *
 * - 作成: 顧客は MEMBER から選ぶ（BE の customerUserId は @NotNull）。担当は担当者候補 API の結果から選び、既定は自分。
 *   来店日の既定は利用者のタイムゾーンでの今日（暦日）。
 * - 編集: 顧客は変更不可。来店日は読み取り専用（BE の update が visitDate を反映しないため。M4・BE は別 CMP）。
 *   BE の update は未送信の項目を null で上書きするため、未編集の既存値（staffUserId を含む）と version をすべて持ち回す。
 *   顧客への共有は UpdateChartRecordRequest に無いため、別引数で返し、呼び出し側が PATCH /share を呼ぶ。
 * - 担当（CMP-261207-0105）: 候補は GET /teams/{teamId}/charts/staff-candidates の結果だけ（BE の担当者の検証と同じ判定）。
 *   BE の更新は送られた担当者を毎回検証するため、現担当者が候補に無ければ「指定できない担当者（変更が必要）」と示し、
 *   別の担当者を選ぶか外すまで保存させない。
 */
const props = defineProps<{
  chart?: ChartRecordDetail
  /** チームの全メンバー（GET /teams/{slug}/members/all）。顧客の候補の元 */
  members: MemberResponse[]
  /** 担当者候補（GET /teams/{teamId}/charts/staff-candidates）。担当の選択肢はこれだけ */
  staffCandidates: ChartStaffCandidate[]
  /** 作成時の担当の既定値（ログイン中の利用者） */
  defaultStaffUserId?: number
  /** 送信中（ALIC-1）。保存ボタンを loading 兼 disabled にし、押下を通知しない */
  submitting?: boolean
}>()

const emit = defineEmits<{
  create: [body: CreateChartRecordRequest]
  update: [body: UpdateChartRecordRequest, isSharedToCustomer: boolean]
  cancel: []
}>()

const { t } = useI18n()
const { userTimezone, formatCalendarDay } = useDatetime()

const isEdit = computed(() => props.chart !== undefined)
// M1: 顧客候補は MEMBER のみ（画面上の制約。所属の検証は BE の責務・M2 は別 CMP）
const customerOptions = computed(() => props.members.filter(m => m.roleName === 'MEMBER'))

interface StaffOption {
  userId: number
  displayName: string
  disabled: boolean
}

function isCandidate(userId: number | null | undefined): boolean {
  return userId != null && props.staffCandidates.some(c => c.userId === userId)
}

// CMP-261207-0105: 担当候補は担当者候補 API の結果だけ。候補に無い現担当者は「指定できない担当者」として選べない形で残す
const staffOptions = computed<StaffOption[]>(() => {
  const options: StaffOption[] = props.staffCandidates
    .filter((c): c is ChartStaffCandidate & { userId: number } => c.userId != null)
    .map(c => ({ userId: c.userId, displayName: c.displayName ?? t('chartRecord.fallback.staff'), disabled: false }))
  const current = props.chart?.staffUserId
  if (current != null && !isCandidate(current)) {
    const name = props.chart?.staffDisplayName || t('chartRecord.fallback.staff')
    options.unshift({
      userId: current,
      displayName: t('chartRecord.form.staffIneligibleOption', { name }),
      disabled: true,
    })
  }
  return options
})

function initialStaffUserId(): number | null {
  if (props.chart) return props.chart.staffUserId ?? null
  const self = props.defaultStaffUserId
  return isCandidate(self) ? (self as number) : null
}

const form = ref({
  customerUserId: (props.chart?.customerUserId ?? null) as number | null,
  staffUserId: initialStaffUserId(),
  visitDate: parseDatePickerDate(props.chart?.visitDate ?? dayjs().tz(userTimezone.value).format('YYYY-MM-DD')),
  chiefComplaint: props.chart?.chiefComplaint ?? '',
  treatmentNote: props.chart?.treatmentNote ?? '',
  nextRecommendation: props.chart?.nextRecommendation ?? '',
  nextVisitRecommendedDate: parseDatePickerDate(props.chart?.nextVisitRecommendedDate),
  allergyInfo: props.chart?.allergyInfo ?? '',
  isSharedToCustomer: props.chart?.isSharedToCustomer ?? false,
})

const { invalid: visitDateInvalid, listeners: visitDateListeners } = useDatePickerManualValidation('yy/mm/dd')
const { invalid: nextDateInvalid, listeners: nextDateListeners } = useDatePickerManualValidation('yy/mm/dd')

// 選ばれている担当者が候補に無い（保存すると BE が 422 CHART_022 を返す）。外す（null）か候補から選び直すまで保存させない
const staffIneligible = computed(() => form.value.staffUserId != null && !isCandidate(form.value.staffUserId))

const canSave = computed(() => {
  if (nextDateInvalid.value) return false
  if (staffIneligible.value) return false
  if (props.chart) return !!props.chart.visitDate && props.chart.version != null
  return form.value.customerUserId != null && form.value.visitDate !== null && !visitDateInvalid.value
})

/** 空欄は送らない（BE で null になる）。未編集の既存値はそのまま送る */
function text(value: string): string | undefined {
  return value.trim() === '' ? undefined : value
}

/** undefined のキーを落とす（JSON で消えるキーを本文に残さない） */
function compact<T extends object>(body: T): T {
  return Object.fromEntries(Object.entries(body).filter(([, v]) => v !== undefined)) as T
}

function commonFields() {
  const f = form.value
  return {
    staffUserId: f.staffUserId ?? undefined,
    chiefComplaint: text(f.chiefComplaint),
    treatmentNote: text(f.treatmentNote),
    nextRecommendation: text(f.nextRecommendation),
    nextVisitRecommendedDate: f.nextVisitRecommendedDate ? toLocalDateString(f.nextVisitRecommendedDate) : undefined,
    allergyInfo: text(f.allergyInfo),
  }
}

function submit() {
  if (!canSave.value || props.submitting) return
  const chart = props.chart
  if (chart) {
    if (!chart.visitDate || chart.version == null) return
    const body: UpdateChartRecordRequest = compact({
      ...commonFields(),
      visitDate: chart.visitDate,
      version: chart.version,
    })
    emit('update', body, form.value.isSharedToCustomer)
    return
  }
  const { customerUserId, visitDate } = form.value
  if (customerUserId == null || visitDate === null) return
  const body: CreateChartRecordRequest = compact({
    ...commonFields(),
    customerUserId,
    visitDate: toLocalDateString(visitDate),
    isSharedToCustomer: form.value.isSharedToCustomer,
  })
  emit('create', body)
}
</script>

<template>
  <div class="space-y-4">
    <div class="grid gap-4 md:grid-cols-2">
      <div class="min-w-0">
        <label for="chart-form-customer" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.customer') }} *</label>
        <template v-if="isEdit">
          <p data-testid="chart-form-customer-fixed" class="py-2">
            {{ props.chart?.customerDisplayName || t('chartRecord.fallback.customer') }}
          </p>
          <small class="text-surface-500">{{ t('chartRecord.form.customerFixed') }}</small>
        </template>
        <template v-else>
          <Select
            v-model="form.customerUserId"
            data-testid="chart-form-customer"
            input-id="chart-form-customer"
            :options="customerOptions"
            option-label="displayName"
            option-value="userId"
            :filter="true"
            :placeholder="t('chartRecord.form.customerPlaceholder')"
            class="w-full"
          />
          <small v-if="customerOptions.length === 0" class="text-surface-500">{{ t('chartRecord.form.noCustomers') }}</small>
        </template>
      </div>
      <div class="min-w-0">
        <label for="chart-form-visit-date" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.visitDate') }} *</label>
        <template v-if="isEdit">
          <p data-testid="chart-form-visit-date-fixed" class="py-2">{{ formatCalendarDay(props.chart?.visitDate) }}</p>
          <small class="text-surface-500">{{ t('chartRecord.form.visitDateFixed') }}</small>
        </template>
        <template v-else>
          <DatePicker
            v-model="form.visitDate"
            data-testid="chart-form-visit-date"
            input-id="chart-form-visit-date"
            date-format="yy/mm/dd"
            class="w-full"
            input-class="min-h-11 text-base"
            show-icon
            :invalid="visitDateInvalid"
            v-on="visitDateListeners"
          />
          <small v-if="visitDateInvalid" class="text-red-600" role="alert">{{ t('common.dateInputInvalid') }}</small>
        </template>
      </div>
    </div>

    <div class="min-w-0">
      <label for="chart-form-staff" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.staff') }}</label>
      <Select
        v-model="form.staffUserId"
        data-testid="chart-form-staff"
        input-id="chart-form-staff"
        :options="staffOptions"
        option-label="displayName"
        option-value="userId"
        option-disabled="disabled"
        :show-clear="true"
        :invalid="staffIneligible"
        :placeholder="t('chartRecord.form.staffPlaceholder')"
        class="w-full"
      />
      <small v-if="staffIneligible" data-testid="chart-form-staff-ineligible" class="text-red-600" role="alert">
        {{ t('chartRecord.form.staffIneligibleWarning') }}
      </small>
      <small v-else-if="staffCandidates.length === 0" data-testid="chart-form-no-staff" class="text-surface-500">
        {{ t('chartRecord.form.noStaffCandidates') }}
      </small>
    </div>

    <div>
      <label for="chart-form-chief-complaint" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.chiefComplaint') }}</label>
      <Textarea
        id="chart-form-chief-complaint"
        v-model="form.chiefComplaint"
        data-testid="chart-form-chief-complaint"
        class="w-full text-base"
        rows="3"
      />
    </div>

    <div>
      <label for="chart-form-treatment-note" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.treatmentNote') }}</label>
      <Textarea
        id="chart-form-treatment-note"
        v-model="form.treatmentNote"
        data-testid="chart-form-treatment-note"
        class="w-full text-base"
        rows="4"
      />
    </div>

    <div>
      <label for="chart-form-allergy" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.allergyInfo') }}</label>
      <Textarea
        id="chart-form-allergy"
        v-model="form.allergyInfo"
        data-testid="chart-form-allergy"
        class="w-full text-base"
        rows="2"
      />
    </div>

    <div class="grid gap-4 md:grid-cols-2">
      <div class="min-w-0">
        <label for="chart-form-next-recommendation" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.nextRecommendation') }}</label>
        <InputText
          id="chart-form-next-recommendation"
          v-model="form.nextRecommendation"
          data-testid="chart-form-next-recommendation"
          class="w-full text-base"
        />
      </div>
      <div class="min-w-0">
        <label for="chart-form-next-visit-date" class="mb-1 block text-sm font-medium">{{ t('chartRecord.form.nextVisitRecommendedDate') }}</label>
        <DatePicker
          v-model="form.nextVisitRecommendedDate"
          data-testid="chart-form-next-visit-date"
          input-id="chart-form-next-visit-date"
          date-format="yy/mm/dd"
          class="w-full"
          input-class="min-h-11 text-base"
          show-icon
          show-button-bar
          :invalid="nextDateInvalid"
          v-on="nextDateListeners"
        />
        <small v-if="nextDateInvalid" class="text-red-600" role="alert">{{ t('common.dateInputInvalid') }}</small>
      </div>
    </div>

    <div class="flex items-center gap-2">
      <ToggleSwitch v-model="form.isSharedToCustomer" data-testid="chart-form-shared" input-id="chart-form-shared" />
      <label for="chart-form-shared" class="text-sm">{{ t('chartRecord.form.isSharedToCustomer') }}</label>
    </div>

    <div class="flex flex-wrap justify-end gap-2">
      <Button :label="t('chartRecord.form.cancel')" severity="secondary" @click="emit('cancel')" />
      <Button
        data-testid="chart-form-submit"
        :label="isEdit ? t('chartRecord.form.update') : t('chartRecord.form.create')"
        icon="pi pi-check"
        :loading="props.submitting"
        :disabled="!canSave || props.submitting"
        @click="submit"
      />
    </div>
  </div>
</template>
