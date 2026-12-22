<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import dayjs from 'dayjs'
import ConsumptionSummaryDialog from '~/components/shift-budget/ConsumptionSummaryDialog.vue'
import { parseApiError } from '~/utils/apiError'
import type {
  AllocationResponse,
  ClosePeriodResponse,
  ConsumptionStatus,
  MonthlyCloseRequest,
} from '~/types/shiftBudget'

/**
 * F08.7 Phase 10-γ: 予算ダッシュボード (`/admin/shift-budget/dashboard`)。
 *
 * <p>設計書 §7.4 に準拠。allocation 一覧から消化率の集計を表示。
 * 月次締め実行ボタン (BUDGET_ADMIN) と関連画面リンクを提供する。</p>
 */
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const { userTimezone } = useDatetime()
const scopeStore = useScopeStore()
const notification = useNotification()
const api = useShiftBudgetApi()

// ストアの組織 ID は数値 ID（文字列）。BE のヘッダ X-Organization-Id は数値のみ受けるため number で扱う（CMP-261126-1100）
const organizationId = computed(() => {
  if (scopeStore.current.type !== 'organization') return null
  const id = Number(scopeStore.current.id)
  return Number.isSafeInteger(id) && id > 0 ? id : null
})

// 入口ガード（CMP-261121-2127）。BE の閲覧系 API と同じく「組織に在籍し BUDGET_VIEW を持つ」利用者だけを通す
// （組織の ADMIN / DEPUTY_ADMIN というロールでは判定しない）。判定が通るまで API を呼ばず本文も出さない。
// 組織スコープ以外は対象外で、ページ自身の「組織を選択」案内に任せる。
const budgetAccess = useShiftBudgetAdminAccess()
/**
 * 予算の管理操作（BUDGET_ADMIN）を出してよいかの判定。
 * BE は権限が無ければ 403 を返す（その防御は外していない）。ここでは弾かれる操作を
 * そもそも画面に出さないために使う。CMP-260913-1251。
 */
const { canManageBudget, canViewBudget } = budgetAccess
const { ready } = useShiftBudgetViewGuard(budgetAccess)


const allocations = ref<AllocationResponse[]>([])
const loading = ref(false)
const summaryAllocation = ref<AllocationResponse | null>(null)
/** 取得の失敗。空配列のまま空状態・KPI 0 件に化けさせないために保持する。 */
const loadError = ref<unknown>(null)
const loadFailed = ref(false)

const monthlyCloseVisible = ref(false)
const monthlyCloseForm = ref<{ periodKey: string | null }>({ periodKey: null })
const monthlyCloseExecuting = ref(false)
const closePeriods = ref<ClosePeriodResponse[]>([])
/**
 * ダイアログが表示している期間一覧の取得元組織。締め実行時に現在の組織と一致することを確かめる
 * （CMP-260909-2152 α Codex 検分 P2）。組織ごとに締め日が違うので、旧組織の期間を確認した操作で新組織を締めない。
 */
const closePeriodsOrganizationId = ref<number | null>(null)

/**
 * 取得の世代。組織切替や再取得のたびに進め、応答の反映時に「取得時の組織が現在の組織で、かつ最新の取得」かを確かめる
 * （settings.vue と同じ世代ガード。CMP-260909-2152 α Codex 検分 P2）。旧組織の応答が後着して新組織の画面を上書きしないようにする。
 */
let loadGeneration = 0
let closePeriodsGeneration = 0
/** 組織の世代。組織を切り替えるたびに進め、締め実行の応答を送信時の組織の画面にだけ反映する。 */
let scopeGeneration = 0

/**
 * 期間一覧の初回の取得範囲（期間キー。今日を含む期間の 12 か月前〜翌月）。それより前の期間は「前の期間を表示」で
 * 12 か月ずつ遡って取得する（CMP-260909-2152 r20 P2。13 か月以上前の仕訳衝突を解消した後に、その期間までを再締めできるようにする）。
 */
