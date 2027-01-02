<script setup lang="ts">
import type { PublicOrganizationResponse } from '~/types/public'
import type {
  PublicDivision,
  PublicMatchday,
  PublicMatrix,
  PublicStanding,
  PublicTournament,
} from '~/types/tournament'
import { buildMatrixGrid } from '~/utils/tournamentStandings'
import {
  bracketRoundsFromPublic,
  calendarPeriodText,
  EMPTY_MARK,
  hasLinkedFixtures,
  matchdayViewsFromPublic,
  matrixSourceFromPublic,
  publicTournamentFatalStatus,
  standingRowsFromPublic,
} from '~/utils/tournamentView'

/**
 * F08.7 公開大会詳細 /public/organizations/{slug}/tournaments/{tId}（未ログインで読める SSR ページ。CMP-261216-1827）。
 *
 * slug → 公開組織 API で数値の組織 ID → 大会・部門一覧 → 選択中の部門の順位表・節ごとの結果（・マトリクス）。
 * 初期表示で呼ぶのは部門一覧と選択中の部門の分だけ（部門数に比例しない。未認証の集計区分 1 分 20 回に当たらない。AC-26）。
 * 他の部門はタブを押したときに取り、取れた部門は覚えておいて取り直さない。
 * トーナメント表は選択中の部門の節ごとの結果（勝者の行き先 nextMatchId を含む）から組む（tournamentView.ts）。
 *
 * 失敗の扱い: 404（非公開・別組織・存在しない ID。BE は一律 404）と 429 はページ全体の HTTP ステータスにし、
 * 5xx・通信失敗は 404 にせず再試行ボタン付きのエラーを出す。部門の取得失敗はその部門の中だけに出す（AC-20/21）。
 * 先行リリースの範囲外（閉鎖表）。閉鎖状態が開と分かるまで大会 API を呼ばない（AC-23）。
 *
 * 設計書: docs/features/F08.7_tournament_league.md「公開ページ」
 */
definePageMeta({
  layout: 'public',
})

interface DivisionBundle {
  standings: PublicStanding[]
  matchdays: PublicMatchday[]
  matrix: PublicMatrix | null
}

interface DivisionState {
  pending: boolean
  error: unknown
  bundle: DivisionBundle | null
}

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
const { formatCalendarDay, formatCalendarDayRange, formatDate } = useDatetime()
const { fetchPublicOrganization } = usePublicApi()
const {
  getPublicTournament,
  getPublicDivisions,
  getPublicStandings,
  getPublicMatchdays,
  getPublicMatrix,
} = useTournamentBase()
const extendedOpen = useExtendedScopeOpen()

const rawSlug = Array.isArray(route.params.slug) ? route.params.slug[0] : route.params.slug
const orgSlug = String(rawSlug ?? '')
const rawTId = Array.isArray(route.params.tId) ? route.params.tId[0] : route.params.tId
const tId = /^\d+$/.test(String(rawTId ?? '')) ? Number(rawTId) : Number.NaN

function fatalError(status: 404 | 429) {
  return createError({
    statusCode: status,
    statusMessage: status === 429 ? t('public.error.rateLimit') : t('public.error.notFound'),
    fatal: true,
  })
}

function fatal(status: 404 | 429): never {
  throw fatalError(status)
}

// 予約語 slug・数値でない大会 ID は API を呼ばずに 404（公開組織ページと同じ作法）。
if (!orgSlug || isReservedSlug(orgSlug) || !Number.isSafeInteger(tId)) fatal(404)

// ===== 組織 → 大会・部門一覧 =====

const { data: organization, error: orgError, refresh: refreshOrg } = await useAsyncData<PublicOrganizationResponse | null>(
  `public-org-${orgSlug}-tournament-${tId}-org`,
  () => (extendedOpen.value ? fetchPublicOrganization(orgSlug) : Promise.resolve(null)),
  { watch: [extendedOpen] },
)
const orgFatal = publicTournamentFatalStatus(orgError.value)
if (orgFatal) fatal(orgFatal)

interface Core {
  tournament: PublicTournament
  divisions: PublicDivision[]
}

const { data: core, error: coreError, refresh: refreshCore } = await useAsyncData<Core | null>(
  `public-org-${orgSlug}-tournament-${tId}`,
  async () => {
    const orgId = organization.value?.id
    if (orgId == null) return null
    const [tRes, dRes] = await Promise.all([getPublicTournament(orgId, tId), getPublicDivisions(orgId, tId)])
    return { tournament: tRes.data ?? {}, divisions: dRes.data ?? [] }
  },
  { watch: [organization] },
)
const coreFatal = publicTournamentFatalStatus(coreError.value)
if (coreFatal) fatal(coreFatal)

