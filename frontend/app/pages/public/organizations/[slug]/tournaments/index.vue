<script setup lang="ts">
import type { PublicOrganizationResponse } from '~/types/public'
import type { PublicTournament, PublicTournamentPage } from '~/types/tournament'
import { calendarPeriodText, EMPTY_MARK, publicTournamentFatalStatus } from '~/utils/tournamentView'

/**
 * F08.7 公開大会一覧 /public/organizations/{slug}/tournaments（未ログインで読める SSR ページ。CMP-261216-1827）。
 *
 * slug → 公開組織 API で数値の組織 ID を得てから、公開大会一覧 API（ページ付き）を呼ぶ二段構え。
 * 公開の条件（組織が公開・大会が公開かつ下書き・中止でない）は BE が判定し、出してよい大会だけを返す。
 * 先行リリースの範囲外（閉鎖表 `/public/organizations/*\/tournaments/**`）。閉鎖中は feature-gate と Nitro の閉鎖が 404 にし、
 * 閉鎖状態が開と分かるまでページ自身も大会 API を呼ばない。
 *
 * 設計書: docs/features/F08.7_tournament_league.md「公開ページ」
 */
definePageMeta({
  layout: 'public',
})

const PAGE_SIZE = 20

const route = useRoute()
const { t } = useI18n()
const { formatCalendarDay, formatCalendarDayRange } = useDatetime()
const { fetchPublicOrganization } = usePublicApi()
const { getPublicTournaments } = useTournamentBase()
const extendedOpen = useExtendedScopeOpen()

const rawSlug = Array.isArray(route.params.slug) ? route.params.slug[0] : route.params.slug
const orgSlug = String(rawSlug ?? '')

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

// 予約語（search 等）は同じパス位置の別の公開 API に当たるため、取得せず 404（公開組織ページと同じ。CMP-261010-1813）。
if (!orgSlug || isReservedSlug(orgSlug)) fatal(404)

const { data: organization, error: orgError, refresh: refreshOrg } = await useAsyncData<PublicOrganizationResponse | null>(
  `public-org-${orgSlug}-tournaments-org`,
  () => (extendedOpen.value ? fetchPublicOrganization(orgSlug) : Promise.resolve(null)),
  { watch: [extendedOpen] },
)
const orgFatal = publicTournamentFatalStatus(orgError.value)
if (orgFatal) fatal(orgFatal)

const currentPage = ref(0)
const { data: listPage, error: listError, refresh: refreshList } = await useAsyncData<PublicTournamentPage | null>(
  `public-org-${orgSlug}-tournaments`,
  () => (organization.value?.id != null
    ? getPublicTournaments(organization.value.id, currentPage.value, PAGE_SIZE)
    : Promise.resolve(null)),
  { watch: [currentPage, organization] },
)
const listFatal = publicTournamentFatalStatus(listError.value)
if (listFatal) fatal(listFatal)

// SSR の後（閉鎖状態が開と分かってからの取得・再試行）に 404・429 が返ったときも、再試行の表示にせずエラーページにする。
watch([orgError, listError], (errors) => {
  const status = errors.map(publicTournamentFatalStatus).find(s => s != null)
  if (status) showError(fatalError(status))
})

/** 404・429 以外の失敗（5xx・通信失敗）。404 にせず再試行ボタン付きのエラーを出す（AC-20）。 */
const loadError = computed(() => [orgError.value, listError.value].find(e => e && !publicTournamentFatalStatus(e)) ?? null)

async function retry() {
  // 組織の取り直しが成功すると一覧は watch で取り直されるので、組織が無いときは組織だけを取り直す。
  if (!organization.value) await refreshOrg()
  else await refreshList()
}

type ListedTournament = PublicTournament & { id: number }
const tournaments = computed((): ListedTournament[] =>
  (listPage.value?.data ?? []).filter((x): x is ListedTournament => x.id != null))
const totalPages = computed(() => listPage.value?.meta?.totalPages ?? 0)

function goPage(next: number) {
  if (next < 0 || next >= totalPages.value) return
  currentPage.value = next
}

function detailHref(id: number): string {
  return `/public/organizations/${orgSlug}/tournaments/${id}`
}

function periodText(item: ListedTournament): string {
  return calendarPeriodText(item.startDate, item.endDate, { range: formatCalendarDayRange, day: formatCalendarDay })
}

