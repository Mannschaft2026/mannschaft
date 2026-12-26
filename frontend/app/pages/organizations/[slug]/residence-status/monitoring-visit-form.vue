<script setup lang="ts">
import { datePickerInputDescription, useDatePickerManualValidation } from '~/composables/useDatePickerManualValidation'
import type { PagedResponse } from '~/types/api'
import type { CommitteeListItem } from '~/types/committee'
import type { ContactResult, MonitoringVisitCreateRequest } from '~/types/residenceStatus'
import type { DwellingUnit, ResidentResponse } from '~/types/resident'
import { parseApiError } from '~/utils/apiError'
import { createLatestGuard } from '~/utils/latestRequest'
import { isScopeNotFound } from '~/utils/loadError'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { createVisit } = useMonitoringVisitApi()
const { getUnits, getResidents } = useResidentApi()
const { listCommittees } = useCommitteeApi()
const { markIfDenied, markDenied } = useScopeNotFound()
const notification = useNotification()
const errorReport = useErrorReport()

// 登録できるのは組織の管理者・副管理者だけ。確かめ終わるまで、住戸や居住者の氏名を読み込まない
const access = useRoleAccess('organization', orgSlug)
const accessError = ref<unknown>(null)
const accessState = computed<'loading' | 'error' | 'outsider' | 'denied' | 'allowed'>(() => {
  if (access.loading.value) return 'loading'
  if (access.roleLoadFailed.value) return 'error'
  if (!access.roleResolved.value) return 'loading'
  if (access.canManageScope.value) return 'allowed'
  return access.roleName.value === null ? 'outsider' : 'denied'
})

// フォーム状態
const visitedAt = ref<Date | null>(new Date())
const { invalid: visitedAtInvalid, listeners: visitedAtListeners } =
  useDatePickerManualValidation('mm/dd/yy', { showTime: true })
const { invalid: nextVisitInvalid, listeners: nextVisitListeners } =
  useDatePickerManualValidation('mm/dd/yy')
const contactResult = ref<ContactResult>('MET')
const considerationMemo = ref<string>('')
const nextVisitRecommendedAt = ref<Date | null>(null)
const unitId = ref<number | null>(null)
const residentId = ref<number | null>(null)
const committeeId = ref<number | null>(null)

// 住戸 → 居住者、委員会の一覧。取得の失敗は 0 件と区別する
const PAGE_SIZE = 100
const units = ref<DwellingUnit[]>([])
const unitsLoading = ref(true)
const unitsError = ref<unknown>(null)
const residents = ref<ResidentResponse[]>([])
const residentsLoading = ref(false)
const residentsError = ref<unknown>(null)
const committees = ref<CommitteeListItem[]>([])
const committeesLoading = ref(true)
const committeesError = ref<unknown>(null)
const residentsGuard = createLatestGuard()

const unitOptions = computed(() => units.value.map(u => ({ label: u.unitNumber, value: u.id })))
const residentOptions = computed(() => residents.value.map((r) => {
  const name = `${r.lastName} ${r.firstName}`
  return { label: r.moveOutDate ? t('residence_status.visit_form.resident_moved_out', { name }) : name, value: r.id }
}))
// 縮小表示（LIMITED）の行にも必ず入るのは、番号と名前だけ
const committeeOptions = computed(() => committees.value.map(c => ({ label: c.name, value: c.id })))

/** 1ページの上限（100件）を超えても選べるよう、全ページを取る。 */
async function fetchAll<T>(fetchPage: (params: { page: number, size: number }) => Promise<PagedResponse<T>>): Promise<T[]> {
  const rows: T[] = []
  let totalPages = 1
  for (let page = 0; page < totalPages; page++) {
    const res = await fetchPage({ page, size: PAGE_SIZE })
    rows.push(...res.data)
    totalPages = res.meta.totalPages
  }
  return rows
}

