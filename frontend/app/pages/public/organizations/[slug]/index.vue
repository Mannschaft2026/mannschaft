<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { FetchError } from 'ofetch'
import type { PublicFaqItem } from '~/types/faq'
import type { PublicActivitySummaryResponse } from '~/types/activity'
import type { PublicTournament } from '~/types/tournament'
import { EMPTY_MARK } from '~/utils/tournamentView'
import type {
  PublicEventResponse,
  PublicOrganizationResponse,
  PublicPostSummary,
  PublicTimelinePostResponse,
  SpringPage,
} from '~/types/public'

/**
 * F19.1 公開組織詳細ページ。
 *
 * 2026-08-06 マスター御裁可（第三陣）: 投稿／タイムライン／イベント／活動記録を
 * **横並びの実タブ**で切り替える構成に作り替えた（旧: <section> 縦積み）。
 * 活動記録タブの詳細遷移は公開ページ専用ページを新設せず既存 `/activity/{id}`
 * （PR #2551 で SSR 化済み）を共用する。
 *
 * 大会タブ（CMP-261216-1827）: 公開大会の最新 10 件と一覧ページへのリンク。大会は先行リリースの範囲外なので、
 * 閉鎖中・閉鎖状態が未取得のときはタブを出さず API も呼ばない。タブを初めて開いたときに一度だけ取る
 * （初期表示の API を増やさない）。一覧・詳細へのリンクは閉鎖表のルートなので GuardedLink を通す。
 *
 * 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §8.1 / §4.1 / §5.2.1
 *         docs/features/F06.4_activity_records.md「画面」章
 *         docs/features/F08.7_tournament_league.md「公開ページ」
 */
definePageMeta({
  layout: 'public',
})

const route = useRoute()
const { t, locale } = useI18n()
const {
  fetchPublicOrganization,
  fetchPublicOrganizationPosts,
  fetchPublicOrgTimelinePosts,
  fetchPublicOrgEvents,
} = usePublicApi()
const { fetchPublicOrgActivities } = useActivityPublicApi()

const rawId = Array.isArray(route.params.slug) ? route.params.slug[0] : route.params.slug
const orgSlug = String(rawId)

// 予約語（search 等）は同じパス位置の公開 API（/api/v1/public/organizations/search 等）に当たり
// 別の応答を組織として描画してしまうため、取得せず存在しない組織と同じ 404 にする（CMP-261010-1813）。
if (!orgSlug || isReservedSlug(orgSlug)) {
  throw createError({
    statusCode: 404,
    statusMessage: t('public.error.notFound'),
    fatal: true,
  })
}

const { data: organization, error: orgError } = await useAsyncData<PublicOrganizationResponse>(
  `public-org-${orgSlug}`,
  () => fetchPublicOrganization(orgSlug),
)

if (orgError.value || !organization.value) {
  const status = (orgError.value as FetchError | null)?.response?.status ?? 404
  throw createError({
    statusCode: status === 429 ? 429 : 404,
    statusMessage: status === 429 ? t('public.error.rateLimit') : t('public.error.notFound'),
    fatal: true,
  })
}

const currentPage = ref(0)
const pageSize = 20

// 先行リリース A4-2: 公開イベント・FAQ は範囲外機能。閉鎖中・閉鎖状態が未取得のときはタブも節も出さず API も呼ばない（fail-closed）。
// 閉鎖状態は起動時プラグインが SSR でも取るので、SSR 出力にも反映される。ページは閉鎖中も 200 のまま。
const extendedOpen = useExtendedScopeOpen()

const { data: postsPage, refresh: refreshPosts } = await useAsyncData<SpringPage<PublicPostSummary>>(
  `public-org-${orgSlug}-posts`,
  () => fetchPublicOrganizationPosts(orgSlug, currentPage.value, pageSize),
  { watch: [currentPage] },
)

const posts = computed(() => postsPage.value?.content ?? [])
const totalPages = computed(() => postsPage.value?.totalPages ?? 1)
const totalElements = computed(() => postsPage.value?.totalElements ?? 0)