const orgName = computed(() => organization.value?.name ?? '')
const seoTitle = computed(() => t('tournament.publicPage.listTitle', { name: orgName.value }))
const seoDescription = computed(() => t('tournament.publicPage.listDescription', { name: orgName.value }))
const seoImage = computed(() => organization.value?.bannerUrl ?? organization.value?.iconUrl ?? '')

// 5xx・通信失敗（再試行の表示）は SSR で HTTP 503 を返し、title・OGP・canonical・hreflang を出さず index させない
// （200 で中身の無いページを検索エンジンに載せない）。404・429 は上で投げているので出ない。
// SEO は取れたときだけ出す。登録は常に行い、値は getter で返す（SSR の後に取れた・再試行で取れたときにも出す）。
// setResponseStatus はクライアントでは何もしない（SSR の応答だけに効く）
if (loadError.value) setResponseStatus(503)
const seoReady = computed(() => !loadError.value && !!listPage.value)
const whenReady = <T,>(value: () => T) => () => (seoReady.value ? value() : undefined)

useHead(() => (loadError.value ? { meta: [{ name: 'robots', content: 'noindex, nofollow' }] } : {}))

const { canonicalUrl } = useSeoPublicPage({
  canonicalPath: `/public/organizations/${orgSlug}/tournaments`,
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
    <NuxtLink
      v-if="organization"
      :to="`/public/organizations/${orgSlug}`"
      class="inline-flex min-h-11 items-center gap-1 text-sm text-primary hover:underline"
      data-testid="public-tournament-back-link"
    >
      <i class="pi pi-arrow-left text-xs" aria-hidden="true" />
      {{ t('tournament.publicPage.backToOrganization', { name: organization.name }) }}
    </NuxtLink>

    <h1 class="text-2xl font-bold">
      {{ t('tournament.publicPage.listHeading') }}
    </h1>

    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      :title="t('tournament.publicPage.loadFailedTitle')"
      testid="public-tournament-load-error"
      @retry="retry"
    />

    <template v-else-if="listPage">
      <div v-if="tournaments.length === 0" data-testid="public-tournament-empty">
        <DashboardEmptyState icon="pi pi-trophy" :message="t('tournament.publicPage.empty')" />
      </div>

      <ul v-else class="flex flex-col gap-3">
        <li v-for="item in tournaments" :key="item.id" data-testid="public-tournament-item">
          <NuxtLink
            :to="detailHref(item.id)"
            class="block rounded-lg border border-surface-200 p-4 transition-colors hover:bg-surface-50 dark:border-surface-700 dark:hover:bg-surface-800"
          >
            <div class="flex flex-wrap items-center gap-2">
              <h2 class="min-w-0 break-words text-base font-semibold">{{ item.name ?? EMPTY_MARK }}</h2>
              <Tag v-if="item.status" :value="t(`tournament.status.${item.status}`)" severity="secondary" rounded />
            </div>
            <dl class="mt-2 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm text-surface-600 dark:text-surface-300">
              <dt>{{ t('tournament.publicPage.format') }}</dt>
              <dd>{{ item.format ? t(`tournament.formats.${item.format}`) : EMPTY_MARK }}</dd>
              <dt>{{ t('tournament.publicPage.season') }}</dt>
              <dd>{{ item.season || EMPTY_MARK }}</dd>
              <dt>{{ t('tournament.publicPage.period') }}</dt>
              <dd>{{ periodText(item) }}</dd>
            </dl>
          </NuxtLink>
        </li>
      </ul>

      <nav v-if="totalPages > 1" class="flex items-center justify-between pt-2" aria-label="pagination">
        <Button
          :disabled="currentPage <= 0"
          severity="secondary"
          outlined
          size="small"
          :label="t('tournament.publicPage.prev')"
          @click="goPage(currentPage - 1)"
        />
        <span class="text-sm text-surface-500">
          {{ t('tournament.publicPage.page', { page: currentPage + 1, total: totalPages }) }}
        </span>
        <Button
          :disabled="currentPage >= totalPages - 1"
          severity="secondary"
          outlined
          size="small"
          :label="t('tournament.publicPage.next')"
          @click="goPage(currentPage + 1)"
        />
      </nav>
    </template>
  </div>
</template>