const CLOSE_PERIOD_LOOKBACK_MONTHS = 12
/** 期間一覧 API が1回に返せる最大の月数（BE の上限 36 か月）。表示中の範囲の読み直しはこれを超えないよう分けて取得する */
const CLOSE_PERIOD_MAX_MONTHS_PER_REQUEST = 36
/** 表示中の期間一覧の最も古い期間キー（YYYY-MM）。未取得は null */
const closePeriodsFrom = ref<string | null>(null)
/** 前の期間の取得中 */
const loadingOlderClosePeriods = ref(false)

/**
 * 終了済み（終了日当日を含む）の期間だけが締められる。判定はサーバーの業務日（Asia/Tokyo）で BE が返す ended を正とし、
 * 利用者端末のタイムゾーンの「今日」では判定しない（締め API の 409 判定とずらさない。CMP-260909-2152 再検分 P2-4）。
 */
function isEnded(period: ClosePeriodResponse): boolean {
  return period.ended
}

function periodLabel(period: ClosePeriodResponse): string {
  return t('shiftBudget.closePeriod.label', { start: period.period_start, end: period.period_end })
}

const closePeriodOptions = computed(() =>
  closePeriods.value.map(p => ({
    value: p.period_key,
    label: isEnded(p) ? periodLabel(p) : `${periodLabel(p)}（${t('shiftBudget.closePeriod.notEnded')}）`,
    disabled: !isEnded(p),
  })),
)

/** 期間キーの形式（YYYY-MM・月 01〜12）。CMP-261021-0657 AC-3 を α の期間選択で引き継ぐ。 */
const PERIOD_KEY_PATTERN = /^\d{4}-(0[1-9]|1[0-2])$/

/** 選択中の期間キー（前後空白を除く）。未選択は null。 */
const selectedPeriodKey = computed(() => {
  const key = monthlyCloseForm.value.periodKey
  return key === null ? null : key.trim()
})

/** 期間キーの形式が不正（未選択は形式不正としない）。不正な間は実行ボタンを無効にし、形式エラーを出す。 */
const periodKeyInvalid = computed(() =>
  selectedPeriodKey.value !== null && !PERIOD_KEY_PATTERN.test(selectedPeriodKey.value),
)

const selectedClosePeriod = computed(() => {
  if (selectedPeriodKey.value === null || periodKeyInvalid.value) return null
  return closePeriods.value.find(p => p.period_key === selectedPeriodKey.value) ?? null
})

/**
 * 選んだ期間より前の終了済みの期間（古い順）。手動締めは、選んだ期間より前に未締めの期間があれば、それも古い順に先に確定する
 * （CMP-260909-2152 r18 P2-4）。締め済みかどうかは既存 API では分からないので、取得済みの一覧の範囲で候補として列挙する。
 */
const catchUpPeriods = computed(() => {
  const selected = selectedClosePeriod.value
  if (!selected) return []
  return closePeriods.value
    .filter(p => p.period_key < selected.period_key && isEnded(p))
    .sort((a, b) => a.period_key.localeCompare(b.period_key))
})

/**
 * BE が 409 SHIFT_BUDGET_040（確認後に締め期間の境界が変わった）で拒否した期間キー（CMP-260909-2152 r18 P2-2）。
 * 期間を読み直し、ダイアログ内に理由を出して、新しい境界で改めて確認を求める（自動で再送しない）。
 */
const boundaryChangedKey = ref<string | null>(null)

/** BE が 409 SHIFT_BUDGET_032（期間が未終了）で拒否した期間キー。ダイアログ内に理由を出し、同じ期間を再送しない。 */
const notEndedRejectedKey = ref<string | null>(null)

/**
 * 034 を受けた後の期間の読み直しに失敗した（CMP-260909-2152 r19 P3）。古い期間のまま再送させないため、
 * 実行ボタンを無効にして再読込を案内する。ダイアログを開き直す・組織を切り替えると解除する。
 */
const boundaryReloadFailed = ref(false)

/**
 * 選択中の期間が未終了か（BE の ended=false、または BE が 409 SHIFT_BUDGET_032 で拒否した期間）。
 * 未終了の間は実行ボタンを無効にして理由を出し、確認文は出さない（CMP-261021-0657 AC-3）。
 */
