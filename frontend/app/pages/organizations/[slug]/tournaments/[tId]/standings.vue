<script setup lang="ts">
/**
 * F08.7 順位UI Wave1: 大会順位表ページ（ディビジョンタブ切替）。
 *
 * ルート `[id]`=組織 publicId / `[tId]`=tournamentId。
 * ディビジョンごとに getStandings を取得し、順位 / チーム / 試合数 / 勝分敗 /
 * 得失点差 / 勝点 / 直近フォーム を表示する。
 *
 * 可視性: 不可視大会は Wave0 BE が 404 を返す。FE は握り潰さず共通の「見つかりません」（CMP-261125-1108）へ置き換える。
 * 再計算（recalculate）は書込系のため org 管理者（ADMIN/DEPUTY_ADMIN）のみ表示する。
 */
import type {
  TournamentResponse,
  TournamentDivision,
  TournamentStanding,
} from '~/types/tournament'
import { downloadBlob } from '~/utils/downloadBlob'
import { standingRowsFromLegacy } from '~/utils/tournamentView'

definePageMeta({ layout: 'organization', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const orgId = String(route.params.slug)
const tId = Number(route.params.tId)

const { getTournament, getDivisions } = useTournamentApi()
const { getStandings, getStandingsPdf, recalculateStandings } = useTournamentBracket()
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('organization', orgId)

const tournament = ref<TournamentResponse | null>(null)
const divisions = ref<TournamentDivision[]>([])
const activeDivisionId = ref<number | null>(null)

const loading = ref(true)
/** 'error' = 取得失敗（403/404 は共通の見つかりません表示へ） */
const loadError = ref<'error' | null>(null)

const standingsMap = ref<Record<number, TournamentStanding[]>>({})
const standingsLoading = ref<Record<number, boolean>>({})
const recalculating = ref(false)
const downloadingPdf = ref(false)

const activeStandings = computed<TournamentStanding[]>(() =>
  activeDivisionId.value != null ? (standingsMap.value[activeDivisionId.value] ?? []) : [],
)

// セット制大会か（順位表に勝セット/敗セット列を出すかの出し分け）。
const hasSets = computed(() => tournament.value?.scoring?.hasSets === true)

// 共通部品（components/tournament/TournamentStandingsTable）へ渡す行（従来の表示: 名前・順位 null は「-」、数値 null は 0）。
const activeStandingRows = computed(() => standingRowsFromLegacy(activeStandings.value))

// ===== データ取得 =====

async function loadStandingsForDivision(divId: number) {
  if (standingsMap.value[divId] !== undefined) return
  standingsLoading.value[divId] = true
  try {
    const res = await getStandings(orgId, tId, divId)
    standingsMap.value[divId] = res.data ?? []
  } catch {
    notification.error(t('tournament.standings.loadFailed'))
  } finally {
    standingsLoading.value[divId] = false
  }
}

function onTabChange(divId: number) {
  activeDivisionId.value = divId
  loadStandingsForDivision(divId)
}

async function onRecalculate() {
  if (activeDivisionId.value == null || recalculating.value) return
  const divId = activeDivisionId.value
  recalculating.value = true
  try {
    await recalculateStandings(orgId, tId, divId)
    // 再計算後はキャッシュを破棄して再取得する（divId のエントリを除外して再構築）。
    standingsMap.value = Object.fromEntries(
      Object.entries(standingsMap.value).filter(([k]) => Number(k) !== divId),
    )
    await loadStandingsForDivision(divId)
    notification.success(t('tournament.standings.recalculated'))
  } catch {
    notification.error(t('tournament.standings.recalculateFailed'))
  } finally {
    recalculating.value = false
  }
}

async function onDownloadPdf() {
  if (activeDivisionId.value == null || downloadingPdf.value) return
  const divId = activeDivisionId.value
  downloadingPdf.value = true
  try {
    const blob = await getStandingsPdf(orgId, tId, divId)
    downloadBlob(blob, `standings-${tId}-${divId}.pdf`)
  } catch {
    notification.error(t('tournament.standings.pdfFailed'))
  } finally {
    downloadingPdf.value = false
  }
}

async function load() {
  loading.value = true
  loadError.value = null
  try {
    await loadPermissions()
    const [tRes, divRes] = await Promise.all([
      getTournament(orgId, tId),
      getDivisions(orgId, tId),
    ])
    tournament.value = tRes.data
    divisions.value = divRes.data ?? []
    if (divisions.value.length > 0) {
      const first = divisions.value[0]!
      activeDivisionId.value = first.id
      await loadStandingsForDivision(first.id)
    }
  } catch (e) {
    // 非所属・権限なし・不可視大会（403/404）は共通の「見つかりません」へ（CMP-261125-1108）
    if (markIfDenied(e)) return
    loadError.value = 'error'
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between gap-3">
      <BackButton :to="`/organizations/${orgId}/tournaments/${tId}`" :label="$t('tournament.standings.back')" />
    </div>

    <h1 class="mb-4 text-xl font-bold">
      {{ tournament?.content?.name ?? '' }}
      <span class="ml-1 text-base font-normal text-surface-500">{{ $t('tournament.standings.title') }}</span>
    </h1>

    <PageLoading v-if="loading" size="40px" />

    <DashboardEmptyState
      v-else-if="loadError === 'error'"
      icon="pi pi-exclamation-triangle"
      :message="$t('tournament.standings.loadFailed')"
    />

    <DashboardEmptyState
      v-else-if="divisions.length === 0"
      icon="pi pi-sitemap"
      :message="$t('tournament.standings.noDivisions')"
    />

    <template v-else>
      <Tabs
        v-if="activeDivisionId != null"
        :value="activeDivisionId"
        @update:value="onTabChange($event as number)"
      >
        <TabList>
          <Tab v-for="div in divisions" :key="div.id" :value="div.id">
            {{ div.name }}
          </Tab>
        </TabList>

        <TabPanels>
          <TabPanel v-for="div in divisions" :key="div.id" :value="div.id">
            <div class="mb-3 mt-2 flex items-center justify-end gap-2">
              <Button
                :label="$t('tournament.standings.downloadPdf')"
                icon="pi pi-file-pdf"
                size="small"
                outlined
                severity="secondary"
                :loading="downloadingPdf"
                data-testid="standings-pdf-button"
                @click="onDownloadPdf"
              />
              <Button
                v-if="isAdminOrDeputy"
                :label="$t('tournament.standings.recalculate')"
                icon="pi pi-refresh"
                size="small"
                outlined
                :loading="recalculating"
                data-testid="standings-recalculate-button"
                @click="onRecalculate"
              />
            </div>

            <PageLoading v-if="standingsLoading[div.id]" size="32px" />
            <template v-else>
              <TournamentStandingsTable :rows="activeStandingRows" :has-sets="hasSets" />
            </template>
          </TabPanel>
        </TabPanels>
      </Tabs>
    </template>
  </div>
</template>
