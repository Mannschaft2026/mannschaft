<script setup lang="ts">
/**
 * F08.7 大会の順位表（ログイン後の順位表ページと公開の大会詳細で共用。CMP-261216-1827）。
 *
 * 行は表示に要る最小の形（`StandingRowView`）で受ける。DTO からの写像は `utils/tournamentView.ts`。
 * 値が無いときの表示は `placeholder`（ログイン後は従来どおり「-」、公開ページは「—」）。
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
</script>

<template>
  <DashboardEmptyState
    v-if="rows.length === 0"
    icon="pi pi-list"
    :message="t('tournament.standings.empty')"
  />
  <div v-else class="overflow-x-auto">
    <DataTable
      :value="rows"
      data-key="key"
      class="text-sm"
      striped-rows
      data-testid="standings-table"
    >
      <Column :header="t('tournament.standings.rank')" style="width: 4rem">
        <template #body="{ data }">
          {{ show(data.rank) }}
        </template>
      </Column>
      <Column :header="t('tournament.standings.team')">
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
      <Column :header="t('tournament.standings.played')" style="width: 4rem">
        <template #body="{ data }">
          {{ show(data.played) }}
        </template>
      </Column>
      <Column :header="t('tournament.standings.winDrawLoss')" style="width: 7rem">
        <template #body="{ data }">
          {{ show(data.wins) }}/{{ show(data.draws) }}/{{ show(data.losses) }}
        </template>
      </Column>
      <Column :header="t('tournament.standings.goalDiff')" style="width: 5rem">
        <template #body="{ data }">
          {{ show(data.scoreDifference) }}
        </template>
      </Column>
      <!-- セット制大会のみ: 勝セット/敗セット -->
      <Column
        v-if="hasSets"
        :header="t('tournament.standings.setsWonLost')"
        style="width: 6rem"
      >
        <template #body="{ data }">
          {{ show(data.setsWon) }}/{{ show(data.setsLost) }}
        </template>
      </Column>
      <Column :header="t('tournament.standings.points')" style="width: 4rem">
        <template #body="{ data }">
          <span class="font-semibold">{{ show(data.points) }}</span>
        </template>
      </Column>
      <Column :header="t('tournament.standings.form')" style="width: 8rem">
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
  </div>
</template>
