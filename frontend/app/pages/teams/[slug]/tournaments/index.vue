<script setup lang="ts">
import { entryContext, ownFixtures, validId } from '~/utils/teamTournamentEntry'
import type {
  TeamTournamentHistoryResponse,
  TeamTournamentStatsResponse,
  TournamentHistoryEntry,
  IndividualRanking,
  TournamentMatchday,
} from '~/types/tournament'

definePageMeta({ middleware: 'auth' })
const { t } = useI18n()
const { formatDateTime } = useDatetime()
const route = useRoute()
// <component :is> に文字列 'NuxtLink' を渡すとリンクにならないため、コンポーネント実体を解決して使う
const NuxtLink = resolveComponent('NuxtLink')
const teamSlug = String(route.params.slug)

const {
  getTeamTournamentHistory,
  getTeamTournamentStats,
  getMatchdays,
} = useTournamentApi()
const { showError } = useNotification()

const historyResponse = ref<TeamTournamentHistoryResponse | null>(null)
const stats = ref<TeamTournamentStatsResponse | null>(null)
const scoringRankings = ref<IndividualRanking[]>([])
const loading = ref(false)
const rankingLoading = ref(false)
const activeTab = ref<'history' | 'stats' | 'ranking'>('history')

type FixtureState = { loading: boolean; days: TournamentMatchday[] | null }
const fixtures = ref<Record<string, FixtureState>>({})

function matchdayName(day: TournamentMatchday): string {
  // API は name を返すが、手動管理の型にはまだ含まれていない。
  return (day as TournamentMatchday & { name?: string }).name ?? ''
}

function entryKey(entry: TournamentHistoryEntry): string {
  const ids = entry.identifiers
  return `${entry.organizationId}-${ids?.tournamentId}-${ids?.divisionId}-${ids?.participantId}`
}

async function loadFixtures(entry: TournamentHistoryEntry) {
  const context = entryContext(entry)
  if (!context) return
  const key = entryKey(entry)
  if (fixtures.value[key]?.loading) return
  fixtures.value[key] = { loading: true, days: null }
  try {
    const response = await getMatchdays(context.orgId, context.tournamentId, context.divisionId)
    fixtures.value[key] = { loading: false, days: response.data ?? [] }
  } catch {
    fixtures.value[key] = { loading: false, days: null }
    showError(t('tournament.scoreEntry.loadFailed'))
  }
}

const history = computed<TournamentHistoryEntry[]>(() => historyResponse.value?.history ?? [])

async function load() {
  loading.value = true
  try {
    const [histRes, statsRes] = await Promise.all([
      getTeamTournamentHistory(teamSlug),
      getTeamTournamentStats(teamSlug),
    ])
    historyResponse.value = histRes.data
    stats.value = statsRes.data
  } catch {
    showError(t('tournament.team_page.load_failed'))
  } finally {
    loading.value = false
  }
}


function getFinalRankLabel(rank: number | null): string {
  if (rank === null) return '-'
  return t('tournament.team_page.final_rank', { rank })
}

function getFinalRankClass(rank: number | null): string {
  if (rank === 1) return 'text-yellow-500 font-bold'
  if (rank !== null && rank <= 3) return 'text-orange-500 font-semibold'
  return 'text-primary-600 font-semibold'
}

const winRate = computed(() => {
  if (!stats.value || (stats.value.totalPlayed ?? 0) === 0) return 0
  return Math.round(((stats.value.totalWins ?? 0) / (stats.value.totalPlayed ?? 1)) * 100)
})

const scoreDifference = computed(() => {
  if (!stats.value) return 0
  return (stats.value.totalScoreFor ?? 0) - (stats.value.totalScoreAgainst ?? 0)
})

onMounted(() => load())
</script>