// SSR の後（閉鎖状態が開と分かってからの取得・再試行）に 404・429 が返ったときも、再試行の表示にせずエラーページにする。
watch([orgError, coreError], (errors) => {
  const status = errors.map(publicTournamentFatalStatus).find(s => s != null)
  if (status) showError(fatalError(status))
})

/** 404・429 以外の失敗（5xx・通信失敗）。404 にせず再試行ボタン付きのエラーを出す（AC-20）。 */
const loadError = computed(() => [orgError.value, coreError.value].find(e => e && !publicTournamentFatalStatus(e)) ?? null)

async function retryCore() {
  if (!organization.value) await refreshOrg()
  else await refreshCore()
}

const tournament = computed(() => core.value?.tournament ?? null)
type ListedDivision = PublicDivision & { id: number }
const divisions = computed((): ListedDivision[] =>
  (core.value?.divisions ?? []).filter((d): d is ListedDivision => d.id != null))

const format = computed(() => tournament.value?.format ?? null)
/**
 * マトリクスを取る形式。KNOCKOUT はトーナメント表だけなので取らない。GROUP_KNOCKOUT は部門の中身を見るまで
 * グループ（マトリクス）か決勝トーナメント（トーナメント表）か分からないので取っておく（1 表示 3 本のまま。AC-26）。
 */
const fetchMatrix = computed(() => format.value === 'LEAGUE' || format.value === 'GROUP_KNOCKOUT')
const hasSets = computed(() => tournament.value?.scoring?.hasSets === true)

// ===== 選択中の部門 =====

function initialDivisionId(): number | null {
  const q = Number(route.query.division)
  const list = divisions.value
  if (Number.isSafeInteger(q) && list.some(d => d.id === q)) return q
  return list[0]?.id ?? null
}

const initialId = initialDivisionId()
const selectedId = ref<number | null>(initialId)

async function fetchDivisionBundle(divId: number): Promise<DivisionBundle> {
  const orgId = organization.value?.id
  if (orgId == null) throw new Error('organization is not resolved')
  const [s, m, x] = await Promise.all([
    getPublicStandings(orgId, tId, divId),
    getPublicMatchdays(orgId, tId, divId),
    fetchMatrix.value ? getPublicMatrix(orgId, tId, divId) : Promise.resolve(null),
  ])
  return { standings: s.data ?? [], matchdays: m.data ?? [], matrix: x?.data ?? null }
}

// 初期の部門は SSR で取る（HTML に順位表・結果を入れる）。失敗はその部門の中に出す（ページは落とさない）。
const { data: initialBundle, error: initialError, refresh: refreshInitial, status: initialStatus } = await useAsyncData<DivisionBundle | null>(
  `public-org-${orgSlug}-tournament-${tId}-division-${initialId ?? 'none'}`,
  () => (initialId != null && organization.value?.id != null ? fetchDivisionBundle(initialId) : Promise.resolve(null)),
)

// 初期以外の部門（タブを押したときに取る）。取れた部門は覚えておく。
const otherStates = ref<Record<number, DivisionState>>({})

async function loadOther(divId: number) {
  otherStates.value[divId] = { pending: true, error: null, bundle: otherStates.value[divId]?.bundle ?? null }
  try {
    const bundle = await fetchDivisionBundle(divId)
    otherStates.value[divId] = { pending: false, error: null, bundle }
  }
  catch (e) {
    otherStates.value[divId] = { pending: false, error: e, bundle: null }
  }
}

const selectedState = computed((): DivisionState | null => {
  const id = selectedId.value
  if (id == null) return null
  if (id === initialId) {
    return { pending: initialStatus.value === 'pending', error: initialError.value ?? null, bundle: initialBundle.value ?? null }
  }
  return otherStates.value[id] ?? { pending: true, error: null, bundle: null }
})

async function selectDivision(value: string | number) {
  const id = Number(value)
  if (!Number.isSafeInteger(id) || id === selectedId.value) return
  selectedId.value = id
  const load = id !== initialId && !otherStates.value[id]?.bundle && !otherStates.value[id]?.pending
    ? loadOther(id)
    : Promise.resolve()
  // 選んだ部門を URL に残す（共有・再読み込みで同じ部門を開く）。履歴は増やさない。
  await Promise.all([load, router.replace({ query: { ...route.query, division: String(id) } })])
}

// SSR で大会が取れなかった（閉鎖状態が未取得だった・再試行で取れた）ときは、部門一覧が揃った時点で最初の部門を取る。
watch(divisions, (list) => {
  if (selectedId.value != null || list.length === 0) return
  const id = initialDivisionId()
  if (id == null) return
  selectedId.value = id
  if (id !== initialId) void loadOther(id)
})