const selectedPeriodNotEnded = computed(() => {
  const period = selectedClosePeriod.value
  if (!period) return false
  return !isEnded(period) || notEndedRejectedKey.value === period.period_key
})

/**
 * 選択中の期間が終了済みのときだけ実行できる（未終了は 409 を待たずに止める）。前の期間の取得中は実行させない
 * （取得と締めを同時に走らせない。締めの 040 の読み直しが取得を無効にしてローディングが残る経路を断つ。CMP-260909-2152 r21 P3）
 */
const canExecuteMonthlyClose = computed(() =>
  selectedClosePeriod.value !== null && !selectedPeriodNotEnded.value && !boundaryReloadFailed.value
  && !loadingOlderClosePeriods.value,
)

async function load() {
  // 入口ガードの判定が通るまで API を呼ばない。
  if (!ready.value) return
  const generation = ++loadGeneration
  const orgId = organizationId.value
  if (!orgId) {
    allocations.value = []
    loading.value = false
    return
  }
  const isCurrent = () => generation === loadGeneration && orgId === organizationId.value
  loading.value = true
  loadFailed.value = false
  loadError.value = null
  try {
    // ページサイズ大きめで一括取得（ダッシュボード用途）
    const res = await api.listAllocations(orgId, 0, 100)
    if (!isCurrent()) return
    allocations.value = res.items
  }
  catch (error) {
    if (!isCurrent()) return
    allocations.value = []
    loadError.value = error
    loadFailed.value = true
    notification.error(t('shiftBudget.dashboard.loadError'))
  }
  finally {
    if (isCurrent()) loading.value = false
  }
}

function consumptionRate(a: AllocationResponse): number {
  const allocated = a.allocated_amount ?? 0
  const consumed = a.consumed_amount ?? 0
  if (allocated === 0) return 0
  return consumed / allocated
}

function statusOf(a: AllocationResponse): ConsumptionStatus {
  const r = consumptionRate(a)
  if (r >= 1.2) return 'SEVERE_EXCEEDED'
  if (r >= 1.0) return 'EXCEEDED'
  if (r >= 0.8) return 'WARN'
  return 'OK'
}

const summary = computed(() => {
  const counts: Record<ConsumptionStatus, number> = {
    OK: 0,
    WARN: 0,
    EXCEEDED: 0,
    SEVERE_EXCEEDED: 0,
  }
  for (const a of allocations.value) {
    counts[statusOf(a)] += 1
  }
  return counts
})

/** 締めダイアログと期間一覧・選択を破棄する（組織切替時）。進行中の期間取得の応答も反映させない。 */
function resetMonthlyClose() {
  closePeriodsGeneration++
  monthlyCloseVisible.value = false
  monthlyCloseForm.value = { periodKey: null }
  notEndedRejectedKey.value = null
  boundaryChangedKey.value = null
  boundaryReloadFailed.value = false
  closePeriods.value = []
  closePeriodsOrganizationId.value = null
  closePeriodsFrom.value = null
  loadingOlderClosePeriods.value = false
  monthlyCloseExecuting.value = false
}

async function openMonthlyClose() {
  const orgId = organizationId.value
  if (!orgId) return
  monthlyCloseForm.value = { periodKey: null }
  notEndedRejectedKey.value = null
  boundaryChangedKey.value = null
  boundaryReloadFailed.value = false
  closePeriods.value = []
  closePeriodsOrganizationId.value = null
  closePeriodsFrom.value = null
  loadingOlderClosePeriods.value = false
  monthlyCloseVisible.value = true
  await fetchClosePeriods(orgId, null)
}

/** 期間キー（YYYY-MM）を months か月ずらす */
function shiftPeriodKey(key: string, months: number): string {
  return dayjs(`${key}-01`).add(months, 'month').format('YYYY-MM')
}