async function goPage(next: number) {
  if (next < 0 || next >= totalPages.value) return
  currentPage.value = next
  await refreshPosts()
}

// F19.1 Phase 7: タイムライン投稿一覧（timelinePostsPublic = true の場合のみ表示）
const timelineCurrentPage = ref(0)
const { data: timelinePage, refresh: refreshTimeline } = await useAsyncData<SpringPage<PublicTimelinePostResponse>>(
  `public-org-${orgSlug}-timeline`,
  () => organization.value?.timelinePostsPublic
    ? fetchPublicOrgTimelinePosts(orgSlug, timelineCurrentPage.value, pageSize)
    : Promise.resolve({ content: [], totalElements: 0, totalPages: 0, number: 0, size: pageSize, first: true, last: true, empty: true, numberOfElements: 0 }),
  { watch: [timelineCurrentPage] },
)

const timelinePosts = computed(() => timelinePage.value?.content ?? [])
const timelineTotalPages = computed(() => timelinePage.value?.totalPages ?? 1)
const timelineTotalElements = computed(() => timelinePage.value?.totalElements ?? 0)

async function goTimelinePage(next: number) {
  if (next < 0 || next >= timelineTotalPages.value) return
  timelineCurrentPage.value = next
  await refreshTimeline()
}

// F19.1 Phase 7: イベント一覧（publicEventsEnabled = true の場合のみ表示）
const eventCurrentPage = ref(0)
const { data: eventsPage, refresh: refreshEvents } = await useAsyncData<SpringPage<PublicEventResponse>>(
  `public-org-${orgSlug}-events`,
  () => extendedOpen.value && organization.value?.publicEventsEnabled
    ? fetchPublicOrgEvents(orgSlug, eventCurrentPage.value, pageSize)
    : Promise.resolve({ content: [], totalElements: 0, totalPages: 0, number: 0, size: pageSize, first: true, last: true, empty: true, numberOfElements: 0 }),
  { watch: [eventCurrentPage, extendedOpen] },
)

const events = computed(() => (extendedOpen.value ? eventsPage.value?.content : undefined) ?? [])
const eventsTotalPages = computed(() => eventsPage.value?.totalPages ?? 1)
const eventsTotalElements = computed(() => eventsPage.value?.totalElements ?? 0)

async function goEventsPage(next: number) {
  if (next < 0 || next >= eventsTotalPages.value) return
  eventCurrentPage.value = next
  await refreshEvents()
}

// F06.4 第三陣: 公開活動記録タブ。BE は List のみを返し SpringPage ではないため
// （PublicActivityQueryService 参照）、総ページ数は分からない。返却件数が pageSize と
// 一致する間は「次ページがあるかもしれない」とみなすヒューリスティックでページ送りする。
const activityCurrentPage = ref(0)
const { data: activitiesData, refresh: refreshActivities } = await useAsyncData<PublicActivitySummaryResponse[]>(
  `public-org-${orgSlug}-activities`,
  () => fetchPublicOrgActivities(orgSlug, activityCurrentPage.value, pageSize).then(res => res ?? []),
  { watch: [activityCurrentPage], default: () => [] },
)

const activities = computed(() => activitiesData.value ?? [])
const activityHasNext = computed(() => activities.value.length >= pageSize)

async function goActivityPage(next: number) {
  if (next < 0) return
  if (next > activityCurrentPage.value && !activityHasNext.value) return
  activityCurrentPage.value = next
  await refreshActivities()
}

function activityDetailHref(activityId: number): string {
  return `/activity/${activityId}`
}

// F21.1 §5.5 FAQ駆動GEO: 公開 FAQ 一覧（認証不要・回答済みのみ・固定→自由順で BE が返す）。
// 公開組織でも FAQ 0 件は正常状態（セクション非表示）なので 404/空は握りつぶさず空配列扱いとする。
const { fetchPublicOrgFaqs } = useFaqApi()
const { data: faqsData } = await useAsyncData<PublicFaqItem[]>(
  `public-org-${orgSlug}-faqs`,
  () => (extendedOpen.value ? fetchPublicOrgFaqs(orgSlug) : Promise.resolve([] as PublicFaqItem[])),
  { default: () => [], watch: [extendedOpen] },
)
const faqs = computed((): PublicFaqItem[] => (extendedOpen.value ? faqsData.value : undefined) ?? [])

