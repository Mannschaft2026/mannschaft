<script setup lang="ts">
import dayjs from 'dayjs'
import { datePickerInputDescription, useDatePickerManualValidation } from '~/composables/useDatePickerManualValidation'
import {
  MEMBER_PAGE_SIZE,
  shouldShowPaginator,
  useHourlyRateMemberPage,
  type MemberRateRow,
} from '~/composables/shift/useHourlyRateMemberPage'
import {
  isValidHourlyRate,
  useShiftHourlyRateApi,
  validateHourlyRate,
  type HourlyRateValidationKey,
} from '~/composables/shift/useShiftHourlyRateApi'
import type { ShiftHourlyRateResponse } from '~/types/shift'
import { todayInTimezone } from '~/utils/calendarWeek'
import { classifyLoadError } from '~/utils/loadError'
import { formatNumericLocalDate, parseDatePickerDate } from '~/utils/localDate'

/**
 * チーム設定 > 時給設定（CMP-260910-1555）。
 *
 * 時給を登録する入口が画面に 1 つも無かったため、シフトを公開しても予算の消化額が
 * 0 円のままで閾値警告も一度も出ない、という欠陥の入口側の根治。
 * 時給は「ユーザー × チーム × 適用開始日」の履歴管理型なので、登録は常に追加であり
 * 過去の設定は消えない（表示は「現在有効な時給」＋ダイアログ内の履歴一覧）。
 *
 * 一覧はチーム全員を一括で取得する（CMP-260912-1525）。メンバーも時給も
 * 一括取得の経路を使うので、サーバーへの要求は画面あたり合計 3 回（メンバー・現在・適用開始前）で、
 * サーバー側の処理量は人数に比例する（詳細は useHourlyRateMemberPage の Javadoc）。
 * 表のページ送りは取得済み配列のクライアント側切り出しであり、要求は増えない。
 */
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { team: gateTeam, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { t, locale } = useI18n()
const notification = useNotification()
const { markIfDenied, markDenied } = useScopeNotFound()
const { loadAll } = useHourlyRateMemberPage()
const { getHourlyRate, setHourlyRate } = useShiftHourlyRateApi()
// CMP-261125-2114: 時給の閲覧は ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・時給閲覧切替が ON の DEPUTY_ADMIN、
// 登録・変更は ADMIN と MANAGE_SHIFTS 付き DEPUTY_ADMIN だけ（BE: ShiftManageAccessGate）。
const { canViewHourlyRate, canManageShift, loadPermissions } = useShiftPermission(teamSlug, { autoLoad: false })

const loading = ref(true)
const saving = ref(false)
/** 一覧の取得に失敗した内容（403/404 は共通の「見つかりません」に任せるので入れない）。 */
const loadError = shallowRef<unknown>(undefined)
const rows = ref<MemberRateRow[]>([])
const teamNumericId = ref<number | null>(null)
const totalRecords = ref(0)
const firstRow = ref(0)

const showDialog = ref(false)
const targetRow = ref<MemberRateRow | null>(null)
const history = ref<ShiftHourlyRateResponse[]>([])
const historyLoading = ref(false)
const formRate = ref<number | null>(null)
const formEffectiveFrom = ref<Date | null>(null)
const {
  invalid: effectiveFromInvalid,
  listeners: effectiveFromListeners,
  reset: resetEffectiveFromValidation,
} = useDatePickerManualValidation('yy-mm-dd')
/**
 * 時給欄の検証エラー（表示中のメッセージキー）。null なら問題なし。
 * 入力欄側でクランプしないため、0・未入力・上限超過はここに載って画面に理由が出る。
 */
const formRateError = ref<HourlyRateValidationKey | null>(null)

/**
 * 表示中の検証エラー文言（無ければ null）。
 * エラーの解除は入力欄コンポーネントの clear-error（打鍵ごとに発火）で行う。
 * InputNumber は打鍵中に v-model を更新しないため、v-model の watch では
 * 直している間もエラーが赤いまま残ってしまう。
 */
const formRateErrorMessage = computed(() =>
  formRateError.value === null ? null : t(`shift.hourlyRate.validation.${formRateError.value}`),
)

/**
 * 時給が未設定のメンバー数（適用開始前の時給がある人は含めない）。全員を一括取得しているので、
 * 表示中のページに限らず常にチーム全体の件数である。
 */
const missingCount = computed(() => rows.value.filter(r => !r.rate && !r.upcoming).length)
/** 時給の適用開始前のメンバー数（現在有効な時給がある人は含めない）。 */
const upcomingCount = computed(() => rows.value.filter(r => !r.rate && r.upcoming).length)
/** 1 ページに収まらないならページャーを出す（出ないと 101 人目以降へ到達できない）。 */
const showPaginator = computed(() => shouldShowPaginator(totalRecords.value))

function formatRate(rate: ShiftHourlyRateResponse): string {
  return t('shift.hourlyRate.perHour', { amount: Number(rate.hourlyRate).toLocaleString('ja-JP') })
}

/** 数値 teamId。時給 API は slug ではなく数値 ID を要求する。ゲート（useTeamAccessGate）が取得済みのチーム詳細から得て、getTeam を再取得しない。 */
function resolveTeamNumericId(): number {
  const numericId = Number(gateTeam.value?.numericId)
  if (!Number.isInteger(numericId) || numericId <= 0) {
    throw new Error('team_numeric_id_missing')
  }
  return numericId
}

/** チームのタイムゾーンの今日（YYYY-MM-DD）。一覧の基準日と登録の適用開始日の初期値に使う。 */
function teamToday(): string {
  return todayInTimezone(gateTeam.value?.timezone ?? 'Asia/Tokyo')
}

async function loadRows() {
  loading.value = true
  loadError.value = undefined
  try {
    const teamId = teamNumericId.value ?? resolveTeamNumericId()
    teamNumericId.value = teamId
    // 基準日はチームのタイムゾーンの今日。現在・適用開始前の両方の取得に同じ値を使う。
    const today = teamToday()
    const result = await loadAll(teamSlug, teamId, today)
    rows.value = result.rows
    totalRecords.value = result.totalElements
  }
  catch (error) {
    // 取り直しに失敗したら古い一覧と人数を残さない
    rows.value = []
    totalRecords.value = 0
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(error)) return
    loadError.value = error
    // 5xx のトーストは useApi が一元的に出すので重ねない
    if (classifyLoadError(error) !== 'server') notification.error(t('shift.hourlyRate.loadFailed'))
  }
  finally {
    loading.value = false
  }
}

