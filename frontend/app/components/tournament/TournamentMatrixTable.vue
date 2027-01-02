<script setup lang="ts">
/**
 * F08.7 大会の対戦マトリクス（総当たり表。ログイン後のマトリクスページと公開の大会詳細で共用。CMP-261216-1827）。
 *
 * 行=home・列=away・セル=スコア。グリッドは `buildMatrixGrid`（utils/tournamentStandings.ts）で作って渡す。
 * チーム名が無いときは「—」（公開ページは写像で「非表示のチーム」にして渡す。「—」は対角の記号と紛れるため）。
 * 横にはみ出すときは `TournamentScrollArea` の案内と右端の影で横に送れることを示す（順位表・トーナメント表と同じ）。
 * 列は名前が短くても潰さない（見出しに最小幅、セルの文言は折り返さない。「未対戦」が1文字ずつ縦に並んだ。確認アリシゼーション B）。
 */
import { matrixCellScoreText, type MatrixGrid, type MatrixGridCell } from '~/utils/tournamentStandings'
import { EMPTY_MARK } from '~/utils/tournamentView'

defineProps<{
  grid: MatrixGrid
  /** セット制大会（セルが全セット得点の合計である旨の注記を出す）。 */
  hasSets?: boolean
}>()

const { t } = useI18n()

function cellText(c: MatrixGridCell): string {
  if (c.isDiagonal) return EMPTY_MARK
  const text = matrixCellScoreText(c.cell)
  return text || t('tournament.matrix.notPlayed')
}
</script>

<template>
  <DashboardEmptyState
    v-if="grid.rows.length === 0"
    icon="pi pi-table"
    :message="t('tournament.matrix.empty')"
  />
  <div v-else>
    <p
      v-if="hasSets"
      class="mb-2 text-xs text-surface-500"
      data-testid="matrix-sets-note"
    >
      {{ t('tournament.matrix.setsNote') }}
    </p>
    <TournamentScrollArea :label="t('tournament.publicPage.matrixHeading')">
      <table class="min-w-full border-collapse text-center text-sm" data-testid="matrix-table">
        <thead>
          <tr>
            <th class="sticky left-0 z-10 border border-surface-200 bg-surface-50 px-2 py-1.5 text-left dark:border-surface-700 dark:bg-surface-800">
              {{ t('tournament.matrix.homeAway') }}
            </th>
            <th
              v-for="col in grid.columns"
              :key="`col-${col.participantId}`"
              class="min-w-24 border border-surface-200 bg-surface-50 px-2 py-1.5 dark:border-surface-700 dark:bg-surface-800"
            >
              {{ col.teamName ?? EMPTY_MARK }}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in grid.rows" :key="`row-${row.participantId}`">
            <th class="sticky left-0 z-10 border border-surface-200 bg-surface-50 px-2 py-1.5 text-left font-medium dark:border-surface-700 dark:bg-surface-800">
              {{ row.teamName ?? EMPTY_MARK }}
            </th>
            <td
              v-for="(c, ci) in row.cells"
              :key="`cell-${row.participantId}-${ci}`"
              class="whitespace-nowrap border border-surface-200 px-2 py-1.5 dark:border-surface-700"
              :class="c.isDiagonal ? 'bg-surface-100 text-surface-400 dark:bg-surface-800' : ''"
            >
              {{ cellText(c) }}
            </td>
          </tr>
        </tbody>
      </table>
    </TournamentScrollArea>
  </div>
</template>