/** 期間一覧を期間キーで重複を除いて古い順に並べる（後から取得した方を正とする） */
function mergeClosePeriods(...lists: ClosePeriodResponse[][]): ClosePeriodResponse[] {
  const byKey = new Map<string, ClosePeriodResponse>()
  for (const list of lists) {
    for (const p of list) byKey.set(p.period_key, p)
  }
  return [...byKey.values()].sort((a, b) => a.period_key.localeCompare(b.period_key))
}

/** 期間キー [from, to] の期間一覧を、API の上限（36 か月）を超えないよう分けて取得する */
async function listClosePeriodsInRange(orgId: number, from: string, to: string): Promise<ClosePeriodResponse[]> {
  const requests: Promise<{ items: ClosePeriodResponse[] }>[] = []
  for (let start = from; start <= to; start = shiftPeriodKey(start, CLOSE_PERIOD_MAX_MONTHS_PER_REQUEST)) {
    const end = shiftPeriodKey(start, CLOSE_PERIOD_MAX_MONTHS_PER_REQUEST - 1)
    requests.push(api.listClosePeriods(orgId, start, end < to ? end : to))
  }
  const results = await Promise.all(requests)
  return mergeClosePeriods(...results.map(r => r.items))
}

/**
 * 期間一覧を取得してダイアログへ反映する。keepKey を渡すとその期間キーの選択を保ち（境界の変更後の読み直し）、
 * 無ければ終了済みの最新期間を既定にする。取得元組織とリクエスト世代が現在と一致する応答だけを反映する。
 */
async function fetchClosePeriods(orgId: NonNullable<typeof organizationId.value>, keepKey: string | null): Promise<'ok' | 'failed' | 'stale'> {
  const generation = ++closePeriodsGeneration
  // 世代を進めると進行中の前の期間の取得は反映されなくなる（その finally もローディングを外さない）ので、ここで外す（r21 P3）
  loadingOlderClosePeriods.value = false
  const isCurrent = () => generation === closePeriodsGeneration && orgId === organizationId.value
  const today = dayjs().tz(userTimezone.value)
  // 読み直し（keepKey あり）は、前の期間を遡って表示していればその範囲ごと取り直す（選んだ古い期間を一覧から落とさない）
  const defaultFrom = today.subtract(CLOSE_PERIOD_LOOKBACK_MONTHS, 'month').format('YYYY-MM')
  const shownFrom = closePeriodsOrganizationId.value === orgId ? closePeriodsFrom.value : null
  const from = keepKey !== null && shownFrom !== null && shownFrom < defaultFrom ? shownFrom : defaultFrom
  try {
    const items = await listClosePeriodsInRange(orgId, from, today.add(1, 'month').format('YYYY-MM'))
    if (!isCurrent()) return 'stale'
    closePeriods.value = items
    closePeriodsOrganizationId.value = orgId
    closePeriodsFrom.value = from
    const kept = keepKey === null ? undefined : closePeriods.value.find(p => p.period_key === keepKey)
    // 既定は終了済みの最新期間
    const latestEnded = [...closePeriods.value].reverse().find(isEnded)
    monthlyCloseForm.value = { periodKey: kept?.period_key ?? latestEnded?.period_key ?? null }
    return 'ok'
  }
  catch {
    if (!isCurrent()) return 'stale'
    notification.error(t('shiftBudget.monthlyClose.periodLoadError'))
    return 'failed'
  }
}

/**
 * 表示中より前の 12 か月の期間を取得して一覧に足す（CMP-260909-2152 r20 P2）。選択中の期間は保つ。
 * 取得元組織とリクエスト世代が現在と一致する応答だけを反映する（組織切替・読み直しの後着で一覧を上書きしない）。
 */