<template>
  <div class="mx-auto max-w-5xl">
    <div class="mb-4 flex items-center gap-3">
      <PageHeader :title="$t('tournament.team_page.title')" />
    </div>

    <PageLoading v-if="loading" size="40px" />

    <template v-else>
      <!-- 統計サマリー -->
      <div v-if="stats" class="mb-6 grid grid-cols-2 gap-3 sm:grid-cols-4">
        <SectionCard class="text-center">
          <p class="text-2xl font-bold text-primary-600">{{ stats.totalTournaments }}</p>
          <p class="text-xs text-surface-400">{{ $t('tournament.team_page.tournament_count') }}</p>
        </SectionCard>
        <SectionCard class="text-center">
          <p class="text-2xl font-bold text-green-600">{{ stats.totalWins }}</p>
          <p class="text-xs text-surface-400">{{ $t('tournament.team_page.wins') }}</p>
        </SectionCard>
        <SectionCard class="text-center">
          <p class="text-2xl font-bold text-surface-500">{{ stats.totalDraws }}</p>
          <p class="text-xs text-surface-400">{{ $t('tournament.team_page.draws') }}</p>
        </SectionCard>
        <SectionCard class="text-center">
          <p class="text-2xl font-bold text-red-500">{{ stats.totalLosses }}</p>
          <p class="text-xs text-surface-400">{{ $t('tournament.team_page.losses') }}</p>
        </SectionCard>
      </div>

      <!-- タブ -->
      <div class="mb-4 flex gap-1 overflow-x-auto border-b border-surface-200">
        <button
          class="shrink-0 whitespace-nowrap px-4 py-2 text-sm font-medium transition-colors"
          :class="
            activeTab === 'history'
              ? 'border-b-2 border-primary text-primary'
              : 'text-surface-500 hover:text-surface-700'
          "
          @click="activeTab = 'history'"
        >
          {{ $t('tournament.team_page.tab_history') }}
        </button>
        <button
          class="shrink-0 whitespace-nowrap px-4 py-2 text-sm font-medium transition-colors"
          :class="
            activeTab === 'stats'
              ? 'border-b-2 border-primary text-primary'
              : 'text-surface-500 hover:text-surface-700'
          "
          @click="activeTab = 'stats'"
        >
          {{ $t('tournament.team_page.tab_stats') }}
        </button>
        <button
          class="shrink-0 whitespace-nowrap px-4 py-2 text-sm font-medium transition-colors"
          :class="
            activeTab === 'ranking'
              ? 'border-b-2 border-primary text-primary'
              : 'text-surface-500 hover:text-surface-700'
          "
          @click="activeTab = 'ranking'"
        >
          {{ $t('tournament.team_page.tab_ranking') }}
        </button>
      </div>

      <!-- 参加履歴タブ -->
      <template v-if="activeTab === 'history'">
        <div v-if="history.length > 0" class="grid gap-4 sm:grid-cols-2">
          <!--
            カードは「本文リンク」と「下部のアクション行」に分ける。
            リンクの入れ子（a の中の a）は不正な HTML になるため、連絡スペースへのリンクは本文リンクの外に置く。
            カードは参加行（部門）単位で出るため、同じ大会の連絡スペースへのリンクが重複することがある（リンク先は大会単位で同一）。
          -->
          <div
            v-for="entry in history"
            :key="entryKey(entry)"
            class="flex flex-col rounded-xl border border-surface-300 bg-surface-0 transition hover:border-primary-400 hover:shadow-sm"
          >
            <!-- 組織ページ URL は slug が正準。slug が無い（削除済み組織など）カードは行き止まりを避けリンクにしない -->
            <component
              :is="entry.organizationSlug ? NuxtLink : 'div'"
              v-bind="entry.organizationSlug ? { to: `/organizations/${entry.organizationSlug}/tournaments/${entry.identifiers?.tournamentId}` } : {}"
              class="block flex-1 p-4"
            >
              <div class="mb-2 flex items-center justify-between gap-2">
                <span class="rounded bg-surface-100 px-2 py-0.5 text-xs text-surface-600">
                  {{ entry.meta?.season }}
                </span>
                <span :class="getFinalRankClass(entry.meta?.finalRank ?? null)" class="text-sm">
                  {{ getFinalRankLabel(entry.meta?.finalRank ?? null) }}
                </span>
              </div>
              <h3 class="text-sm font-semibold">{{ entry.meta?.tournamentName }}</h3>
              <p class="mt-0.5 text-xs text-surface-400">{{ entry.meta?.divisionName }}</p>
              <div class="mt-3 flex items-center gap-3 text-xs text-surface-500">
                <span>{{ $t('tournament.team_page.record_played', { count: entry.record?.played ?? 0 }) }}</span>
                <span class="text-green-600">{{ $t('tournament.team_page.record_wins', { count: entry.record?.wins ?? 0 }) }}</span>
                <span>{{ $t('tournament.team_page.record_draws', { count: entry.record?.draws ?? 0 }) }}</span>
                <span class="text-red-500">{{ $t('tournament.team_page.record_losses', { count: entry.record?.losses ?? 0 }) }}</span>
                <span class="ml-auto font-medium">{{ $t('tournament.team_page.record_points', { count: entry.record?.points ?? 0 }) }}</span>
              </div>
            </component>
            <div
              v-if="entry.identifiers?.tournamentId != null"
              class="flex flex-wrap justify-end gap-3 border-t border-surface-200 px-4 py-2 dark:border-surface-700"
            >
              <NuxtLink
                v-if="validId(entry.organizationId) && validId(entry.identifiers.tournamentId)"
                :to="{ path: `/teams/${teamSlug}/tournaments/${entry.identifiers.tournamentId}/fees`, query: { orgId: String(entry.organizationId) } }"
                class="text-xs font-medium text-primary-600 hover:underline"
              >{{ $t('tournament.fees.title') }}</NuxtLink>
              <NuxtLink
                v-if="validId(entry.organizationId) && validId(entry.identifiers.tournamentId)"
                :to="{ path: `/teams/${teamSlug}/tournaments/${entry.identifiers.tournamentId}/submissions`, query: { orgId: String(entry.organizationId) } }"
                class="text-xs font-medium text-primary-600 hover:underline"
              >{{ $t('tournament.submission.title') }}</NuxtLink>
              <button
                v-if="entryContext(entry)"
                type="button"
                :disabled="fixtures[entryKey(entry)]?.loading"
                class="text-xs font-medium text-primary-600 hover:underline disabled:opacity-50"
                @click="loadFixtures(entry)"
              >{{ $t('tournament.roster.select_match') }}</button>
              <NuxtLink
                :to="`/teams/${teamSlug}/tournaments/${entry.identifiers.tournamentId}/communication`"
                class="inline-flex items-center gap-1 text-xs font-medium text-primary-600 hover:underline"
              >
                <i class="pi pi-comments" aria-hidden="true" />
                {{ $t('tournament.communication.participant.open_link') }}
              </NuxtLink>
            </div>
            <div v-if="fixtures[entryKey(entry)]?.days" class="border-t border-surface-200 px-4 py-2">
              <p v-if="ownFixtures(fixtures[entryKey(entry)]!.days!, entry.identifiers?.participantId).length === 0" class="text-xs text-surface-500">
                {{ $t('tournament.roster.empty_match') }}
              </p>
              <ul v-else class="space-y-2">
                <li v-for="fixture in ownFixtures(fixtures[entryKey(entry)]!.days!, entry.identifiers?.participantId)" :key="fixture.id">
                  <NuxtLink
                    :to="{ path: `/teams/${teamSlug}/tournaments/${entry.identifiers?.tournamentId}/roster`, query: { matchId: String(fixture.id) } }"
                    class="text-xs font-medium text-primary-600 hover:underline"
                  >{{ matchdayName(fixture.day) }} · {{ $t('tournament.roster.title') }} #{{ fixture.id }}<template v-if="fixture.info?.scheduledDatetime"> · {{ formatDateTime(fixture.info.scheduledDatetime) }}</template><template v-if="fixture.info?.venue"> · {{ fixture.info.venue }}</template></NuxtLink>
                </li>
              </ul>
            </div>
          </div>
        </div>

        <DashboardEmptyState
          v-else
          icon="pi pi-trophy"
          :message="$t('tournament.team_page.history_empty')"
        />
      </template>

      <!-- 通算成績タブ -->
      <template v-if="activeTab === 'stats' && stats">
        <SectionCard :title="$t('tournament.team_page.tab_stats')">
          <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
            <div class="rounded-lg bg-surface-50 p-4">
              <p class="text-xs text-surface-400">{{ $t('tournament.team_page.tournament_count') }}</p>
              <p class="mt-1 text-2xl font-bold">{{ $t('tournament.team_page.stats_tournaments_value', { count: stats.totalTournaments ?? 0 }) }}</p>
            </div>
            <div class="rounded-lg bg-surface-50 p-4">
              <p class="text-xs text-surface-400">{{ $t('tournament.team_page.stats_played') }}</p>
              <p class="mt-1 text-2xl font-bold">{{ $t('tournament.team_page.stats_played_value', { count: stats.totalPlayed ?? 0 }) }}</p>
            </div>
            <div class="rounded-lg bg-green-50 p-4">
              <p class="text-xs text-green-500">{{ $t('tournament.team_page.wins') }}</p>
              <p class="mt-1 text-2xl font-bold text-green-700">{{ $t('tournament.team_page.stats_wins_value', { count: stats.totalWins ?? 0 }) }}</p>
            </div>
            <div class="rounded-lg bg-surface-50 p-4">
              <p class="text-xs text-surface-400">{{ $t('tournament.team_page.draws') }}</p>
              <p class="mt-1 text-2xl font-bold">{{ $t('tournament.team_page.stats_draws_value', { count: stats.totalDraws ?? 0 }) }}</p>
            </div>
            <div class="rounded-lg bg-red-50 p-4">
              <p class="text-xs text-red-400">{{ $t('tournament.team_page.losses') }}</p>
              <p class="mt-1 text-2xl font-bold text-red-600">{{ $t('tournament.team_page.stats_losses_value', { count: stats.totalLosses ?? 0 }) }}</p>
            </div>
            <div class="rounded-lg bg-surface-50 p-4">
              <p class="text-xs text-surface-400">{{ $t('tournament.team_page.stats_score') }}</p>
              <p class="mt-1 text-2xl font-bold">
                {{ stats.totalScoreFor }}
                <span class="text-base text-surface-400">/</span>
                {{ stats.totalScoreAgainst }}
              </p>
              <p
                class="text-xs font-medium"
                :class="scoreDifference >= 0 ? 'text-green-600' : 'text-red-500'"
              >
                {{ $t('tournament.team_page.stats_score_diff', { value: `${scoreDifference >= 0 ? '+' : ''}${scoreDifference}` }) }}
              </p>
            </div>
          </div>

          <div class="mt-6">
            <p class="mb-2 text-sm font-medium text-surface-500">
              {{ $t('tournament.team_page.stats_win_rate') }} <span class="font-bold text-green-600">{{ winRate }}%</span>
            </p>
            <div class="h-3 overflow-hidden rounded-full bg-surface-200">
              <div
                class="h-full rounded-full bg-green-500 transition-all duration-500"
                :style="{ width: `${winRate}%` }"
              />
            </div>
          </div>
        </SectionCard>
      </template>

      <!-- 得点ランキングタブ -->
      <template v-if="activeTab === 'ranking'">
        <PageLoading v-if="rankingLoading" size="40px" />
        <template v-else>
          <div v-if="scoringRankings.length > 0">
            <div class="overflow-hidden rounded-xl border border-surface-200 bg-surface-0">
              <table class="w-full text-sm">
                <thead class="bg-surface-50">
                  <tr>
                    <th class="px-4 py-3 text-left font-medium text-surface-500">{{ $t('tournament.team_page.ranking_rank') }}</th>
                    <th class="px-4 py-3 text-left font-medium text-surface-500">{{ $t('tournament.team_page.ranking_player') }}</th>
                    <th class="px-4 py-3 text-left font-medium text-surface-500">{{ $t('tournament.team_page.ranking_team') }}</th>
                    <th class="px-4 py-3 text-right font-medium text-surface-500">{{ $t('tournament.team_page.ranking_score') }}</th>
                  </tr>
                </thead>
                <tbody class="divide-y divide-surface-100">
                  <tr
                    v-for="r in scoringRankings"
                    :key="r.context?.userId ?? r.id"
                    class="transition-colors hover:bg-surface-50"
                  >
                    <td class="px-4 py-3">
                      <span
                        class="inline-flex h-7 w-7 items-center justify-center rounded-full text-xs font-bold"
                        :class="
                          r.rank === 1
                            ? 'bg-yellow-100 text-yellow-700'
                            : r.rank === 2
                              ? 'bg-surface-200 text-surface-700'
                              : r.rank === 3
                                ? 'bg-orange-100 text-orange-700'
                                : 'bg-surface-100 text-surface-500'
                        "
                      >
                        {{ r.rank }}
                      </span>
                    </td>
                    <td class="px-4 py-3 font-medium">{{ r.stat?.rankingLabel }}</td>
                    <td class="px-4 py-3 text-surface-500">{{ r.stat?.statKey }}</td>
                    <td class="px-4 py-3 text-right font-bold text-primary-600">{{ r.stat?.totalValueInt ?? r.stat?.totalValueDecimal }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
          <DashboardEmptyState
            v-else
            icon="pi pi-star"
            :message="$t('tournament.team_page.ranking_empty')"
          />
        </template>
      </template>
    </template>
  </div>
</template>
