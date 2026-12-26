<script setup lang="ts">
import type { EarnedBadge, PointSummary, RankingEntry, RankingPeriodType } from '~/types/gamification'
import { isScopeNotFound } from '~/utils/loadError'
import { formatLocalDateOnly } from '~/utils/localDate'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t, locale } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const gamificationApi = useGamificationApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()

const points = ref<PointSummary | null>(null)
const badges = ref<EarnedBadge[]>([])
const rankings = ref<RankingEntry[]>([])
const rankingFailed = ref(false)
const rankingError = shallowRef<unknown>()
const loading = ref(true)
const activeTab = ref('0')
const rankingPeriod = ref<RankingPeriodType>('MONTHLY')

/**
 * 3 つの取得は認可が同一ではない（CMP-261125-1108）。ポイント・バッジは所属チェックのみだが、
 * ランキングはさらに機能フラグ（FEATURE_GAMIFICATION_ENABLED。無効時は所属者にも 403）を要する。
 * そのため「全取得が 403/404」のときだけ非所属・権限なしとみなして共通の「見つかりません」に寄せ、
 * 一部だけ失敗したときは取得できた分を表示する（失敗はトーストで知らせる）。
 */
async function loadData() {
  loading.value = true
  try {
    const [pts, bdg, rnk] = await Promise.allSettled([
      gamificationApi.getMyPoints(teamSlug.value),
      gamificationApi.getMyBadges(teamSlug.value),
      gamificationApi.getRankings(teamSlug.value, rankingPeriod.value),
    ])
    const failures = [pts, bdg, rnk]
      .filter((r): r is PromiseRejectedResult => r.status === 'rejected')
      .map(r => r.reason as unknown)
    if (failures.length === 3 && failures.every(isScopeNotFound)) {
      // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない
      markIfDenied(failures[0])
      return
    }
    if (pts.status === 'fulfilled') points.value = pts.value
    if (bdg.status === 'fulfilled') badges.value = bdg.value
    if (rnk.status === 'fulfilled') {
      rankings.value = rnk.value
    } else {
      rankingFailed.value = true
      rankingError.value = rnk.reason
    }
    if (failures.length > 0) notification.error(t('teamBusiness.gamification.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadRankings() {
  const period = rankingPeriod.value
  // 続けて切り替えると応答の順序が入れ替わりうるので、選択中の期間の応答だけを使う
  const isStale = () => period !== rankingPeriod.value
  try {
    const result = await gamificationApi.getRankings(teamSlug.value, period)
    if (isStale()) return
    rankings.value = result
    rankingFailed.value = false
  } catch (e) {
    if (isStale()) return
    rankingFailed.value = true
    rankingError.value = e
    notification.error(t('teamBusiness.gamification.ranking_load_failed'))
  }
}

watch(rankingPeriod, loadRankings)
onGateOk(loadData)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-4xl">
        <PageHeader :title="$t('teamBusiness.gamification.title')" class="mb-6" />

        <PageLoading v-if="loading" />

        <template v-else>
          <div v-if="points" class="mb-6 grid gap-4 md:grid-cols-3">
            <Card>
              <template #content>
                <p class="text-sm text-surface-500">{{ $t('teamBusiness.gamification.total_points') }}</p>
                <p class="text-3xl font-bold text-primary">{{ points.totalPoints.toLocaleString() }}</p>
              </template>
            </Card>
            <Card>
              <template #content>
                <p class="text-sm text-surface-500">{{ $t('teamBusiness.gamification.monthly_points') }}</p>
                <p class="text-3xl font-bold text-green-600">
                  {{ points.monthlyPoints.toLocaleString() }}
                </p>
              </template>
            </Card>
            <Card>
              <template #content>
                <p class="text-sm text-surface-500">{{ $t('teamBusiness.gamification.badge_count') }}</p>
                <p class="text-3xl font-bold text-yellow-600">{{ points.badgeCount }}</p>
              </template>
            </Card>
          </div>

          <Tabs v-model:value="activeTab">
            <TabList>
              <Tab value="0">{{ $t('teamBusiness.gamification.tab_badges') }}</Tab>
              <Tab value="1">{{ $t('teamBusiness.gamification.tab_ranking') }}</Tab>
            </TabList>
            <TabPanels>
              <TabPanel value="0">
                <DashboardEmptyState
                  v-if="badges.length === 0"
                  icon="pi pi-star"
                  :message="$t('teamBusiness.gamification.badges_empty')"
                />
                <div v-else class="grid gap-4 sm:grid-cols-3 lg:grid-cols-4">
                  <SectionCard
                    v-for="badge in badges"
                    :key="badge.id"
                    class="flex flex-col items-center"
                    data-testid="earned-badge"
                  >
                    <div
                      class="mb-2 flex h-16 w-16 items-center justify-center rounded-full bg-yellow-100 text-2xl"
                    >
                      <span v-if="badge.iconEmoji" aria-hidden="true">{{ badge.iconEmoji }}</span>
                      <i v-else class="pi pi-star-fill text-yellow-500" />
                    </div>
                    <p class="text-sm font-semibold text-center">{{ badge.name }}</p>
                    <p class="mt-1 text-xs text-surface-400">
                      {{ formatLocalDateOnly(badge.earnedOn, locale) }}
                    </p>
                  </SectionCard>
                </div>
              </TabPanel>
              <TabPanel value="1">
                <div class="mb-4 flex justify-end">
                  <SelectButton
                    v-model="rankingPeriod"
                    :options="[
                      { label: $t('teamBusiness.gamification.period.WEEKLY'), value: 'WEEKLY' },
                      { label: $t('teamBusiness.gamification.period.MONTHLY'), value: 'MONTHLY' },
                      { label: $t('teamBusiness.gamification.period.YEARLY'), value: 'YEARLY' },
                    ]"
                    option-label="label"
                    option-value="value"
                    :allow-empty="false"
                  />
                </div>
                <DashboardErrorState
                  v-if="rankingFailed"
                  :error="rankingError"
                  testid="ranking-error"
                  @retry="loadRankings"
                />
                <DashboardEmptyState
                  v-else-if="rankings.length === 0"
                  icon="pi pi-chart-bar"
                  :message="$t('teamBusiness.gamification.ranking_empty')"
                />
                <div v-else class="space-y-2">
                  <SectionCard
                    v-for="entry in rankings"
                    :key="entry.userId"
                    class="flex items-center gap-4"
                    data-testid="ranking-entry"
                  >
                    <span
                      class="flex h-8 w-8 items-center justify-center rounded-full text-sm font-bold"
                      :class="
                        entry.rankPosition <= 3
                          ? 'bg-yellow-100 text-yellow-700'
                          : 'bg-surface-100 text-surface-600'
                      "
                    >
                      {{ entry.rankPosition }}
                    </span>
                    <div
                      class="flex h-10 w-10 items-center justify-center rounded-full bg-primary/10 text-primary"
                    >
                      <i class="pi pi-user" />
                    </div>
                    <div class="flex-1">
                      <p class="font-medium">{{ entry.displayName }}</p>
                    </div>
                    <p class="text-lg font-bold text-primary">{{ entry.totalPoints.toLocaleString() }} pt</p>
                  </SectionCard>
                </div>
              </TabPanel>
            </TabPanels>
          </Tabs>
        </template>
      </div>
    </template>
  </div>
</template>