async function loadOlderClosePeriods() {
  const orgId = organizationId.value
  const shownFrom = closePeriodsFrom.value
  // 取得中の重ね押しはしない（一覧の範囲がずれる）。読み直しが取得を無効にしたときは fetchClosePeriods がローディングを外す
  if (!orgId || shownFrom === null || closePeriodsOrganizationId.value !== orgId || loadingOlderClosePeriods.value) return
  const generation = ++closePeriodsGeneration
  const isCurrent = () => generation === closePeriodsGeneration && orgId === organizationId.value
  const olderFrom = shiftPeriodKey(shownFrom, -CLOSE_PERIOD_LOOKBACK_MONTHS)
  loadingOlderClosePeriods.value = true
  try {
    const items = await listClosePeriodsInRange(orgId, olderFrom, shiftPeriodKey(shownFrom, -1))
    if (!isCurrent()) return
    closePeriods.value = mergeClosePeriods(items, closePeriods.value)
    closePeriodsFrom.value = olderFrom
  }
  catch {
    if (!isCurrent()) return
    notification.error(t('shiftBudget.monthlyClose.periodLoadError'))
  }
  finally {
    if (isCurrent()) loadingOlderClosePeriods.value = false
  }
}

async function executeMonthlyClose() {
  const orgId = organizationId.value
  if (!orgId) return
  const period = selectedClosePeriod.value
  // 形式不正・未終了・BE が 409 で拒否済みの期間は送らない（ボタン無効化をすり抜けた場合の防御）
  if (!period || !canExecuteMonthlyClose.value) return
  // ダイアログが表示している期間の取得元組織と現在の組織が違えば締めない（旧組織の期間で新組織を締める事故を防ぐ）
  if (closePeriodsOrganizationId.value !== orgId) {
    notification.error(t('shiftBudget.monthlyClose.organizationMismatch'))
    resetMonthlyClose()
    return
  }
  const yearMonth = period.period_key
  const generation = scopeGeneration
  const isCurrentScope = () => generation === scopeGeneration && orgId === organizationId.value
  monthlyCloseExecuting.value = true
  try {
    // 確認ダイアログが表示している境界を送る。BE は締め日変更と直列化する期間の確定でこれと照合し、
    // 食い違えば何も書き込まずに 409 SHIFT_BUDGET_040 を返す（CMP-260909-2152 r18 P2-2）
    const request: MonthlyCloseRequest = {
      organization_id: orgId,
      year_month: yearMonth,
      expected_period_start: period.period_start,
      expected_period_end: period.period_end,
    }
    const res = await api.executeMonthlyClose(request)
    // 締めの結果は送信時の組織について知らせる（組織を切り替えていても結果は通知する）。
    // ダイアログの開閉と再読込は送信時の組織の画面のときだけ行う。
    // 段取り役は Post 失敗・ABORTED を HTTP 200 の failed_allocations に集計する（CMP-260909-2152 Codex 検分3 P2-1）。
    // 失敗が1件でもあれば未締めの割当が残るので、成功・締め済みとは区別して通知する。
    if (res.failed_allocations > 0 && res.closed_allocations === 0) {
      // 全件失敗: 何も締まっていない。ダイアログを閉じずに再実行できるようにする
      notification.error(t('shiftBudget.monthlyClose.allFailed', {
        period: periodLabel(period),
        failed: res.failed_allocations,
      }))
      return
    }
    if (res.failed_allocations > 0) {
      notification.warn(t('shiftBudget.monthlyClose.partiallyFailed', {
        period: periodLabel(period),
        closed: res.closed_allocations,
        failed: res.failed_allocations,
      }))
    }
    else if (res.already_closed_allocations > 0 && res.closed_allocations === 0) {
      notification.info(t('shiftBudget.monthlyClose.alreadyClosed'))
    }
    else {
      notification.success(
        t('shiftBudget.monthlyClose.success', {
          period: periodLabel(period),
          count: res.closed_consumptions,
        }),
      )
    }
    if (!isCurrentScope()) return
    boundaryChangedKey.value = null
    monthlyCloseVisible.value = false
    await load()
  }
  catch (error) {
    const code = parseApiError(error).code
    if (code === 'SHIFT_BUDGET_040') {
      // 確認後に締め期間の境界が変わった（何も締めていない）。期間を読み直し、新しい境界でもう一度確認してもらう
      notification.warn(t('shiftBudget.monthlyClose.boundaryChanged'))
      if (isCurrentScope()) {
        boundaryChangedKey.value = yearMonth
        // 読み直しに失敗したら古い期間のまま再送させない（実行を無効にして再読込を案内する）
        boundaryReloadFailed.value = (await fetchClosePeriods(orgId, yearMonth)) === 'failed'
      }
    }
    else if (code === 'SHIFT_BUDGET_032') {
      // 期間が未終了（BE の業務日で判定）。ダイアログを閉じずに理由を出し、同じ期間を再送させない
      if (isCurrentScope()) notEndedRejectedKey.value = yearMonth
      notification.error(t('shiftBudget.monthlyClose.notEnded', { period: periodLabel(period) }))
    }
    else {
      notification.error(t('shiftBudget.monthlyClose.error'))
    }
  }
  finally {
    // 組織を切り替えた後は切替時に解除済み。新組織の実行中フラグを旧組織の応答で外さない
    if (isCurrentScope()) monthlyCloseExecuting.value = false
  }
}

