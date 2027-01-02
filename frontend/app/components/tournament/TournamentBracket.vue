<script setup lang="ts">
/**
 * F08.7 大会のトーナメント表（回戦ごとの列。公開の大会詳細で使う。CMP-261216-1827）。
 *
 * 列は `bracketRoundsFromPublic`（utils/tournamentView.ts）で作って渡す。勝者（結果のある試合だけ）を太字、BYE・未確定の枠は未定と出す。
 * 列は空いた幅に伸ばし（最小 14rem・最大 24rem）、チーム名は切り詰めず折り返して全文を出す（CMP-261216-1827 アリシゼーション）。
 * 列が多いときは自分の枠の中で横スクロールする（390px 幅でページ全体を横に伸ばさない。§3b）。
 */
import type { BracketMatchView, BracketRoundView } from '~/utils/tournamentView'

defineProps<{
  rounds: BracketRoundView[]
}>()

function score(v: number | null): string {
  return v == null ? '' : String(v)
}

function slotClass(m: BracketMatchView, home: boolean): string {
  return (home ? m.homeWon : m.awayWon) ? 'font-semibold' : 'text-surface-600 dark:text-surface-300'
}

const { t } = useI18n()
</script>

<template>
  <DashboardEmptyState
    v-if="rounds.length === 0"
    icon="pi pi-sitemap"
    :message="t('tournament.publicPage.bracketEmpty')"
  />
  <div v-else class="overflow-x-auto" data-testid="tournament-bracket">
    <ol class="flex gap-4 pb-2">
      <li
        v-for="round in rounds"
        :key="`round-${round.key}`"
        class="flex min-w-56 max-w-sm flex-1 shrink-0 basis-56 flex-col gap-3"
        data-testid="tournament-bracket-round"
      >
        <h3 class="border-b border-surface-200 pb-1 text-sm font-semibold dark:border-surface-700">
          {{ round.title }}
        </h3>
        <ul class="flex flex-1 flex-col justify-around gap-3">
          <li
            v-for="m in round.matches"
            :key="`bm-${m.id}`"
            class="field-bordered rounded-lg text-sm"
            data-testid="tournament-bracket-match"
          >
            <div class="flex items-start justify-between gap-2 border-b border-surface-100 px-3 py-1.5 dark:border-surface-700">
              <span class="min-w-0 break-words" :class="slotClass(m, true)" data-testid="bracket-team-name">{{ m.homeName }}</span>
              <span class="shrink-0 tabular-nums" :class="slotClass(m, true)">{{ score(m.homeScore) }}</span>
            </div>
            <div class="flex items-start justify-between gap-2 px-3 py-1.5">
              <span class="min-w-0 break-words" :class="slotClass(m, false)" data-testid="bracket-team-name">{{ m.awayName }}</span>
              <span class="shrink-0 tabular-nums" :class="slotClass(m, false)">{{ score(m.awayScore) }}</span>
            </div>
          </li>
        </ul>
      </li>
    </ol>
  </div>
</template>
