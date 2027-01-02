<script setup lang="ts">
/**
 * F08.7 大会の節ごとの結果（節 ＞ 会場・日付 ＞ 対戦カード。ログイン後の対戦表ページと公開の大会詳細で共用。CMP-261216-1827）。
 *
 * 節は表示に要る最小の形（`MatchdayView`）で受ける。DTO からの写像は `utils/tournamentView.ts`。
 * 対戦カードの右端に操作を足すときは `actions` スロット（ログイン後の「記録」ボタン）。
 */
import type { FixtureRowView, MatchdayView } from '~/utils/tournamentView'

const props = withDefaults(defineProps<{
  matchdays: MatchdayView[]
  /** 節の見出しの要素（ログイン後の対戦表ページは h2、見出しの下に置く公開ページは h3）。 */
  headingTag?: 'h2' | 'h3'
}>(), {
  headingTag: 'h2',
})

defineSlots<{
  actions?: (props: { fixture: FixtureRowView }) => unknown
}>()

const { t } = useI18n()
const { formatDate } = useDatetime()

const statusSeverity: Record<string, string> = {
  SCHEDULED: 'secondary',
  IN_PROGRESS: 'info',
  COMPLETED: 'success',
  POSTPONED: 'warn',
  CANCELLED: 'danger',
}

/**
 * 札の状態。不戦勝（BYE）の試合は「予定」ではなく「不戦勝」と出す（相手のいない枠を未定との予定試合に見せない。
 * 確認アリシゼーション A）。BE の BYE の試合の状態は SCHEDULED のままなので、result から決める。
 */
function statusLabel(fx: FixtureRowView): string {
  if (fx.bye) return t('match.fixtures.bye')
  if (!fx.status) return ''
  return t(`match.fixtures.status.${fx.status}`)
}

function statusSeverityOf(fx: FixtureRowView): string {
  if (fx.bye) return 'info'
  if (!fx.status) return 'secondary'
  return statusSeverity[fx.status] ?? 'secondary'
}

/** 得点の位置の文言。未戦は対戦の区切り（「vs」）だけにする（状態は右の札が出すので「予定」を二度出さない）。 */
function scoreText(fx: FixtureRowView): string {
  if (fx.homeScore == null || fx.awayScore == null) return t('match.fixtures.versus')
  return `${fx.homeScore} - ${fx.awayScore}`
}

function dateLabel(date: string | null): string {
  if (!date) return t('match.fixtures.date_tbd')
  return formatDate(date)
}

function venueLabel(venue: string | null): string {
  return venue && venue.trim() !== '' ? venue : t('match.fixtures.venue_tbd')
}

const isEmpty = computed(() => props.matchdays.every(md => md.groups.length === 0))
</script>

<template>
  <DashboardEmptyState
    v-if="isEmpty"
    icon="pi pi-calendar-times"
    :message="t('match.fixtures.empty')"
  />

  <div v-else class="space-y-8" data-testid="tournament-matchday-results">
    <!-- 節（matchday）見出し -->
    <section
      v-for="md in matchdays"
      :key="`md-${md.key}`"
      class="space-y-3"
    >
      <component :is="headingTag" class="flex items-center gap-2 border-b border-surface-200 pb-1 text-base font-semibold dark:border-surface-700">
        <span>{{ md.title }}</span>
        <span v-if="md.subtitle" class="text-sm font-normal text-surface-500">{{ md.subtitle }}</span>
      </component>

      <!-- 会場・日付グループ -->
      <div
        v-for="grp in md.groups"
        :key="`${md.key}-${grp.key}`"
        class="rounded-lg border border-surface-200 dark:border-surface-700"
      >
        <div class="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-t-lg bg-surface-50 px-3 py-2 text-sm dark:bg-surface-800">
          <span class="flex items-center gap-1 font-medium">
            <i class="pi pi-map-marker text-surface-400" />
            {{ venueLabel(grp.venue) }}
          </span>
          <span class="flex items-center gap-1 text-surface-500">
            <i class="pi pi-calendar text-surface-400" />
            {{ dateLabel(grp.date) }}
          </span>
        </div>

        <!-- fixture カード -->
        <ul class="divide-y divide-surface-100 dark:divide-surface-700">
          <!--
            対戦カード: ホーム | 得点（未戦は対戦の区切り）| アウェイ の 3 列。名前は切り詰めず折り返して全文を出す
            （スマホ幅で両チームが「CMP1827公…」と同じに見えないように。CMP-261216-1827 アリシゼーション）。
            状態の札と操作は、スマホ幅（md 未満）では名前の下の行の右端へ回す。札が名前の横に並ぶと名前の幅が削られ、
            390px 幅で名前が3行に割れた（確認アリシゼーション F）。md 以上は幅が足りれば横に並べる。
          -->
          <li
            v-for="fx in grp.fixtures"
            :key="`fx-${fx.id}`"
            class="flex flex-wrap items-center gap-x-3 gap-y-2 px-3 py-2.5"
          >
            <div class="grid min-w-0 flex-1 basis-full grid-cols-[minmax(0,1fr)_auto_minmax(0,1fr)] items-center gap-2 md:basis-64" data-testid="fixture-teams">
              <NuxtLink v-if="fx.homeHref" :to="fx.homeHref" class="inline-flex items-center justify-end break-words max-md:min-h-11 text-right font-medium text-primary hover:underline" data-testid="fixture-team-name">
                <!-- inline-flex の中の文字は折り返し位置が最小幅に数えられないので、span で包んで長い英字名もセル内で折り返す -->
                <span class="min-w-0 break-words [overflow-wrap:anywhere]">{{ fx.homeName }}</span>
              </NuxtLink>
              <span v-else class="break-words text-right font-medium" data-testid="fixture-team-name">{{ fx.homeName }}</span>
              <span class="whitespace-nowrap text-center text-sm tabular-nums text-surface-500" data-testid="fixture-score">{{ scoreText(fx) }}</span>
              <NuxtLink v-if="fx.awayHref" :to="fx.awayHref" class="inline-flex items-center break-words max-md:min-h-11 font-medium text-primary hover:underline" data-testid="fixture-team-name">
                <span class="min-w-0 break-words [overflow-wrap:anywhere]">{{ fx.awayName }}</span>
              </NuxtLink>
              <span v-else class="break-words font-medium" data-testid="fixture-team-name">{{ fx.awayName }}</span>
            </div>
            <div class="ml-auto flex shrink-0 items-center gap-2">
              <Tag
                :value="statusLabel(fx)"
                :severity="statusSeverityOf(fx)"
                rounded
                data-testid="fixture-status"
              />
              <slot name="actions" :fixture="fx" />
            </div>
          </li>
        </ul>
      </div>
    </section>
  </div>
</template>