/**
 * 公開 FAQ 1 件の表示用質問文を解決する。
 * 固定質問（questionKey 非 null）は i18n `faq.fixed.{key小文字}` で描画し、
 * 自由質問（questionKey null）は保存値 questionText をそのまま用いる。
 */
function faqQuestion(item: PublicFaqItem): string {
  return item.questionKey
    ? t(`faq.fixed.${item.questionKey.toLowerCase()}`)
    : (item.questionText ?? '')
}

// F21.1 GEO: 引用されやすい定義文。philosophy があればそれを、無ければ
// 地理情報入りの定義文を i18n で動的生成する。meta / og / twitter / JSON-LD で共有する。
const seoDescription = computed((): string => {
  const philosophy = organization.value?.philosophy?.trim()
  if (philosophy) return philosophy
  const name = organization.value?.name ?? ''
  const prefecture = organization.value?.prefecture ?? ''
  const city = organization.value?.city ?? ''
  // 地理情報が一切無い場合は名前のみの自然な定義文にフォールバックする。
  if (!prefecture && !city) {
    return t('public.organization.geoDescriptionNoLocation', { name })
  }
  return t('public.organization.geoDescription', { prefecture, city, name })
})

// F19.1 Phase 3 / F21.1: hreflang 6言語 + canonical + JSON-LD（@graph 化）。
// F21.1: canonical / baseUrl は useSeoPublicPage が単一ソースとして算出する。
// 先に呼び出して戻り値（canonicalUrl）を後続の useSeoMeta に流用する。
const { canonicalUrl } = useSeoPublicPage({
  canonicalPath: `/public/organizations/${orgSlug}`,
  title: () => t('public.organization.title', { name: organization.value?.name ?? '' }),
  description: () => seoDescription.value,
  imageUrl: () => organization.value?.bannerUrl ?? organization.value?.iconUrl ?? undefined,
  // F21.1 GEO: Organization（@id + address=PostalAddress + sameAs + description）と
  // BreadcrumbList（@id）を @graph 配列にまとめて注入する。canonical / baseUrl は
  // ctx 経由で受け取り単一ソース化する。undefined フィールドは
  // JSON.stringify が自動的に省くため出力はクリーンになる。
  jsonLd: (ctx) => {
    if (!organization.value) return undefined
    const graph: Record<string, unknown>[] = [
      {
        '@type': 'Organization',
        '@id': `${ctx?.canonicalUrl ?? ''}#organization`,
        name: organization.value.name,
        url: ctx?.canonicalUrl,
        logo: organization.value.iconUrl ?? undefined,
        description: seoDescription.value,
        address: (organization.value.prefecture || organization.value.city) ? {
          '@type': 'PostalAddress',
          addressCountry: 'JP',
          addressRegion: organization.value.prefecture ?? undefined,
          addressLocality: organization.value.city ?? undefined,
        } : undefined,
        sameAs: organization.value.homepageUrl ? [organization.value.homepageUrl] : undefined,
      },
      {
        '@type': 'BreadcrumbList',
        '@id': `${ctx?.canonicalUrl ?? ''}#breadcrumb`,
        itemListElement: [
          {
            '@type': 'ListItem',
            position: 1,
            name: t('public.breadcrumb.home'),
            item: ctx?.baseUrl,
          },
          {
            '@type': 'ListItem',
            position: 2,
            name: t('public.breadcrumb.discoverOrganizations'),
            item: `${ctx?.baseUrl ?? ''}/discover/organizations`,
          },
          {
            '@type': 'ListItem',
            position: 3,
            name: organization.value.name,
          },
        ],
      },
    ]
    // F21.1 §5.5 FAQ駆動GEO: 回答済み FAQ が 1 件以上のときのみ FAQPage ノードを追加する。
    // mainEntity は可視アコーディオン（faqQuestion / answer）と完全一致させる
    // （Google の「構造化データと可視内容の一致」要件）。
    if (faqs.value.length > 0) {
      graph.push({
        '@type': 'FAQPage',
        '@id': `${ctx?.canonicalUrl ?? ''}#faq`,
        mainEntity: faqs.value.map(f => ({
          '@type': 'Question',
          name: faqQuestion(f),
          acceptedAnswer: { '@type': 'Answer', text: f.answer },
        })),
      })
    }
    return { '@context': 'https://schema.org', '@graph': graph }
  },
})