/** 表示位置を覚えるだけ。取得済みの配列を切り出すので再取得は起こさない。 */
function onPage(event: { page: number }) {
  firstRow.value = event.page * MEMBER_PAGE_SIZE
}

function openEdit(row: MemberRateRow) {
  if (!canManageShift.value) return
  targetRow.value = row
  const editing = row.rate ?? row.upcoming
  formRate.value = editing ? Number(editing.hourlyRate) : null
  // 適用開始前の時給はその開始日のまま訂正する（今日付けの別登録にしない）。それ以外は端末ではなくチームの今日。DatePicker にはその暦日のローカル 0:00 を渡して日がずれないようにする
  formEffectiveFrom.value = parseDatePickerDate(row.upcoming?.effectiveFrom ?? teamToday())
  resetEffectiveFromValidation()
  formRateError.value = null
  history.value = []
  showDialog.value = true
  void loadHistory(row)
}

/** 対象メンバーの時給履歴（適用開始日の降順）を読む。過去の設定が残っていることを画面で示す。 */
async function loadHistory(row: MemberRateRow) {
  if (teamNumericId.value === null) return
  historyLoading.value = true
  try {
    history.value = await getHourlyRate(teamNumericId.value, row.member.userId)
  }
  catch {
    notification.error(t('shift.hourlyRate.historyLoadFailed'))
  }
  finally {
    historyLoading.value = false
  }
}

/**
 * 欄を離れた時点で新たに知らせるのは上限超過だけ（CMP-261223-1612）。
 * 0・未入力の案内は従来どおり保存時に出し、確定値が同じ問題のままなら残す。
 * IME 入力は clear-error が上がらないので、解消した案内はここで消す。
 */
function onRateCommit(rate: number | null) {
  const key = validateHourlyRate(rate)
  formRateError.value = key === 'rateMax' || key === formRateError.value ? key : null
}