async function retryDivision() {
  const id = selectedId.value
  if (id == null) return
  if (id === initialId) await refreshInitial()
  else await loadOther(id)
}

// ===== 表示モデル =====

const fixtureLabels = computed(() => ({
  tbd: t('match.fixtures.tbd_participant'),
  noOpponent: t('match.fixtures.no_opponent'),
  hiddenTeam: t('tournament.publicPage.hiddenTeam'),
  round: (n: number) => t('match.fixtures.round', { n }),
  // 日時は UTC の瞬間なので、表示のタイムゾーンでの日付で「同じ日」にまとめる
  dayKey: (iso: string) => formatDate(iso),
}))

const bundle = computed(() => selectedState.value?.bundle ?? null)
const standingRows = computed(() => standingRowsFromPublic(bundle.value?.standings ?? [], fixtureLabels.value.hiddenTeam))
const matchdayViews = computed(() => matchdayViewsFromPublic(bundle.value?.matchdays ?? [], fixtureLabels.value))
const matrixGrid = computed(() => buildMatrixGrid(matrixSourceFromPublic(bundle.value?.matrix, fixtureLabels.value.hiddenTeam)))
const bracketRounds = computed(() => bracketRoundsFromPublic(bundle.value?.matchdays ?? [], fixtureLabels.value))

/**
 * 表示の出し分けは部門ごと（F08.7: GROUP_KNOCKOUT はグループと決勝トーナメントを部門で分ける）。
 * LEAGUE はマトリクス、KNOCKOUT はトーナメント表。GROUP_KNOCKOUT は、選択中の部門に勝者の行き先（nextMatchId）で
 * 結ばれた試合があればトーナメント表、無ければ順位表＋マトリクス。節ごとの結果はどの形式でも出す。
 */
const divisionIsBracket = computed(() => format.value === 'KNOCKOUT'
  || (format.value === 'GROUP_KNOCKOUT' && hasLinkedFixtures(bundle.value?.matchdays ?? [])))
const showBracket = divisionIsBracket
const showMatrix = computed(() => fetchMatrix.value && !divisionIsBracket.value)
/** トーナメント表の部門は順位表を使わないので、BE が返したときだけ出す。 */
const showStandings = computed(() => !divisionIsBracket.value || standingRows.value.length > 0)

const periodText = computed(() => calendarPeriodText(tournament.value?.startDate, tournament.value?.endDate, {
  range: formatCalendarDayRange,
  day: formatCalendarDay,
}))

// ===== SEO =====

const orgName = computed(() => organization.value?.name ?? '')
const tournamentName = computed(() => tournament.value?.name ?? '')
const seoTitle = computed(() => t('tournament.publicPage.detailTitle', { name: tournamentName.value, org: orgName.value }))
const seoDescription = computed(() => {
  const own = tournament.value?.description?.trim()
  return own || t('tournament.publicPage.detailDescription', { name: tournamentName.value, org: orgName.value })
})
const seoImage = computed(() => organization.value?.bannerUrl ?? organization.value?.iconUrl ?? '')

// 5xx・通信失敗（再試行の表示）は SSR で HTTP 503 を返し、title・OGP・canonical・hreflang を出さず index させない
// （200 で中身の無いページを検索エンジンに載せない）。404・429 は上で投げているので出ない。
// SEO は取れたときだけ出す。登録は常に行い、値は getter で返す（SSR の後に取れた・再試行で取れたときにも出す）。
// setResponseStatus はクライアントでは何もしない（SSR の応答だけに効く）
if (loadError.value) setResponseStatus(503)
const seoReady = computed(() => !loadError.value && !!core.value)
const whenReady = <T,>(value: () => T) => () => (seoReady.value ? value() : undefined)

useHead(() => (loadError.value ? { meta: [{ name: 'robots', content: 'noindex, nofollow' }] } : {}))

const { canonicalUrl } = useSeoPublicPage({
  canonicalPath: `/public/organizations/${orgSlug}/tournaments/${tId}`,
  title: () => (seoReady.value ? seoTitle.value : ''),
  description: () => (seoReady.value ? seoDescription.value : ''),
  imageUrl: () => (seoReady.value ? seoImage.value || undefined : undefined),
  enabled: () => seoReady.value,
})

useSeoMeta({
  title: whenReady(() => seoTitle.value),
  description: whenReady(() => seoDescription.value),
  ogTitle: whenReady(() => seoTitle.value),
  ogDescription: whenReady(() => seoDescription.value),
  ogImage: whenReady(() => seoImage.value),
  ogType: whenReady(() => 'website' as const),
  ogUrl: whenReady(() => canonicalUrl.value),
  twitterCard: whenReady(() => 'summary_large_image' as const),
  twitterTitle: whenReady(() => seoTitle.value),
  twitterDescription: whenReady(() => seoDescription.value),
  twitterImage: whenReady(() => seoImage.value),
})
</script>