// OGP / SEO メタタグ。ogUrl は単一ソースの canonicalUrl を使う。
useSeoMeta({
  title: () => t('public.organization.title', { name: organization.value?.name ?? '' }),
  description: () => seoDescription.value,
  ogTitle: () =>
    t('public.organization.title', { name: organization.value?.name ?? '' }),
  ogDescription: () => seoDescription.value,
  ogImage: () => organization.value?.bannerUrl ?? organization.value?.iconUrl ?? '',
  ogType: 'website',
  ogUrl: () => canonicalUrl.value,
  twitterCard: 'summary_large_image',
  twitterTitle: () =>
    t('public.organization.title', { name: organization.value?.name ?? '' }),
  twitterDescription: () => seoDescription.value,
  twitterImage: () => organization.value?.bannerUrl ?? organization.value?.iconUrl ?? '',
})

function detailHref(postId: number): string {
  return `/public/organizations/${orgSlug}/posts/${postId}`
}

// PrimeVue Tabs は value（単方向）+ update:value であり、v-model:value で
// 受けないとタブクリックが選択状態に反映されない（ChatCreateDialog.vue 等の作法に倣う）。
const activeTab = ref('posts')

// ===== 大会タブ（CMP-261216-1827） =====
const TOURNAMENT_TAB_SIZE = 10
const { getPublicTournaments } = useTournamentBase()
const tournamentsState = ref<'idle' | 'loading' | 'error' | 'loaded'>('idle')
const tournamentsError = ref<unknown>(null)
type ListedTournament = PublicTournament & { id: number }
const tournamentItems = ref<ListedTournament[]>([])

async function loadTournaments() {
  const orgId = organization.value?.id
  if (!extendedOpen.value || orgId == null) return
  tournamentsState.value = 'loading'
  tournamentsError.value = null
  try {
    const res = await getPublicTournaments(orgId, 0, TOURNAMENT_TAB_SIZE)
    tournamentItems.value = (res.data ?? []).filter((x): x is ListedTournament => x.id != null)
    tournamentsState.value = 'loaded'
  }
  catch (e) {
    // 空状態にせず、再試行ボタン付きのエラーを出す（AC-20）
    tournamentsError.value = e
    tournamentsState.value = 'error'
  }
}

watch(activeTab, (tab) => {
  if (tab === 'tournaments' && tournamentsState.value === 'idle') void loadTournaments()
})
</script>