watch(organizationId, () => {
  // 旧組織の締めダイアログ（期間一覧・選択・期間表示）を破棄してから新組織を取得する
  scopeGeneration++
  summaryAllocation.value = null
  resetMonthlyClose()
  load()
})
watch([canViewBudget, canManageBudget], () => {
  // 権限が変わった後は、以前の権限で読み込んだ明細を表示し続けない。
  summaryAllocation.value = null
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready" class="mx-auto max-w-7xl">
    <!-- 見出し横の操作は PageHeader の actions に置く（狭い幅では max-md:flex-wrap で折り返す） -->
    <PageHeader :title="t('shiftBudget.dashboard.title')" class="mb-4">
      <template v-if="organizationId && canManageBudget" #actions>
        <NuxtLink to="/admin/shift-budget/settings" class="shrink-0" data-testid="closing-settings-link">
          <Button
            :label="t('shiftBudget.dashboard.viewClosingSettings')"
            icon="pi pi-cog"
            severity="secondary"
            text
            as="span"
            class="whitespace-nowrap"
          />
        </NuxtLink>
        <Button
          :label="t('shiftBudget.monthlyClose.button')"
          icon="pi pi-calendar-times"
          severity="secondary"
          class="whitespace-nowrap"
          @click="openMonthlyClose"
        />
      </template>
    </PageHeader>
    <p class="mb-6 text-sm text-surface-500">{{ t('shiftBudget.dashboard.subtitle') }}</p>

    <Message v-if="!organizationId" severity="warn" :closable="false" class="mb-4">
      {{ t('shiftBudget.scope.selectOrganization') }}
    </Message>

    <PageLoading v-else-if="loading" />

    <DashboardErrorState
      v-else-if="loadFailed"
      :error="loadError"
      testid="shift-budget-dashboard-error-state"
      @retry="load"
    />

    <template v-else>
      <!-- KPI 4 カラムグリッド (PC), 2 カラム (タブレット), 1 カラム (モバイル) -->
      <div class="mb-6 grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-4">
        <Card>
          <template #content>
            <div class="flex items-center justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ t('shiftBudget.dashboard.kpi.ok') }}</p>
                <p class="text-3xl font-bold text-green-500">{{ summary.OK }}</p>
              </div>
              <i class="pi pi-check-circle text-3xl text-green-500" />
            </div>
          </template>
        </Card>
        <Card>
          <template #content>
            <div class="flex items-center justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ t('shiftBudget.dashboard.kpi.warn') }}</p>
                <p class="text-3xl font-bold text-yellow-500">{{ summary.WARN }}</p>
              </div>
              <i class="pi pi-exclamation-triangle text-3xl text-yellow-500" />
            </div>
          </template>
        </Card>
        <Card>
          <template #content>
            <div class="flex items-center justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ t('shiftBudget.dashboard.kpi.exceeded') }}</p>
                <p class="text-3xl font-bold text-orange-500">{{ summary.EXCEEDED }}</p>
              </div>
              <i class="pi pi-times-circle text-3xl text-orange-500" />
            </div>
          </template>
        </Card>
        <Card>
          <template #content>
            <div class="flex items-center justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ t('shiftBudget.dashboard.kpi.severeExceeded') }}</p>
                <p class="text-3xl font-bold text-red-600">{{ summary.SEVERE_EXCEEDED }}</p>
              </div>
              <i class="pi pi-ban text-3xl text-red-600" />
            </div>
          </template>
        </Card>
      </div>

      <!-- 全 allocation 一覧 (簡易) -->
      <Card class="mb-6">
        <template #title>
          <span class="text-lg">{{ t('shiftBudget.allocation.list') }}</span>
        </template>
        <template #content>
          <DataTable :value="allocations" striped-rows data-key="id" :rows="10" paginator>
            <template #empty>
              <div class="py-4 text-center text-surface-500">{{ t('shiftBudget.allocation.empty') }}</div>
            </template>
            <Column field="id" :header="t('shiftBudget.allocation.id')" style="width: 80px" />
            <Column :header="t('shiftBudget.allocation.period')" style="width: 220px">
              <template #body="{ data }: { data: AllocationResponse }">
                <span class="text-sm">{{ data.period_start }} 〜 {{ data.period_end }}</span>
              </template>
            </Column>
            <Column :header="t('shiftBudget.allocation.amount')">
              <template #body="{ data }: { data: AllocationResponse }">
                <span>{{ data.allocated_amount?.toLocaleString() ?? '-' }} {{ data.currency }}</span>
              </template>
            </Column>
            <Column :header="t('shiftBudget.allocation.consumed')">
              <template #body="{ data }: { data: AllocationResponse }">
                <span>{{ data.consumed_amount?.toLocaleString() ?? '0' }} {{ data.currency }}</span>
              </template>
            </Column>
            <Column :header="t('shiftBudget.allocation.rate')" style="width: 200px">
              <template #body="{ data }: { data: AllocationResponse }">
                <ConsumptionRateBadge :rate="consumptionRate(data)" />
              </template>
            </Column>
            <!-- 列幅の下限を持たせる。mobile の共通 CSS では自動幅の表でボタン文言が
                 1 文字ずつ折り返すため（CMP-260910-1559 アリシゼーション、390/360px） -->
            <Column v-if="canViewBudget" :header="t('shiftBudget.allocation.actions')" style="min-width: 8rem">
              <template #body="{ data }: { data: AllocationResponse }">
                <Button
                  :label="t('shiftBudget.consumption.openSummary')"
                  :data-testid="`consumption-summary-open-${data.id}`"
                  severity="secondary"
                  class="min-h-11 min-w-11"
                  @click="summaryAllocation = data"
                />
              </template>
            </Column>
          </DataTable>
        </template>
      </Card>

      <!-- 関連画面リンク -->
      <div class="grid grid-cols-1 gap-4 md:grid-cols-3">
        <NuxtLink to="/admin/shift-budget/allocations" class="block">
          <Card class="cursor-pointer transition-all hover:shadow-lg">
            <template #content>
              <div class="flex items-center gap-3">
                <i class="pi pi-list text-2xl text-blue-500" />
                <span class="font-medium">{{ t('shiftBudget.dashboard.viewAllocations') }}</span>
              </div>
            </template>
          </Card>
        </NuxtLink>
        <NuxtLink to="/admin/shift-budget/alerts" class="block">
          <Card class="cursor-pointer transition-all hover:shadow-lg">
            <template #content>
              <div class="flex items-center gap-3">
                <i class="pi pi-bell text-2xl text-yellow-500" />
                <span class="font-medium">{{ t('shiftBudget.dashboard.viewAlerts') }}</span>
              </div>
            </template>
          </Card>
        </NuxtLink>
        <NuxtLink to="/admin/shift-budget/failed-events" class="block">
          <Card class="cursor-pointer transition-all hover:shadow-lg">
            <template #content>
              <div class="flex items-center gap-3">
                <i class="pi pi-exclamation-circle text-2xl text-red-500" />
                <span class="font-medium">{{ t('shiftBudget.dashboard.viewFailedEvents') }}</span>
              </div>
            </template>
          </Card>
        </NuxtLink>
      </div>
    </template>

    <ConsumptionSummaryDialog
      v-if="organizationId && canViewBudget"
      :organization-id="organizationId"
      :allocation="summaryAllocation"
      :show-recorded-rates="canManageBudget"
      @close="summaryAllocation = null"
    />

    <!-- 月次締め実行モーダル -->
    <Dialog
      v-model:visible="monthlyCloseVisible"
      :header="t('shiftBudget.monthlyClose.title')"
      :style="{ width: '500px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.monthlyClose.period') }}</label>
          <Select
            v-model="monthlyCloseForm.periodKey"
            data-testid="monthly-close-period-select"
            :options="closePeriodOptions"
            option-label="label"
            option-value="value"
            option-disabled="disabled"
            :placeholder="t('shiftBudget.closePeriod.select')"
            class="w-full"
          />
          <p class="mt-1 text-xs text-surface-500">{{ t('shiftBudget.monthlyClose.periodHint') }}</p>
          <Button
            :label="t('shiftBudget.monthlyClose.loadOlderPeriods')"
            icon="pi pi-angle-double-left"
            severity="secondary"
            text
            size="small"
            class="mt-1"
            data-testid="monthly-close-load-older"
            :loading="loadingOlderClosePeriods"
            :disabled="closePeriodsFrom === null || monthlyCloseExecuting"
            @click="loadOlderClosePeriods"
          />
        </div>
        <Message
          v-if="periodKeyInvalid"
          severity="error"
          :closable="false"
          data-testid="monthly-close-invalid-format"
        >
          {{ t('shiftBudget.monthlyClose.invalidFormat') }}
        </Message>
        <Message
          v-else-if="boundaryReloadFailed"
          severity="error"
          :closable="false"
          data-testid="monthly-close-reload-failed"
        >
          {{ t('shiftBudget.monthlyClose.reloadFailed') }}
        </Message>
        <Message
          v-else-if="selectedClosePeriod && selectedPeriodNotEnded"
          severity="warn"
          :closable="false"
          data-testid="monthly-close-not-ended"
        >
          {{ t('shiftBudget.monthlyClose.notEnded', { period: periodLabel(selectedClosePeriod) }) }}
        </Message>
        <template v-else-if="selectedClosePeriod">
          <Message
            v-if="boundaryChangedKey === selectedClosePeriod.period_key"
            severity="warn"
            :closable="false"
            data-testid="monthly-close-boundary-changed"
          >
            {{ t('shiftBudget.monthlyClose.boundaryChanged') }}
          </Message>
          <Message severity="info" :closable="false" data-testid="monthly-close-confirm">
            {{ t('shiftBudget.monthlyClose.confirm', { period: periodLabel(selectedClosePeriod) }) }}
          </Message>
          <Message severity="secondary" :closable="false" data-testid="monthly-close-catch-up">
            <p>{{ t('shiftBudget.monthlyClose.catchUp', { period: periodLabel(selectedClosePeriod) }) }}</p>
            <template v-if="catchUpPeriods.length > 0">
              <p class="mt-2">{{ t('shiftBudget.monthlyClose.catchUpCandidates', { period: periodLabel(selectedClosePeriod) }) }}</p>
              <ul class="mt-1 list-disc pl-5">
                <li
                  v-for="p in catchUpPeriods"
                  :key="p.period_key"
                  data-testid="monthly-close-catch-up-period"
                >
                  {{ periodLabel(p) }}
                </li>
              </ul>
            </template>
          </Message>
        </template>
        <Message v-else severity="warn" :closable="false">
          {{ t('shiftBudget.closePeriod.empty') }}
        </Message>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            :disabled="monthlyCloseExecuting"
            @click="monthlyCloseVisible = false"
          />
          <Button
            :label="t('shiftBudget.monthlyClose.execute')"
            :loading="monthlyCloseExecuting"
            :disabled="!canExecuteMonthlyClose"
            @click="executeMonthlyClose"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