async function submit() {
  const row = targetRow.value
  const teamId = teamNumericId.value
  const effectiveFrom = formEffectiveFrom.value
  if (!row || teamId === null || effectiveFromInvalid.value || !effectiveFrom) return
  // BE は 0 以下と上限超過を 400 にする。画面側で同じ条件を課して入口で弾く。
  // 入力欄は値をクランプしないので、打った値のままここへ来て弾かれ、理由が欄の下に出る。
  const rate = formRate.value
  if (!isValidHourlyRate(rate)) {
    // isValidHourlyRate が false のとき validateHourlyRate は必ずキーを返す（?? は型を絞るための保険）。
    const validationKey = validateHourlyRate(rate) ?? 'rateRequired'
    formRateError.value = validationKey
    notification.error(t(`shift.hourlyRate.validation.${validationKey}`))
    return
  }
  saving.value = true
  try {
    await setHourlyRate(teamId, {
      userId: row.member.userId,
      hourlyRate: rate,
      effectiveFrom: dayjs(effectiveFrom).format('YYYY-MM-DD'),
    })
    notification.success(t('shift.hourlyRate.saved'))
    showDialog.value = false
    await loadRows()
  }
  catch {
    notification.error(t('shift.hourlyRate.saveFailed'))
  }
  finally {
    saving.value = false
  }
}

