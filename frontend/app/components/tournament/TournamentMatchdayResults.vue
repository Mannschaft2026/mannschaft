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

function statusLabel(status: string | null): string {
  if (!status) return ''
  return t(`match.fixtures.status.${status}`)
}

function statusSeverityOf(status: string | null): string {
  if (!status) return 'secondary'
  return statusSeverity[status] ?? 'secondary'
}

function scoreText(fx: FixtureRowView): string {
  if (fx.homeScore == null || fx.awayScore == null) return t('match.fixtures.no_score')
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
          <li
            v-for="fx in grp.fixtures"
            :key="`fx-${fx.id}`"
            class="flex flex-wrap items-center gap-2 px-3 py-2.5"
          >
            <div class="flex min-w-0 flex-1 items-center gap-2">
              <NuxtLink v-if="fx.homeHref" :to="fx.homeHref" class="truncate font-medium text-primary hover:underline">{{ fx.homeName }}</NuxtLink>
              <span v-else class="truncate font-medium">{{ fx.homeName }}</span>
              <span class="shrink-0 text-sm text-surface-400">{{ scoreText(fx) }}</span>
              <NuxtLink v-if="fx.awayHref" :to="fx.awayHref" class="truncate font-medium text-primary hover:underline">{{ fx.awayName }}</NuxtLink>
              <span v-else class="truncate font-medium">{{ fx.awayName }}</span>
            </div>
            <Tag
              :value="statusLabel(fx.status)"
              :severity="statusSeverityOf(fx.status)"
              rounded
              class="shrink-0"
            />
            <slot name="actions" :fixture="fx" />
          </li>
        </ul>
      </div>
    </section>
  </div>
</template>