<template>
  <div v-if="organization" class="space-y-10">
    <PublicOrganizationHeader :organization="organization">
      <template #actions>
        <!-- F01.2.1: TA・TG にだけ出る（eligibility に従う。未ログイン・TM・TD・受付 off では出ない） -->
        <TeamAffiliationApplyButton :org-slug="orgSlug" />
      </template>
    </PublicOrganizationHeader>

    <!-- 2026-08-06 マスター御裁可（第三陣）: 投稿／タイムライン／イベント／活動記録を横並びの実タブで切り替える -->
    <Tabs v-model:value="activeTab">
      <TabList>
        <Tab value="posts">{{ t('public.tabs.posts') }}</Tab>
        <Tab v-if="organization.timelinePostsPublic" value="timeline">{{ t('public.tabs.timeline') }}</Tab>
        <Tab v-if="extendedOpen && organization.publicEventsEnabled" value="events">{{ t('public.tabs.events') }}</Tab>
        <Tab value="activities">{{ t('public.tabs.activities') }}</Tab>
        <Tab v-if="extendedOpen" value="tournaments">{{ t('public.tabs.tournaments') }}</Tab>
      </TabList>
      <TabPanels>
        <TabPanel value="posts">
          <section aria-labelledby="public-org-posts-heading" class="space-y-4">
            <div class="flex items-center justify-between">
              <h2 id="public-org-posts-heading" class="sr-only">
                {{ t('public.posts.sectionTitle') }}
              </h2>
              <span v-if="totalElements > 0" class="text-sm text-surface-500">
                {{ t('public.posts.totalCount', { n: totalElements }) }}
              </span>
            </div>

            <p v-if="posts.length === 0" class="rounded-lg bg-surface-50 p-6 text-center text-sm text-surface-500 dark:bg-surface-800">
              {{ t('public.posts.empty') }}
            </p>

            <div v-else class="grid gap-4 sm:grid-cols-2">
              <PublicPostCard
                v-for="post in posts"
                :key="`${post.sourceType}-${post.sourceId}`"
                :post="post"
                :detail-href="detailHref(post.sourceId)"
              />
            </div>

            <nav v-if="totalPages > 1" class="flex items-center justify-between pt-2" aria-label="pagination">
              <Button
                :disabled="currentPage <= 0"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.prev')"
                @click="goPage(currentPage - 1)"
              />
              <span class="text-sm text-surface-500">
                {{ t('public.posts.page', { page: currentPage + 1, total: totalPages }) }}
              </span>
              <Button
                :disabled="currentPage >= totalPages - 1"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.next')"
                @click="goPage(currentPage + 1)"
              />
            </nav>
          </section>
        </TabPanel>

        <!-- F19.1 Phase 7: タイムライン投稿タブ（timelinePostsPublic = true の場合のみ表示） -->
        <TabPanel v-if="organization.timelinePostsPublic" value="timeline">
          <section
            data-testid="timeline-posts-section"
            aria-labelledby="public-org-timeline-heading"
            class="space-y-4"
          >
            <div class="flex items-center justify-between">
              <h2 id="public-org-timeline-heading" class="sr-only">
                {{ t('public.timeline.title') }}
              </h2>
              <span v-if="timelineTotalElements > 0" class="text-sm text-surface-500">
                {{ t('public.posts.totalCount', { n: timelineTotalElements }) }}
              </span>
            </div>

            <p v-if="timelinePosts.length === 0" class="rounded-lg bg-surface-50 p-6 text-center text-sm text-surface-500 dark:bg-surface-800">
              {{ t('public.timeline.empty') }}
            </p>

            <div v-else class="flex flex-col gap-4">
              <div
                v-for="post in timelinePosts"
                :key="post.id"
                data-testid="timeline-post-item"
                class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
              >
                <div class="mb-2 flex items-center gap-2">
                  <img
                    v-if="post.authorIconUrl"
                    :src="post.authorIconUrl"
                    :alt="post.authorDisplayName"
                    class="size-8 rounded-full object-cover"
                  >
                  <span class="text-sm font-medium">{{ post.authorDisplayName }}</span>
                  <span class="ml-auto text-xs text-surface-400">{{ post.createdAt }}</span>
                </div>
                <p class="text-sm">{{ post.content }}</p>
              </div>
            </div>

            <nav v-if="timelineTotalPages > 1" class="flex items-center justify-between pt-2" aria-label="timeline-pagination">
              <Button
                :disabled="timelineCurrentPage <= 0"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.prev')"
                @click="goTimelinePage(timelineCurrentPage - 1)"
              />
              <span class="text-sm text-surface-500">
                {{ t('public.posts.page', { page: timelineCurrentPage + 1, total: timelineTotalPages }) }}
              </span>
              <Button
                :disabled="timelineCurrentPage >= timelineTotalPages - 1"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.next')"
                @click="goTimelinePage(timelineCurrentPage + 1)"
              />
            </nav>
          </section>
        </TabPanel>

        <!-- F19.1 Phase 7: イベントタブ（publicEventsEnabled = true の場合のみ表示） -->
        <TabPanel v-if="extendedOpen && organization.publicEventsEnabled" value="events">
          <section
            data-testid="public-events-section"
            aria-labelledby="public-org-events-heading"
            class="space-y-4"
          >
            <div class="flex items-center justify-between">
              <h2 id="public-org-events-heading" class="sr-only">
                {{ t('public.events.title') }}
              </h2>
              <span v-if="eventsTotalElements > 0" class="text-sm text-surface-500">
                {{ t('public.posts.totalCount', { n: eventsTotalElements }) }}
              </span>
            </div>

            <p v-if="events.length === 0" class="rounded-lg bg-surface-50 p-6 text-center text-sm text-surface-500 dark:bg-surface-800">
              {{ t('public.events.empty') }}
            </p>

            <div v-else class="flex flex-col gap-4">
              <div
                v-for="event in events"
                :key="event.id"
                data-testid="public-event-item"
                class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
              >
                <h3 class="mb-1 text-base font-semibold">{{ event.title }}</h3>
                <div class="flex flex-wrap gap-x-4 gap-y-1 text-xs text-surface-500">
                  <span>{{ formatNumericLocalDate(event.startDate, locale) }}</span>
                  <span v-if="event.endDate">〜 {{ formatNumericLocalDate(event.endDate, locale) }}</span>
                  <span v-if="event.location">{{ event.location }}</span>
                </div>
                <p v-if="event.description" class="mt-2 text-sm">{{ event.description }}</p>
              </div>
            </div>

            <nav v-if="eventsTotalPages > 1" class="flex items-center justify-between pt-2" aria-label="events-pagination">
              <Button
                :disabled="eventCurrentPage <= 0"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.prev')"
                @click="goEventsPage(eventCurrentPage - 1)"
              />
              <span class="text-sm text-surface-500">
                {{ t('public.posts.page', { page: eventCurrentPage + 1, total: eventsTotalPages }) }}
              </span>
              <Button
                :disabled="eventCurrentPage >= eventsTotalPages - 1"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.next')"
                @click="goEventsPage(eventCurrentPage + 1)"
              />
            </nav>
          </section>
        </TabPanel>

        <!-- F06.4 第三陣: 活動記録タブ。詳細遷移は既存の /activity/{id}（PR #2551 SSR化済み）を共用する -->
        <TabPanel value="activities">
          <section
            data-testid="public-activities-section"
            aria-labelledby="public-org-activities-heading"
            class="space-y-4"
          >
            <h2 id="public-org-activities-heading" class="sr-only">
              {{ t('public.activities.sectionTitle') }}
            </h2>

            <p v-if="activities.length === 0" class="rounded-lg bg-surface-50 p-6 text-center text-sm text-surface-500 dark:bg-surface-800">
              {{ t('public.activities.empty') }}
            </p>

            <div v-else class="flex flex-col gap-3">
              <NuxtLink
                v-for="activity in activities"
                :key="activity.id"
                :to="activityDetailHref(activity.id)"
                data-testid="public-activity-item"
                class="block rounded-lg border border-surface-200 p-4 transition-colors hover:bg-surface-50 dark:border-surface-700 dark:hover:bg-surface-800"
              >
                <h3 class="mb-1 text-base font-semibold">{{ activity.title }}</h3>
                <div class="flex flex-wrap gap-x-4 gap-y-1 text-xs text-surface-500">
                  <span>{{ formatNumericLocalDate(activity.activityDate, locale) }}</span>
                </div>
                <p v-if="activity.description" class="mt-2 line-clamp-2 text-sm text-surface-600 dark:text-surface-300">
                  {{ activity.description }}
                </p>
              </NuxtLink>
            </div>

            <nav
              v-if="activityCurrentPage > 0 || activityHasNext"
              class="flex items-center justify-between pt-2"
              aria-label="activities-pagination"
            >
              <Button
                :disabled="activityCurrentPage <= 0"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.prev')"
                @click="goActivityPage(activityCurrentPage - 1)"
              />
              <span class="text-sm text-surface-500">
                {{ t('public.posts.page', { page: activityCurrentPage + 1, total: activityCurrentPage + (activityHasNext ? 2 : 1) }) }}
              </span>
              <Button
                :disabled="!activityHasNext"
                severity="secondary"
                outlined
                size="small"
                :label="t('public.posts.next')"
                @click="goActivityPage(activityCurrentPage + 1)"
              />
            </nav>
          </section>
        </TabPanel>

        <!-- CMP-261216-1827: 大会タブ（先行リリースの範囲外。閉鎖中・未取得は出さない） -->
        <TabPanel v-if="extendedOpen" value="tournaments">
          <section
            data-testid="public-tournaments-section"
            aria-labelledby="public-org-tournaments-heading"
            class="space-y-4"
          >
            <h2 id="public-org-tournaments-heading" class="sr-only">
              {{ t('public.tournaments.sectionTitle') }}
            </h2>

            <PageLoading v-if="tournamentsState === 'loading'" size="32px" />

            <DashboardErrorState
              v-else-if="tournamentsState === 'error'"
              :error="tournamentsError"
              :title="t('public.tournaments.loadFailedTitle')"
              testid="public-tournaments-load-error"
              @retry="loadTournaments"
            />

            <template v-else-if="tournamentsState === 'loaded'">
              <DashboardEmptyState
                v-if="tournamentItems.length === 0"
                icon="pi pi-trophy"
                :message="t('public.tournaments.empty')"
              />
              <div v-else class="flex flex-col gap-3">
                <GuardedLink
                  v-for="item in tournamentItems"
                  :key="item.id"
                  :to="`/public/organizations/${orgSlug}/tournaments/${item.id}`"
                  data-testid="public-tournament-tab-item"
                  class="block rounded-lg border border-surface-200 p-4 transition-colors hover:bg-surface-50 dark:border-surface-700 dark:hover:bg-surface-800"
                >
                  <h3 class="mb-1 break-words text-base font-semibold">{{ item.name ?? EMPTY_MARK }}</h3>
                  <div class="flex flex-wrap gap-x-4 gap-y-1 text-xs text-surface-500">
                    <span>{{ item.format ? t(`tournament.formats.${item.format}`) : EMPTY_MARK }}</span>
                    <span v-if="item.status">{{ t(`tournament.status.${item.status}`) }}</span>
                    <span v-if="item.season">{{ item.season }}</span>
                  </div>
                </GuardedLink>
              </div>
              <GuardedLink
                :to="`/public/organizations/${orgSlug}/tournaments`"
                data-testid="public-tournaments-view-all"
                class="inline-flex min-h-11 items-center gap-1 text-sm text-primary hover:underline"
              >
                {{ t('public.tournaments.viewAll') }}
                <i class="pi pi-arrow-right text-xs" aria-hidden="true" />
              </GuardedLink>
            </template>
          </section>
        </TabPanel>
      </TabPanels>
    </Tabs>

    <!-- F21.1 §5.5 FAQ駆動GEO: よくあるご質問（回答済み FAQ が 1 件以上のときのみ表示）。
         可視内容は FAQPage JSON-LD の mainEntity と完全一致させる。 -->
    <section
      v-if="faqs.length > 0"
      data-testid="public-faq-section"
      aria-labelledby="public-org-faq-heading"
      class="space-y-4"
    >
      <h2 id="public-org-faq-heading" class="text-xl font-bold">
        {{ t('faq.public.title') }}
      </h2>

      <Accordion multiple>
        <AccordionPanel
          v-for="(item, index) in faqs"
          :key="index"
          :value="String(index)"
          data-testid="public-faq-item"
        >
          <AccordionHeader>
            <span class="text-sm font-medium" data-testid="public-faq-question">
              {{ faqQuestion(item) }}
            </span>
          </AccordionHeader>
          <AccordionContent>
            <p class="whitespace-pre-line text-sm text-surface-700 dark:text-surface-200" data-testid="public-faq-answer">
              {{ item.answer }}
            </p>
          </AccordionContent>
        </AccordionPanel>
      </Accordion>
    </section>

    <LoginCtaCard scope-kind="ORGANIZATION" :scope-id="orgSlug" />
  </div>
</template>