<template>
  <div class="space-y-6">
    <!-- 戻るリンクはタップ領域を 44px 以上にする（§3b。上下に並んでも押し分けられる） -->
    <nav class="flex flex-wrap gap-x-4 text-sm">
      <NuxtLink
        v-if="organization"
        :to="`/public/organizations/${orgSlug}`"
        class="inline-flex min-h-11 items-center gap-1 text-primary hover:underline"
        data-testid="public-tournament-back-link"
      >
        <i class="pi pi-arrow-left text-xs" aria-hidden="true" />
        {{ t('tournament.publicPage.backToOrganization', { name: organization.name }) }}
      </NuxtLink>
      <NuxtLink
        v-if="organization"
        :to="`/public/organizations/${orgSlug}/tournaments`"
        class="inline-flex min-h-11 items-center text-primary hover:underline"
        data-testid="public-tournament-back-link"
      >
        {{ t('tournament.publicPage.backToList') }}
      </NuxtLink>
    </nav>

    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      :title="t('tournament.publicPage.loadFailedTitle')"
      testid="public-tournament-load-error"
      @retry="retryCore"
    />

    <template v-else-if="tournament">
      <header class="space-y-2">
        <div class="flex flex-wrap items-center gap-2">
          <h1 class="min-w-0 break-words text-2xl font-bold">{{ tournament.name ?? EMPTY_MARK }}</h1>
          <Tag v-if="tournament.status" :value="t(`tournament.status.${tournament.status}`)" severity="secondary" rounded />
        </div>
        <dl class="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm text-surface-600 dark:text-surface-300">
          <dt>{{ t('tournament.publicPage.format') }}</dt>
          <dd>{{ tournament.format ? t(`tournament.formats.${tournament.format}`) : EMPTY_MARK }}</dd>
          <dt>{{ t('tournament.publicPage.season') }}</dt>
          <dd>{{ tournament.season || EMPTY_MARK }}</dd>
          <dt>{{ t('tournament.publicPage.period') }}</dt>
          <dd>{{ periodText }}</dd>
        </dl>
        <p v-if="tournament.description" class="whitespace-pre-line text-sm">{{ tournament.description }}</p>
      </header>

      <DashboardEmptyState
        v-if="divisions.length === 0"
        icon="pi pi-sitemap"
        :message="t('tournament.publicPage.noDivisions')"
      />

      <template v-else>
        <Tabs :value="selectedId == null ? '' : String(selectedId)" scrollable @update:value="selectDivision">
          <TabList :aria-label="t('tournament.publicPage.divisionTabs')">
            <Tab v-for="div in divisions" :key="div.id" :value="String(div.id)">
              {{ div.name ?? EMPTY_MARK }}
            </Tab>
          </TabList>
        </Tabs>

        <PageLoading v-if="selectedState?.pending" size="32px" />

        <DashboardErrorState
          v-else-if="selectedState?.error"
          :error="selectedState.error"
          :title="t('tournament.publicPage.divisionLoadFailedTitle')"
          testid="public-division-load-error"
          @retry="retryDivision"
        />

        <div v-else class="space-y-8">
          <section v-if="showStandings" aria-labelledby="public-tournament-standings" class="space-y-3">
            <h2 id="public-tournament-standings" class="text-lg font-semibold">{{ t('tournament.publicPage.standingsHeading') }}</h2>
            <TournamentStandingsTable :rows="standingRows" :has-sets="hasSets" :placeholder="EMPTY_MARK" />
          </section>

          <section v-if="showBracket" aria-labelledby="public-tournament-bracket" class="space-y-3">
            <h2 id="public-tournament-bracket" class="text-lg font-semibold">{{ t('tournament.publicPage.bracketHeading') }}</h2>
            <TournamentBracket :rounds="bracketRounds" />
          </section>

          <section v-if="showMatrix" aria-labelledby="public-tournament-matrix" class="space-y-3">
            <h2 id="public-tournament-matrix" class="text-lg font-semibold">{{ t('tournament.publicPage.matrixHeading') }}</h2>
            <TournamentMatrixTable :grid="matrixGrid" :has-sets="hasSets" />
          </section>

          <section aria-labelledby="public-tournament-results" class="space-y-3">
            <h2 id="public-tournament-results" class="text-lg font-semibold">{{ t('tournament.publicPage.resultsHeading') }}</h2>
            <TournamentMatchdayResults :matchdays="matchdayViews" heading-tag="h3" />
          </section>
        </div>
      </template>
    </template>
  </div>
</template>