async function loadUnits() {
  unitsLoading.value = true
  unitsError.value = null
  try {
    units.value = await fetchAll(params => getUnits('organization', orgSlug.value, params))
  }
  catch (e) {
    unitsError.value = e
  }
  finally {
    unitsLoading.value = false
  }
}

async function loadCommittees() {
  committeesLoading.value = true
  committeesError.value = null
  try {
    committees.value = await fetchAll(params => listCommittees(orgSlug.value, params))
  }
  catch (e) {
    committeesError.value = e
  }
  finally {
    committeesLoading.value = false
  }
}

/** 選んだ住戸の居住者を取る。住戸を続けて変えても、最後に選んだ住戸の応答だけを反映する。 */
async function loadResidents() {
  const isLatest = residentsGuard.next()
  residentId.value = null
  residents.value = []
  residentsError.value = null
  if (unitId.value === null) return
  residentsLoading.value = true
  try {
    const res = await getResidents('organization', orgSlug.value, unitId.value)
    if (isLatest()) residents.value = res.data
  }
  catch (e) {
    if (isLatest()) residentsError.value = e
  }
  finally {
    if (isLatest()) residentsLoading.value = false
  }
}
watch(unitId, loadResidents)

async function loadAccess() {
  accessError.value = null
  const result = await access.loadPermissions()
  if (!result.ok && !markIfDenied(result.error)) accessError.value = result.error
}

watch(accessState, async (state) => {
  // 所属していない人には、権限の有無を示さず共通の「見つかりません」を出す
  if (state === 'outsider') markDenied()
  if (state !== 'allowed') return
  await Promise.all([loadUnits(), loadCommittees()])
  // どちらの一覧も見られない人には、共通の「見つかりません」を出す（FE規約 §12）
  if (isScopeNotFound(unitsError.value)) markIfDenied(committeesError.value)
})
onMounted(loadAccess)

const submitting = ref(false)
const submitError = ref('')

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

const SUBMIT_ERROR_KEYS: Record<string, string> = {
  RESIDENCE_STATUS_011: 'residence_status.visit_form.error_consent_revoked',
  RESIDENCE_STATUS_016: 'residence_status.visit_form.error_committee_not_found',
  RESIDENCE_STATUS_018: 'residence_status.visit_form.error_resident_not_found',
  RESIDENCE_STATUS_019: 'residence_status.visit_form.error_duplicate',
  FEATURE_GATE_001: 'error.featureDisabled',
}

function submitErrorMessage(error: unknown): string {
  const { status, code } = parseApiError(error)
  if (code && Object.hasOwn(SUBMIT_ERROR_KEYS, code)) return t(SUBMIT_ERROR_KEYS[code]!)
  if (status === 400) return t('residence_status.visit_form.error_invalid')
  if (status === 403) return t('residence_status.visit_form.error_forbidden')
  return t('residence_status.visit_form.error_failed')
}

// 送信処理
async function handleSubmit() {
  if (submitting.value || accessState.value !== 'allowed') return
  const date = visitedAt.value
  if (!date || visitedAtInvalid.value || nextVisitInvalid.value) return
  if (residentId.value === null || committeeId.value === null) return

  submitting.value = true
  submitError.value = ''
  // 画面は分までなので、秒以下を切り捨てて送る。残すと、見た目が同じ訪問が別の訪問として登録される
  const visitedMinute = new Date(date)
  visitedMinute.setSeconds(0, 0)
  const payload: MonitoringVisitCreateRequest = {
    committeeId: committeeId.value,
    residentRegistryId: residentId.value,
    visitedAt: visitedMinute.toISOString(),
    contactResult: contactResult.value,
    considerationMemo: considerationMemo.value || null,
    // BE の nextVisitRecommendedAt は LocalDate。UTC 基準の toISOString() では日付が 1 日ずれる
    nextVisitRecommendedAt: nextVisitRecommendedAt.value
      ? toLocalDateString(nextVisitRecommendedAt.value)
      : null,
  }
  try {
    await createVisit(orgSlug.value, payload)
  }
  catch (e) {
    errorReport.captureQuiet(e, { context: 'monitoring-visit-form' })
    submitError.value = submitErrorMessage(e)
    submitting.value = false
    return
  }
  // 登録後は画面が切り替わるまで送信中のままにし、同じ内容を送り直させない
  notification.success(t('residence_status.visit_form.submitted'))
  await navigateTo(`/organizations/${orgSlug.value}/residence-status/dashboard`)
}