onGateOk(async () => {
  const result = await loadPermissions()
  if (!result.ok) {
    loading.value = false
    if (markIfDenied(result.error)) return
    notification.error(t('shift.hourlyRate.permissionLoadFailed'))
    return
  }
  if (!canViewHourlyRate.value) {
    // 導線を隠すだけでは URL 直打ちを防げない。BE も 403 を返すが、画面側でも明示的に弾く。
    // 権限の有無を示唆せず共通の「見つかりません」へ（CMP-261125-1108）
    markDenied()
    loading.value = false
    return
  }
  await loadRows()
})
const hourlyRateEffectiveFromDescription = datePickerInputDescription('hourly-rate-effective-from-error')
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="container mx-auto max-w-4xl p-4">
        <PageHeader :title="$t('shift.hourlyRate.title')" class="mb-4" />
        <p class="mb-4 text-sm text-surface-600 dark:text-surface-300">
          {{ $t('shift.hourlyRate.description') }}
        </p>

        <PageLoading v-if="loading" />

        <DashboardErrorState
          v-else-if="loadError !== undefined"
          testid="hourly-rate-load-error"
          :error="loadError"
          @retry="loadRows"
        />

        <template v-else>
          <Message
            v-if="!canManageShift"
            severity="info"
            :closable="false"
            class="mb-4"
            data-testid="hourly-rate-readonly-notice"
          >
            {{ $t('shift.hourlyRate.readOnlyNotice') }}
          </Message>
          <Message
            v-if="missingCount > 0"
            severity="warn"
            :closable="false"
            class="mb-4"
            data-testid="hourly-rate-missing-banner"
          >
            {{ $t('shift.hourlyRate.missingWarning', { count: missingCount }) }}
          </Message>
          <Message
            v-if="upcomingCount > 0"
            severity="info"
            :closable="false"
            class="mb-4"
            data-testid="hourly-rate-upcoming-banner"
          >
            {{ $t('shift.hourlyRate.upcomingNotice', { count: upcomingCount }) }}
          </Message>

          <div class="overflow-x-auto">
            <DataTable
              :value="rows"
              striped-rows
              data-key="member.userId"
              data-testid="hourly-rate-table"
              :paginator="showPaginator"
              :rows="MEMBER_PAGE_SIZE"
              :first="firstRow"
              @page="onPage"
            >
              <Column :header="$t('shift.hourlyRate.column.member')">
                <template #body="{ data }: { data: MemberRateRow }">
                  <span class="font-medium">{{ data.member.displayName }}</span>
                </template>
              </Column>
              <Column :header="$t('shift.hourlyRate.column.rate')" header-class="whitespace-nowrap" body-class="whitespace-nowrap">
                <template #body="{ data }: { data: MemberRateRow }">
                  <span v-if="data.rate" data-testid="hourly-rate-value">
                    {{ formatRate(data.rate) }}
                  </span>
                  <span
                    v-else-if="data.upcoming"
                    class="flex flex-wrap items-center gap-2"
                    data-testid="hourly-rate-upcoming"
                  >
                    <Tag severity="info" :value="$t('shift.hourlyRate.upcoming')" />
                    <span>{{ formatRate(data.upcoming) }}</span>
                  </span>
                  <Tag v-else severity="warn" :value="$t('shift.hourlyRate.unset')" data-testid="hourly-rate-unset" />
                </template>
              </Column>
              <Column :header="$t('shift.hourlyRate.column.effectiveFrom')" header-class="whitespace-nowrap" body-class="whitespace-nowrap">
                <template #body="{ data }: { data: MemberRateRow }">
                  <span v-if="data.rate">{{ formatNumericLocalDate(data.rate.effectiveFrom, locale) }}</span>
                  <span v-else-if="data.upcoming" data-testid="hourly-rate-upcoming-from">{{ formatNumericLocalDate(data.upcoming.effectiveFrom, locale) }}</span>
                  <span v-else class="text-surface-400">—</span>
                </template>
              </Column>
              <Column v-if="canManageShift" :header="$t('label.actions')">
                <template #body="{ data }: { data: MemberRateRow }">
                  <Button
                    :label="data.rate || data.upcoming ? $t('button.edit') : $t('shift.hourlyRate.setButton')"
                    :icon="data.rate || data.upcoming ? 'pi pi-pencil' : 'pi pi-plus'"
                    size="small"
                    text
                    class="min-h-11 [&_.p-button-label]:!whitespace-nowrap"
                    :data-testid="`hourly-rate-edit-${data.member.userId}`"
                    @click="openEdit(data)"
                  />
                </template>
              </Column>
              <template #empty>
                <DashboardEmptyState :message="$t('shift.hourlyRate.noMembers')" />
              </template>
            </DataTable>
          </div>
        </template>

        <Dialog
          v-model:visible="showDialog"
          :header="$t('shift.hourlyRate.dialogTitle', { name: targetRow?.member.displayName ?? '' })"
          :style="{ width: '480px' }"
          modal
        >
          <form class="flex flex-col gap-4" @submit.prevent="submit">
            <div class="flex flex-col gap-2">
              <label for="hourly-rate-input">{{ $t('shift.hourlyRate.column.rate') }}</label>
              <HourlyRateAmountInput
                v-model="formRate"
                :error-message="formRateErrorMessage"
                error-id="hourly-rate-error"
                @clear-error="formRateError = null"
                @commit="onRateCommit"
              />
            </div>
            <div class="flex flex-col gap-2">
              <label for="hourly-rate-effective-from-input">{{ $t('shift.hourlyRate.column.effectiveFrom') }}</label>
              <DatePicker
                id="hourly-rate-effective-from"
                v-model="formEffectiveFrom"
                input-id="hourly-rate-effective-from-input"
                :invalid="effectiveFromInvalid || !formEffectiveFrom"
                :pt="hourlyRateEffectiveFromDescription"
                date-format="yy-mm-dd"
                class="w-full"
                data-testid="hourly-rate-effective-from"
                v-on="effectiveFromListeners"
              />
              <small
                v-if="effectiveFromInvalid || !formEffectiveFrom"
                id="hourly-rate-effective-from-error"
                class="text-sm text-red-600"
                role="alert"
              >{{ t('common.dateInputInvalid') }}</small>
              <small class="text-surface-500">{{ $t('shift.hourlyRate.effectiveFromHint') }}</small>
            </div>

            <div class="flex flex-col gap-2">
              <span class="font-medium">{{ $t('shift.hourlyRate.historyTitle') }}</span>
              <PageLoading v-if="historyLoading" />
              <ul v-else-if="history.length > 0" class="text-sm" data-testid="hourly-rate-history">
                <li v-for="item in history" :key="item.id" class="py-1">
                  {{ formatNumericLocalDate(item.effectiveFrom, locale) }} —
                  {{ formatRate(item) }}
                </li>
              </ul>
              <span v-else class="text-sm text-surface-500">{{ $t('shift.hourlyRate.noHistory') }}</span>
            </div>

            <div class="flex justify-end gap-2">
              <Button
                :label="$t('button.cancel')"
                severity="secondary"
                text
                class="min-h-11"
                @click="showDialog = false"
              />
              <Button
                type="submit"
                :label="$t('button.save')"
                icon="pi pi-save"
                :loading="saving"
                class="min-h-11"
                data-testid="hourly-rate-save-btn"
              />
            </div>
          </form>
        </Dialog>
      </div>
    </template>
  </div>
</template>
