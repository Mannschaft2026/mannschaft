<script setup lang="ts">
/**
 * F08.7 大会の順位表（ログイン後の順位表ページと公開の大会詳細で共用。CMP-261216-1827）。
 *
 * 行は表示に要る最小の形（`StandingRowView`）で受ける。DTO からの写像は `utils/tournamentView.ts`。
 * 値が無いときの表示は `placeholder`（ログイン後は従来どおり「-」、公開ページは「—」）。
 *
 * スマホ幅（360px）で見出しが1文字ずつ縦に折れないよう、数値の列の見出しは略記にして折り返さない。略記には正式名を
 * abbr の title と読み上げ用の全文で持たせ、表の下の凡例にも出す（タッチ端末では title が見えないため）。
 * 表が横にはみ出すときは表の中で横に送り、順位とチーム名の列は固定して残す（CMP-261216-1827 アリシゼーション）。
 */
import type { StandingRowView } from '~/utils/tournamentView'

const props = withDefaults(defineProps<{
  rows: StandingRowView[]
  /** セット制大会（勝セット/敗セット列を出す）。 */
  hasSets?: boolean
  placeholder?: string
}>(), {
  hasSets: false,
  placeholder: '-',
})

function show(v: number | string | null | undefined): string | number {
  return v ?? props.placeholder
}

/** 直近フォーム文字列（例 "WWLDW"）を1文字ずつ配列化（Tag 表示用）。 */
function formChars(form: string | null | undefined): string[] {
  if (!form) return []
  return form.split('')
}

function formSeverity(c: string): string {
  switch (c.toUpperCase()) {
    case 'W':
      return 'success'
    case 'D':
      return 'warn'
    case 'L':
      return 'danger'
    default:
      return 'secondary'
  }
}

const { t } = useI18n()

/** 略記で出す列（見出しは略記、abbr の title・読み上げ・凡例は正式名）。 */
type StatColumn = 'played' | 'winDrawLoss' | 'goalDiff' | 'setsWonLost' | 'points' | 'form'

function shortLabel(col: StatColumn): string {
  return t(`tournament.standings.short.${col}`)
}

function fullLabel(col: StatColumn): string {
  return t(`tournament.standings.full.${col}`)
}

/** 凡例に並べる略記（セット制でなければセット列は出さない）。 */
const legendColumns = computed((): StatColumn[] => (
  ['played', 'winDrawLoss', 'goalDiff', ...(props.hasSets ? ['setsWonLost' as const] : []), 'points', 'form']
))

/** 直近フォームの文字（BE が返す W/D/L。どの言語でも英字のまま）。 */
const FORM_LETTERS = ['W', 'D', 'L'] as const
</script>

<template>
  <DashboardEmptyState
    v-if="rows.length === 0"
    icon="pi pi-list"
    :message="t('tournament.standings.empty')"
  />
  <div v-else class="space-y-2">
    <DataTable
      :value="rows"
      data-key="key"
      class="text-sm"
      striped-rows
      scrollable
      data-testid="standings-table"
    >
      <Column frozen header-class="whitespace-nowrap" body-class="whitespace-nowrap" style="width: 3rem">
        <template #header>
          {{ t('tournament.standings.rank') }}
        </template>
        <template #body="{ data }">
          {{ show(data.rank) }}
        </template>
      </Column>
      <Column
        frozen
        header-class="whitespace-nowrap !border-r border-surface-200 dark:border-surface-700"
        body-class="break-words !border-r border-surface-200 dark:border-surface-700"
        style="min-width: 8rem; max-width: 12rem"
      >
        <template #header>
          {{ t('tournament.standings.team') }}
        </template>
        <template #body="{ data }">
          <NuxtLink
            v-if="data.teamHref && data.teamName"
            :to="data.teamHref"
            class="text-primary hover:underline"
          >
            {{ data.teamName }}
          </NuxtLink>
          <template v-else>
            {{ show(data.teamName) }}
          </template>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" body-class="whitespace-nowrap tabular-nums">
        <template #header>
          <abbr :title="fullLabel('played')" class="no-underline"><span aria-hidden="true">{{ shortLabel('played') }}</span><span class="sr-only">{{ fullLabel('played') }}</span></abbr>
        </template>
        <template #body="{ data }">
          {{ show(data.played) }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" body-class="whitespace-nowrap tabular-nums">
        <template #header>
          <abbr :title="fullLabel('winDrawLoss')" class="no-underline"><span aria-hidden="true">{{ shortLabel('winDrawLoss') }}</span><span class="sr-only">{{ fullLabel('winDrawLoss') }}</span></abbr>
        </template>
        <template #body="{ data }">
          {{ show(data.wins) }}/{{ show(data.draws) }}/{{ show(data.losses) }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" body-class="whitespace-nowrap tabular-nums">
        <template #header>
          <abbr :title="fullLabel('goalDiff')" class="no-underline"><span aria-hidden="true">{{ shortLabel('goalDiff') }}</span><span class="sr-only">{{ fullLabel('goalDiff') }}</span></abbr>
        </template>
        <template #body="{ data }">
          {{ show(data.scoreDifference) }}
        </template>
      </Column>
      <!-- セット制大会のみ: 勝セット/敗セット -->
      <Column v-if="hasSets" header-class="whitespace-nowrap" body-class="whitespace-nowrap tabular-nums">
        <template #header>
          <abbr :title="fullLabel('setsWonLost')" class="no-underline"><span aria-hidden="true">{{ shortLabel('setsWonLost') }}</span><span class="sr-only">{{ fullLabel('setsWonLost') }}</span></abbr>
        </template>
        <template #body="{ data }">
          {{ show(data.setsWon) }}/{{ show(data.setsLost) }}
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" body-class="whitespace-nowrap tabular-nums">
        <template #header>
          <abbr :title="fullLabel('points')" class="no-underline"><span aria-hidden="true">{{ shortLabel('points') }}</span><span class="sr-only">{{ fullLabel('points') }}</span></abbr>
        </template>
        <template #body="{ data }">
          <span class="font-semibold">{{ show(data.points) }}</span>
        </template>
      </Column>
      <Column header-class="whitespace-nowrap" body-class="whitespace-nowrap">
        <template #header>
          <abbr :title="fullLabel('form')" class="no-underline"><span aria-hidden="true">{{ shortLabel('form') }}</span><span class="sr-only">{{ fullLabel('form') }}</span></abbr>
        </template>
        <template #body="{ data }">
          <div class="flex gap-1">
            <Tag
              v-for="(c, i) in formChars(data.form)"
              :key="i"
              :value="c"
              :severity="formSeverity(c)"
              rounded
              class="!px-1.5 !py-0 !text-xs"
            />
            <span v-if="formChars(data.form).length === 0" class="text-surface-400">{{ placeholder }}</span>
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- 略記の凡例（タッチ端末では abbr の title が見えないので、意味を文字で出す） -->
    <dl
      class="flex flex-wrap gap-x-3 gap-y-1 text-xs text-surface-500"
      :aria-label="t('tournament.standings.legendLabel')"
      data-testid="standings-legend"
    >
      <div v-for="col in legendColumns" :key="col" class="flex gap-1">
        <dt>{{ shortLabel(col) }}:</dt>
        <dd>{{ fullLabel(col) }}</dd>
      </div>
      <div v-for="c in FORM_LETTERS" :key="c" class="flex gap-1">
        <dt>{{ c }}:</dt>
        <dd>{{ t(`tournament.standings.formLetter.${c}`) }}</dd>
      </div>
    </dl>
  </div>
</template>