function handleCancel() {
  // ダッシュボードも管理者向けなので、権限の無い人は組織のページへ戻す
  const suffix = accessState.value === 'denied' ? '' : '/residence-status/dashboard'
  navigateTo(`/organizations/${orgSlug.value}${suffix}`)
}
const monitoringVisitedAtDescription = {
  pcInputText: { root: { 'aria-describedby': 'monitoring-visited-at-error', 'aria-required': true } },
}
const requiredSelect = {
  label: { 'aria-required': true },
  // 一覧の幅を欄に揃え（min-width は PrimeVue が欄の幅で付ける）、長い名前は折り返す。狭い画面で横にはみ出させない
  overlay: { class: 'w-0' },
  option: { class: '!whitespace-normal break-words' },
}
const monitoringNextVisitDescription = datePickerInputDescription('monitoring-next-visit-error')
</script>

<template>
  <div class="flex flex-col gap-6 p-4 sm:p-6 max-w-2xl mx-auto">
    <div class="flex items-center gap-4">
      <Button
        icon="pi pi-arrow-left"
        text
        severity="secondary"
        :aria-label="$t('button.back')"
        @click="handleCancel"
      />
      <h1 class="text-2xl font-bold">
        {{ $t('residence_status.visit_form.title') }}
      </h1>
    </div>

    <PageLoading v-if="accessState === 'loading' || accessState === 'outsider'" data-testid="visit-access-loading" />
    <DashboardErrorState
      v-else-if="accessState === 'error'"
      :error="accessError ?? undefined"
      testid="visit-access-error"
      @retry="loadAccess"
    />
    <div v-else-if="accessState === 'denied'" class="flex flex-col items-center">
      <DashboardErrorState
        kind="forbidden"
        :message="$t('residence_status.visit_form.error_forbidden')"
        testid="visit-access-denied"
      />
      <Button
        :label="$t('button.back')"
        severity="secondary"
        outlined
        data-testid="visit-access-back"
        @click="handleCancel"
      />
    </div>
    <template v-else>
      <div class="flex flex-col gap-5 border rounded p-4 sm:p-6 bg-white dark:bg-surface-800">
        <!-- 住戸 -->
        <div class="flex flex-col gap-1">
          <label id="visit-unit-label" class="text-sm font-medium">{{ $t('residence_status.visit_form.unit') }} <span class="text-red-500">*</span></label>
          <DashboardErrorState
            v-if="unitsError"
            :error="unitsError"
            testid="visit-unit-error"
            @retry="loadUnits"
          />
          <template v-else>
            <Select
              v-model="unitId"
              :options="unitOptions"
              option-label="label"
              option-value="value"
              filter
              aria-labelledby="visit-unit-label"
              :pt="requiredSelect"
              :loading="unitsLoading"
              :disabled="unitOptions.length === 0"
              :placeholder="$t('residence_status.visit_form.unit_placeholder')"
              class="w-full"
              data-testid="visit-unit-select"
            />
            <small v-if="!unitsLoading && units.length === 0" class="text-sm text-surface-600 dark:text-surface-300" data-testid="visit-unit-empty">
              {{ $t('residence_status.visit_form.unit_empty') }}
            </small>
          </template>
        </div>

        <!-- 居住者 -->
        <div class="flex flex-col gap-1">
          <label id="visit-resident-label" class="text-sm font-medium">{{ $t('residence_status.visit_form.resident') }} <span class="text-red-500">*</span></label>
          <DashboardErrorState
            v-if="residentsError"
            :error="residentsError"
            testid="visit-resident-error"
            @retry="loadResidents"
          />
          <template v-else>
            <Select
              v-model="residentId"
              :options="residentOptions"
              option-label="label"
              option-value="value"
              filter
              aria-labelledby="visit-resident-label"
              :pt="requiredSelect"
              :loading="residentsLoading"
              :disabled="residentOptions.length === 0"
              :placeholder="unitId === null ? $t('residence_status.visit_form.resident_placeholder_no_unit') : $t('residence_status.visit_form.resident_placeholder')"
              class="w-full"
              data-testid="visit-resident-select"
            />
            <small v-if="unitId !== null && !residentsLoading && residents.length === 0" class="text-sm text-surface-600 dark:text-surface-300" data-testid="visit-resident-empty">
              {{ $t('residence_status.visit_form.resident_empty') }}
            </small>
          </template>
        </div>

        <!-- 委員会 -->
        <div class="flex flex-col gap-1">
          <label id="visit-committee-label" class="text-sm font-medium">{{ $t('residence_status.visit_form.committee') }} <span class="text-red-500">*</span></label>
          <DashboardErrorState
            v-if="committeesError"
            :error="committeesError"
            testid="visit-committee-error"
            @retry="loadCommittees"
          />
          <template v-else>
            <Select
              v-model="committeeId"
              :options="committeeOptions"
              option-label="label"
              option-value="value"
              filter
              aria-labelledby="visit-committee-label"
              :pt="requiredSelect"
              :loading="committeesLoading"
              :disabled="committeeOptions.length === 0"
              :placeholder="$t('residence_status.visit_form.committee_placeholder')"
              class="w-full"
              data-testid="visit-committee-select"
            />
            <small v-if="!committeesLoading && committees.length === 0" class="text-sm text-surface-600 dark:text-surface-300" data-testid="visit-committee-empty">
              {{ $t('residence_status.visit_form.committee_empty') }}
            </small>
          </template>
        </div>

        <!-- 訪問日時 -->
        <div class="flex flex-col gap-1">
          <label for="visit-visited-at" class="text-sm font-medium">{{ $t('residence_status.common.visited_at') }} <span class="text-red-500">*</span></label>
          <DatePicker
            v-model="visitedAt"
            input-id="visit-visited-at"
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
          <label id="visit-contact-result-label" class="text-sm font-medium">{{ $t('residence_status.common.contact_result') }} <span class="text-red-500">*</span></label>
          <div role="radiogroup" aria-labelledby="visit-contact-result-label" aria-required="true" class="flex flex-wrap gap-x-4 gap-y-2">
            <div
              v-for="option in contactResultOptions"
              :key="option.value"
              class="flex items-center cursor-pointer"
            >
              <RadioButton
                v-model="contactResult"
                :input-id="`contact-result-${option.value}`"
                :value="option.value"
              />
              <label
                :for="`contact-result-${option.value}`"
                class="flex min-h-11 cursor-pointer items-center ps-2 text-sm"
              >
                {{ option.label }}
              </label>
            </div>
          </div>
        </div>

        <!-- 考慮メモ（任意） -->
        <div class="flex flex-col gap-1">
          <label for="visit-memo" class="text-sm font-medium">{{ $t('residence_status.visit_form.memo') }} <span class="text-gray-400 text-xs">{{ $t('residence_status.visit_form.memo_hint') }}</span></label>
          <Textarea
            id="visit-memo"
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
          <label for="visit-next-visit" class="text-sm font-medium">{{ $t('residence_status.common.next_visit') }} <span class="text-gray-400 text-xs">{{ $t('residence_status.visit_form.optional') }}</span></label>
          <DatePicker
            v-model="nextVisitRecommendedAt"
            input-id="visit-next-visit"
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
      </div>

      <Message v-if="submitError" severity="error" :closable="false" data-testid="visit-submit-error">
        {{ submitError }}
      </Message>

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
          :disabled="residentId === null || committeeId === null"
          @click="handleSubmit"
        />
      </div>
    </template>
  </div>
</template>
