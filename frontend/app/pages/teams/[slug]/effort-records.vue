<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
/**
 * F06.4.1 チームの頑張りの共有履歴（PR-4）。`/teams/{slug}/effort-records`。
 * チーム配下の個別ページ（系統 2）として、最初に useTeamAccessGate でチーム詳細の可否を判定する（F00 §20.5.6）。
 * 存在しない slug・非公開チームの非所属・他テナントはゲートの共通表示（見つかりません）、通信失敗は再試行つきのエラー。
 * BE は数値 teamId しか受け取らないので、ゲートが返したチーム詳細の numericId を使う（親設計 §2.3 / E24）。
 * チーム詳細は見えるが共有履歴の権限が無い（公開チームの非所属）ときは、主取得の 403 を共通の「見つかりません」に寄せる。
 */
import type { EffortSharedRecordResponse, EffortTeamDefinitionCandidate } from '~/composables/useEffortShareApi'
import { toYmd } from '~/utils/activityFields'
import { classifyLoadError } from '~/utils/loadError'
import { createLatestGuard } from '~/utils/latestRequest'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { t, locale } = useI18n()
const shareApi = useEffortShareApi()
const { team, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { handleApiError } = useErrorHandler()
const { success } = useNotification()
const confirm = useConfirm()
const { markIfDenied } = useScopeNotFound()
// 管理者非表示の出し分けは対象チームの ADMIN/DEPUTY_ADMIN 割当で判定する（SYSTEM_ADMIN 兼任の一般メンバーには出さない。BE の scopeAdminOrDeputy と同じ）。
const { canManageScope, loadPermissions } = useRoleAccess('team', teamSlug)

/** ゲートを通ったチームの数値 ID（BE の teamId）。判定中・拒否中は null。 */
const teamId = computed<number | null>(() => (gateState.value === 'ok' ? (team.value?.numericId ?? null) : null))

const records = ref<EffortSharedRecordResponse[]>([])
const loading = ref(false)
const loadError = ref<unknown>(null)
const nextCursor = ref<string | null>(null)
const definitions = ref<EffortTeamDefinitionCandidate[]>([])

const personId = ref<number | null>(null)
const definitionUuid = ref<string | null>(null)
const from = ref<Date | null>(null)
const to = ref<Date | null>(null)
const rangeError = ref('')
/** 取得済みの投稿者（人の絞り込み候補。メンバー一覧 API には依存しない）。 */
const authors = ref<Map<number, string>>(new Map())

const hasFilter = computed(() => personId.value !== null || definitionUuid.value !== null || (from.value !== null && to.value !== null))
const personOptions = computed(() => [
  { value: null as number | null, label: t('effort.filter.allPeople') },
  ...[...authors.value].map(([id, name]) => ({ value: id as number | null, label: name })),
])
const definitionOptions = computed(() => [
  { value: null as string | null, label: t('effort.filter.allTemplates') },
  ...definitions.value.map((d) => ({
    value: (d.definitionUuid ?? null) as string | null,
    label: (d.templateName ?? '') + (d.isRetired ? t('effort.filter.retired') : ''),
  })),
])

// 本文の取得はゲートが ok になったとき（再判定で ok に戻ったときも）だけ行う。
onGateOk(async () => {
  void loadPermissions()
  if (teamId.value === null) return
  await Promise.all([loadRecords(true), loadDefinitions()])
})

async function loadDefinitions() {
  if (teamId.value === null) return
  try {
    definitions.value = (await shareApi.listTeamDefinitions(teamId.value)).data ?? []
  } catch (e) {
    handleApiError(e)
  }
}

/** 絞り込み条件の変更・追加読み込みのたびに世代を進め、最新の要求の応答だけを一覧・カーソル・エラーへ反映する。 */
const recordsGuard = createLatestGuard()

async function loadRecords(reset: boolean) {
  if (teamId.value === null) return
  const isLatest = recordsGuard.next()
  // 条件を変えた時点で前の条件のカーソルを捨てる（カーソルは条件に束縛される。次ページは新条件の取得成功後に出す）。
  if (reset) nextCursor.value = null
  rangeError.value = ''
  if ((from.value === null) !== (to.value === null)) {
    rangeError.value = t('effort.period.invalidMissing')
    loading.value = false
    return
  }
  if (from.value && to.value && to.value < from.value) {
    rangeError.value = t('effort.period.invalidOrder')
    loading.value = false
    return
  }
  loading.value = true
  loadError.value = null
  try {
    const page = await shareApi.listTeamRecords(teamId.value, {
      userId: personId.value ?? undefined,
      dateFrom: from.value && to.value ? toYmd(from.value) : undefined,
      dateTo: from.value && to.value ? toYmd(to.value) : undefined,
      definitionUuid: definitionUuid.value ?? undefined,
      cursor: reset ? undefined : (nextCursor.value ?? undefined),
      limit: 20,
    })
    if (!isLatest()) return
    const incoming = page.data ?? []
    const merged = reset ? [] : [...records.value]
    for (const r of incoming) {
      const i = merged.findIndex((x) => x.id === r.id)
      if (i >= 0) merged.splice(i, 1, r)
      else merged.push(r)
      // 匿名の共有（退会・purge 後。userId なし）は人の候補に入れない（選んでも絞り込めない。一覧には出す）。
      if (typeof r.author?.userId === 'number' && !authors.value.has(r.author.userId)) {
        authors.value.set(r.author.userId, r.author.displayName ?? '')
      }
    }
    records.value = merged
    nextCursor.value = page.meta?.hasNext ? (page.meta.nextCursor ?? null) : null
  } catch (e) {
    if (!isLatest()) return
    // ページを成立させる主取得の 403/404 は、権限・存在を示唆しない共通の「見つかりません」にする（FE 規約 §12）。
    if (markIfDenied(e)) return
    loadError.value = e
  } finally {
    if (isLatest()) loading.value = false
  }
}

function applyFilter() { void loadRecords(true) }

// ---- 詳細
const detailOpen = ref(false)
const detail = ref<EffortSharedRecordResponse | null>(null)
const detailLoading = ref(false)
const detailNotFound = ref(false)
const detailError = ref<unknown>(null)

/** 詳細の要求の世代。最後に開いた記録の応答だけがデータ・エラー・読み込み中を更新する。 */
const detailGuard = createLatestGuard()

async function openDetail(r: EffortSharedRecordResponse) {
  if (teamId.value === null || !r.id) return
  const isLatest = detailGuard.next()
  detailOpen.value = true
  detail.value = null
  detailNotFound.value = false
  detailError.value = null
  detailLoading.value = true
  try {
    const data = (await shareApi.getTeamRecord(teamId.value, r.id)).data
    if (isLatest()) detail.value = data
  } catch (e) {
    if (!isLatest()) return
    // 取消・非表示・脱退で見えなくなった共有は、404 を画面内の「見つかりません」で示す。
    if (classifyLoadError(e) === 'notFoundOrForbidden') detailNotFound.value = true
    else detailError.value = e
  } finally {
    if (isLatest()) detailLoading.value = false
  }
}

// ---- 管理者による非表示
function askModerate(r: EffortSharedRecordResponse) {
  confirm.require({
    header: t('effort.moderate.confirm.header'),
    message: t('effort.moderate.confirm.message'),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('effort.moderate.confirm.accept'),
    rejectLabel: t('effort.moderate.confirm.reject'),
    acceptClass: 'p-button-danger',
    accept: () => moderate(r),
  })
}

/**
 * 非表示の Idempotency-Key（チーム・共有ID・バージョン単位）。応答が失われた再送で同じキーを使い、
 * 保存済みの成功結果を受け取る（API 契約 §4.1）。成功を確認したら破棄する。
 */
const moderateKeys = new Map<string, string>()

async function moderate(r: EffortSharedRecordResponse) {
  if (teamId.value === null || !r.id) return
  const target = `${teamId.value}:${r.id}:${r.version ?? 0}`
  let key = moderateKeys.get(target)
  if (!key) {
    key = crypto.randomUUID()
    moderateKeys.set(target, key)
  }
  try {
    await shareApi.moderate(teamId.value, r.id, r.version ?? 0, key)
    moderateKeys.delete(target)
    records.value = records.value.filter((x) => x.id !== r.id)
    // 非表示前に始まった一覧取得の応答でカードを復活させないよう、世代を進めて現在の条件で取り直す。
    void loadRecords(true)
    if (detail.value?.id === r.id) detailOpen.value = false
    success(t('effort.moderate.done'))
  } catch (e) {
    handleApiError(e)
  }
}

</script>

<template>
  <div class="mx-auto max-w-3xl">
    <PageHeader v-if="gateState !== 'notFound'" :title="t('effort.teamHistory.title')" :subtitle="t('effort.teamHistory.subtitle')" :back-to="`/teams/${teamSlug}/activities`" />

    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <PageLoading v-else-if="gateState === 'loading'" size="40px" />
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" :message="t('effort.teamHistory.error')" testid="effort-team-resolve-error" @retry="reloadGate" />
    <!-- ゲートは通ったがチーム詳細に数値 ID が無い（API 契約違反）。空白にせず再試行を出す。 -->
    <DashboardErrorState v-else-if="teamId === null" :message="t('effort.teamHistory.error')" testid="effort-team-resolve-error" @retry="reloadGate" />

    <template v-else>
      <SectionCard class="mb-4">
        <div class="grid grid-cols-1 gap-3 sm:grid-cols-2" data-testid="effort-team-filters">
          <div>
            <label for="effort-filter-person" class="mb-1 inline-flex min-h-11 items-center text-sm font-medium">{{ t('effort.filter.person') }}</label>
            <Select v-model="personId" input-id="effort-filter-person" :options="personOptions" option-label="label" option-value="value" class="min-h-11 w-full" data-testid="effort-filter-person" @update:model-value="applyFilter" />
          </div>
          <div>
            <label for="effort-filter-template" class="mb-1 inline-flex min-h-11 items-center text-sm font-medium">{{ t('effort.filter.template') }}</label>
            <Select v-model="definitionUuid" input-id="effort-filter-template" :options="definitionOptions" option-label="label" option-value="value" class="min-h-11 w-full" data-testid="effort-filter-template" @update:model-value="applyFilter" />
          </div>
          <div>
            <label for="effort-filter-from" class="mb-1 inline-flex min-h-11 items-center text-sm font-medium">{{ t('effort.filter.from') }}</label>
            <DatePicker v-model="from" input-id="effort-filter-from" input-class="min-h-11 text-base" class="w-full" date-format="yy/mm/dd" show-icon show-button-bar @update:model-value="applyFilter" />
          </div>
          <div>
            <label for="effort-filter-to" class="mb-1 inline-flex min-h-11 items-center text-sm font-medium">{{ t('effort.filter.to') }}</label>
            <DatePicker v-model="to" input-id="effort-filter-to" input-class="min-h-11 text-base" class="w-full" date-format="yy/mm/dd" show-icon show-button-bar @update:model-value="applyFilter" />
          </div>
          <p v-if="rangeError" class="text-sm text-red-600 sm:col-span-2" role="alert" data-testid="effort-team-range-error">{{ rangeError }}</p>
        </div>
      </SectionCard>

      <SectionCard>
        <PageLoading v-if="loading && records.length === 0" size="32px" />
        <DashboardErrorState v-else-if="loadError" :error="loadError" :message="t('effort.teamHistory.error')" testid="effort-team-load-error" @retry="loadRecords(true)" />
        <!-- 走査上限で空ページ＋続きのカーソルが返ることがある（API 契約 §6）。続きがあるうちは「該当なし」と言わない -->
        <p v-else-if="records.length === 0 && nextCursor" class="text-sm text-surface-500" data-testid="effort-team-continue">{{ t('effort.teamHistory.continueHint') }}</p>
        <DashboardEmptyState v-else-if="records.length === 0" icon="pi-chart-line" :message="hasFilter ? t('effort.teamHistory.emptyFiltered') : t('effort.teamHistory.empty')" />
        <ul v-else class="flex flex-col gap-3" data-testid="effort-team-list">
          <li v-for="r in records" :key="r.id" class="rounded-lg border border-surface-200 p-3 dark:border-surface-700" :data-testid="`effort-team-card-${r.id}`">
            <div class="mb-1 flex flex-wrap items-baseline justify-between gap-2">
              <span class="text-sm font-semibold">{{ r.author?.displayName }}</span>
              <span class="text-xs text-surface-500">{{ formatNumericLocalDate(r.recordedOn, locale) }} / {{ r.templateName }}</span>
            </div>
            <dl class="grid grid-cols-1 gap-x-4 gap-y-1 sm:grid-cols-2">
              <template v-for="f in r.fields ?? []" :key="f.fieldKey">
                <dt class="text-xs text-surface-500">{{ f.label }}</dt>
                <dd class="break-words text-sm">{{ f.displayValue ?? f.value ?? '' }}</dd>
              </template>
            </dl>
            <!-- 反応・コメント・返信・引用・再投稿の操作列は置かない（努力由来は interactions がすべて false） -->
            <div class="mt-2 flex flex-wrap gap-2">
              <Button :label="t('effort.teamHistory.detail')" size="small" severity="secondary" outlined class="min-h-11" :data-testid="`effort-team-detail-${r.id}`" @click="openDetail(r)" />
              <Button v-if="canManageScope" :label="t('effort.moderate.action')" size="small" severity="danger" outlined class="min-h-11" :data-testid="`effort-team-moderate-${r.id}`" @click="askModerate(r)" />
            </div>
          </li>
        </ul>
        <div v-if="nextCursor" class="mt-3">
          <Button :label="t('effort.teamHistory.more')" :loading="loading" severity="secondary" outlined class="min-h-11" data-testid="effort-team-more" @click="loadRecords(false)" />
        </div>
      </SectionCard>

      <Dialog v-model:visible="detailOpen" modal :header="t('effort.teamHistory.detail')" style="width: 600px; max-width: 95vw">
        <PageLoading v-if="detailLoading" size="32px" />
        <p v-else-if="detailNotFound" class="text-sm" role="alert" data-testid="effort-team-detail-notfound">{{ t('effort.teamHistory.notFound') }}</p>
        <p v-else-if="detailError" class="text-sm text-red-600" role="alert">{{ t('effort.teamHistory.error') }}</p>
        <div v-else-if="detail" data-testid="effort-team-detail">
          <div class="mb-2 text-sm font-semibold">{{ detail.author?.displayName }} <span class="font-normal text-surface-500">{{ formatNumericLocalDate(detail.recordedOn, locale) }} / {{ detail.templateName }}</span></div>
          <dl class="grid grid-cols-1 gap-x-4 gap-y-1 sm:grid-cols-2">
            <template v-for="f in detail.fields ?? []" :key="f.fieldKey">
              <dt class="text-xs text-surface-500">{{ f.label }}</dt>
              <dd class="break-words text-sm">{{ f.displayValue ?? f.value ?? '' }}</dd>
            </template>
          </dl>
        </div>
      </Dialog>
    </template>
  </div>
</template>
