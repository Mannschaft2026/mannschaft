<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type {
  TournamentDivision,
  TournamentParticipant,
  EntryMemberSummary,
  TournamentResponse,
} from '~/types/tournament'
import type { OrgTeam } from '~/types/organization'
import {
  TOURNAMENT_VISIBILITY_LEVELS,
  isTournamentVisibility,
  type TournamentVisibility,
} from '~/utils/tournamentStandings'

definePageMeta({ layout: 'organization', middleware: 'auth' })

const { t, locale } = useI18n()
const route = useRoute()
const orgId = String(route.params.slug)
const tId = Number(route.params.tId)

const { isAdminOrDeputy, canManageScope, roleResolved, loadPermissions } = useRoleAccess('organization', orgId)
const { getTournament, getDivisions, getParticipants, getEntrySummary, updateTournament, createDivision, addParticipant } =
  useTournamentApi()
const { getTeamsInOrg } = useOrganizationApi()
const notification = useNotification()

const tournament = ref<TournamentResponse | null>(null)
const loading = ref(true)
// 部門（ディビジョン）は大会 DTO に含まれず別エンドポイント（GET .../divisions）から取得する。
// ID は BE の TournamentDivisionEntity.id（Long）に合わせて number。
const divisions = ref<TournamentDivision[]>([])
const divisionsLoadFailed = ref(false)
const divisionsLoadError = ref<unknown>(undefined)
const activeDivisionId = ref<number | null>(null)

// ディビジョン別の参加チーム・エントリーサマリーをキャッシュ
const participantsMap = ref<Partial<Record<number, TournamentParticipant[]>>>({})
const entrySummaryMap = ref<Partial<Record<number, EntryMemberSummary>>>({})
const participantsLoading = ref<Record<number, boolean>>({})
const participantsLoadError = ref<Partial<Record<number, unknown>>>({})

// エントリーモーダル制御
const selectedParticipant = ref<TournamentParticipant | null>(null)
const selectedDivisionId = ref<number>(0)

// 部門の追加は対象組織の権限が確定した管理者に限る。
const showDivisionDialog = ref(false)
const divisionName = ref('')
const divisionNameError = ref('')
const savingDivision = ref(false)

function openDivisionDialog() {
  divisionNameError.value = ''
  showDivisionDialog.value = true
}

async function saveDivision() {
  if (savingDivision.value || !roleResolved.value || !canManageScope.value) return
  const name = divisionName.value.trim()
  divisionNameError.value = !name
    ? t('required')
    : name.length > 100 ? t('max_length', { max: 100 }) : ''
  if (divisionNameError.value) return
  savingDivision.value = true
  try {
    const { data } = await createDivision(orgId, tId, { name })
    divisions.value = [...divisions.value, data]
    onTabChange(data.id)
    showDivisionDialog.value = false
    divisionName.value = ''
    notification.success(t('common.resume.saved'))
  } catch {
    notification.error(t('common.resume.saveError'))
  } finally {
    savingDivision.value = false
  }
}

// 追加対象は選択中の部門で未参加の加盟チームに限る。
const showParticipantDialog = ref(false)
const participantDivisionId = ref<number | null>(null)
const orgTeams = ref<OrgTeam[]>([])
const selectedTeamId = ref<number | null>(null)
const teamsLoading = ref(false)
const teamsLoadFailed = ref(false)
const savingParticipant = ref(false)
let teamsRequest = 0
const availableTeams = computed(() => {
  const registered = new Set((participantsMap.value[participantDivisionId.value ?? 0] ?? []).map(p => p.teamId))
  return orgTeams.value.filter(team => team.numericId != null && !registered.has(team.numericId))
})

async function loadParticipantTeams() {
  if (!roleResolved.value || !canManageScope.value || !showParticipantDialog.value) return
  const request = ++teamsRequest
  teamsLoading.value = true
  teamsLoadFailed.value = false
  orgTeams.value = []
  try {
    const { data } = await getTeamsInOrg(orgId)
    if (request === teamsRequest && roleResolved.value && canManageScope.value) orgTeams.value = data
  } catch {
    if (request === teamsRequest) teamsLoadFailed.value = true
  } finally {
    if (request === teamsRequest) teamsLoading.value = false
  }
}

function openParticipantDialog(divId: number) {
  if (savingParticipant.value || !roleResolved.value || !canManageScope.value || participantsMap.value[divId] === undefined) return
  participantDivisionId.value = divId
  selectedTeamId.value = null
  showParticipantDialog.value = true
  loadParticipantTeams()
}

async function saveParticipant() {
  const divId = participantDivisionId.value
  const teamId = selectedTeamId.value
  if (savingParticipant.value || !roleResolved.value || !canManageScope.value || !showParticipantDialog.value ||
      divId == null || divId !== activeDivisionId.value || teamId == null || teamsLoading.value || teamsLoadFailed.value ||
      !availableTeams.value.some(team => team.numericId === teamId)) return
  savingParticipant.value = true
  try {
    await addParticipant(orgId, tId, divId, { teamId })
    showParticipantDialog.value = false
    participantsMap.value[divId] = undefined
    if (await loadParticipantsForDivision(divId)) notification.success(t('common.resume.saved'))
  } catch {
    notification.error(t('common.resume.saveError'))
  } finally {
    savingParticipant.value = false
  }
}

// ===== ステータス表示ヘルパー =====

const STATUS_VALUES = ['DRAFT', 'OPEN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'ARCHIVED']
const FORMAT_VALUES = ['LEAGUE', 'KNOCKOUT', 'GROUP_KNOCKOUT']

function getStatusLabel(s: string): string {
  return STATUS_VALUES.includes(s) ? t(`tournament.status.${s}`) : s
}

function getStatusClass(s: string): string {
  const map: Record<string, string> = {
    DRAFT: 'bg-surface-100 text-surface-600',
    OPEN: 'bg-green-100 text-green-700',
    IN_PROGRESS: 'bg-blue-100 text-blue-700',
    COMPLETED: 'bg-purple-100 text-purple-700',
    CANCELLED: 'bg-red-100 text-red-600',
    ARCHIVED: 'bg-surface-200 text-surface-500',
  }
  return map[s] ?? 'bg-surface-100'
}

function getFormatLabel(f: string): string {
  return FORMAT_VALUES.includes(f) ? t(`tournament.formats.${f}`) : f
}

// ===== エントリーサマリー =====

function getEntryCount(divId: number, participantId: number): string {
  const summary = entrySummaryMap.value[divId]
  if (!summary) return '-'
  const item = summary.summary.find(s => s.participantId === participantId)
  return t('tournament.detail.entryCountValue', { count: item?.entryCount ?? 0 })
}

// ===== データ取得 =====

async function loadParticipantsForDivision(divId: number) {
  if (participantsMap.value[divId] !== undefined) return true
  if (participantsLoading.value[divId]) return false
  participantsLoading.value[divId] = true
  participantsLoadError.value[divId] = undefined
  try {
    const res = await getParticipants(orgId, tId, divId)
    participantsMap.value[divId] = res.data
    // 管理者のみエントリーサマリーを取得
    if (isAdminOrDeputy.value) {
      const { data: summary } = await getEntrySummary(orgId, tId, divId)
      entrySummaryMap.value[divId] = summary
    }
    return true
  } catch (e) {
    participantsMap.value[divId] = undefined
    entrySummaryMap.value[divId] = undefined
    participantsLoadError.value[divId] = e ?? new Error('participants load failed')
    notification.error(t('tournament.detail.participantsLoadError'))
    return false
  } finally {
    participantsLoading.value[divId] = false
  }
}

function onTabChange(divId: number) {
  if (activeDivisionId.value !== divId) {
    ++teamsRequest
    showParticipantDialog.value = false
    orgTeams.value = []
    selectedTeamId.value = null
    teamsLoading.value = false
  }
  activeDivisionId.value = divId
  loadParticipantsForDivision(divId)
}

function openEntryModal(participant: TournamentParticipant, divId: number) {
  selectedParticipant.value = participant
  selectedDivisionId.value = divId
}

async function onEntrySaved() {
  // 保存後はサマリーを再取得して表示を更新
  const divId = selectedDivisionId.value
  if (divId && isAdminOrDeputy.value) {
    try {
      const { data: summary } = await getEntrySummary(orgId, tId, divId)
      entrySummaryMap.value[divId] = summary
    } catch {
      // サマリー更新失敗はサイレントで続行
    }
  }
}

// ===== 可視性設定（org 管理者のみ） =====

const showVisibilityDialog = ref(false)
const savingVisibility = ref(false)
const visibilityForm = ref<TournamentVisibility>('PUBLIC')

/** 可視性 6 レベルのセレクタ選択肢（ラベル＋説明は i18n）。 */
const visibilityOptions = computed(() =>
  TOURNAMENT_VISIBILITY_LEVELS.map((level) => ({
    value: level,
    label: t(`tournament.visibility.levels.${level}.label`),
    description: t(`tournament.visibility.levels.${level}.description`),
  })),
)

function openVisibilityDialog() {
  const current = tournament.value?.structure?.visibility
  visibilityForm.value = isTournamentVisibility(current) ? current : 'PUBLIC'
  showVisibilityDialog.value = true
}

async function saveVisibility() {
  if (savingVisibility.value) return
  const version = tournament.value?.audit?.version
  if (version == null) {
    notification.error(t('tournament.visibility.saveFailed'))
    return
  }
  savingVisibility.value = true
  try {
    await updateTournament(orgId, tId, {
      visibility: visibilityForm.value,
      version,
    })
    // 楽観ロックの version を更新するため大会情報を再取得する。
    const res = await getTournament(orgId, tId)
    tournament.value = res.data
    notification.success(t('tournament.visibility.saved'))
    showVisibilityDialog.value = false
  } catch {
    notification.error(t('tournament.visibility.saveFailed'))
  } finally {
    savingVisibility.value = false
  }
}

/** 部門一覧を取得して先頭部門を初期選択する。初回取得と画面内の再試行で共通。 */
async function loadDivisions() {
  divisionsLoadFailed.value = false
  divisionsLoadError.value = undefined
  try {
    const divRes = await getDivisions(orgId, tId)
    divisions.value = divRes.data
    // 先頭の部門を初期選択し、参加チームとエントリーサマリーを取得する
    const first = divisions.value[0]
    if (first) onTabChange(first.id)
  } catch (e) {
    divisionsLoadFailed.value = true
    divisionsLoadError.value = e
    notification.error(t('tournament.detail.divisionsLoadError'))
  }
}

onMounted(async () => {
  try {
    await loadPermissions()
    const res = await getTournament(orgId, tId)
    tournament.value = res.data
  } catch {
    notification.error(t('tournament.detail.loadError'))
    loading.value = false
    return
  }
  await loadDivisions()
  loading.value = false
})
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2 sm:gap-3">
      <BackButton :to="`/organizations/${orgId}/tournaments`" :label="t('tournament.detail.backToList')" />
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/standings`"
        class="ml-auto flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary"
      >
        <i class="pi pi-list" />
        {{ $t('tournament.standings.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/rankings`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary"
      >
        <i class="pi pi-chart-bar" />
        {{ $t('tournament.rankings.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/matrix`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary"
      >
        <i class="pi pi-table" />
        {{ $t('tournament.matrix.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/fixtures`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary"
      >
        <i class="pi pi-sitemap" />
        {{ $t('match.fixtures.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/rosters`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary"
      >
        <i class="pi pi-list-check" />
        {{ $t('tournament.roster.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/communication`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition-colors hover:bg-surface-100"
      >
        <i class="pi pi-comments text-sm" />
        {{ t('tournament.communication.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/submissions`"
        class="flex items-center gap-1 rounded-lg border border-surface-200 px-3 py-1.5 text-xs font-medium text-surface-600 transition hover:border-primary-400 hover:text-primary-600"
      >
        <i class="pi pi-file-edit text-xs" />
        {{ $t('tournament.submission.nav_link') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/files`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-200 bg-surface-0 px-3 py-1.5 text-sm text-surface-600 transition-colors hover:bg-surface-100"
      >
        <i class="pi pi-folder text-amber-500" />
        {{ $t('tournament.files.title') }}
      </NuxtLink>
      <NuxtLink
        :to="`/organizations/${orgId}/tournaments/${tId}/fees`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary-600"
      >
        <i class="pi pi-money-bill text-sm" />
        <span>{{ $t('tournament.fees.title') }}</span>
      </NuxtLink>
      <NuxtLink
        v-if="isAdminOrDeputy"
        :to="`/organizations/${orgId}/tournaments/${tId}/score-entry`"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary-600"
        data-testid="score-entry-nav-link"
      >
        <i class="pi pi-pencil text-sm" />
        <span>{{ $t('tournament.scoreEntry.navLink') }}</span>
      </NuxtLink>
      <button
        v-if="isAdminOrDeputy"
        type="button"
        class="flex items-center gap-1.5 rounded-lg border border-surface-300 px-3 py-1.5 text-sm text-surface-600 transition hover:border-primary-400 hover:text-primary-600"
        data-testid="visibility-settings-button"
        @click="openVisibilityDialog"
      >
        <i class="pi pi-eye text-sm" />
        <span>{{ $t('tournament.visibility.title') }}</span>
      </button>
    </div>

    <PageLoading v-if="loading" size="40px" />
    <template v-else-if="tournament">
      <!-- ヘッダー -->
      <div class="mb-6">
        <div class="mb-1 flex flex-wrap items-center gap-2">
          <span
            :class="getStatusClass(tournament.structure?.status ?? '')"
            class="rounded px-2 py-0.5 text-xs font-medium"
          >
            {{ getStatusLabel(tournament.structure?.status ?? '') }}
          </span>
          <TournamentOpenButton :org-id="orgId" :tournament-id="tId" :tournament="tournament" :role-resolved="roleResolved" :can-manage-scope="canManageScope" @updated="tournament = $event" />
          <span class="rounded bg-surface-100 px-1.5 py-0.5 text-xs">
            {{ getFormatLabel(tournament.content?.format ?? '') }}
          </span>
        </div>
        <h1 class="text-xl font-bold" data-testid="tournament-detail-title">
          {{ tournament.content?.name }}
        </h1>
        <div class="mt-1 flex flex-wrap items-center gap-3 text-sm text-surface-500">
          <span v-if="tournament.content?.season">{{ tournament.content.season }}</span>
          <span v-if="tournament.content?.startDate || tournament.content?.endDate">
            <template v-if="tournament.content?.startDate">{{ formatNumericLocalDate(tournament.content.startDate, locale) }}</template>
            <template v-if="tournament.content?.startDate && tournament.content?.endDate">〜</template>
            <template v-if="tournament.content?.endDate">{{ formatNumericLocalDate(tournament.content.endDate, locale) }}</template>
          </span>
        </div>
        <p v-if="tournament.content?.description" class="mt-2 text-sm text-surface-600">
          {{ tournament.content.description }}
        </p>
      </div>

      <Button
        v-if="roleResolved && canManageScope && !divisionsLoadFailed"
        :label="`${t('tournament.communication.division_space')} ${t('common.resume.addRow')}`"
        icon="pi pi-plus"
        class="mb-4"
        data-testid="division-create-open"
        @click="openDivisionDialog"
      />

      <!-- 部門一覧の取得に失敗した場合は空表示ではなくエラーを出す -->
      <DashboardErrorState
        v-if="divisionsLoadFailed"
        :error="divisionsLoadError"
        :message="t('tournament.detail.divisionsLoadError')"
        testid="tournament-divisions-error"
        @retry="loadDivisions"
      />

      <!-- 部門が 0 件 -->
      <DashboardEmptyState
        v-else-if="divisions.length === 0"
        icon="pi pi-sitemap"
        :message="t('tournament.detail.noDivisions')"
      />

      <!-- ディビジョンタブ（部門ごとに 1 タブ） -->
      <Tabs
        v-else
        :value="activeDivisionId ?? divisions[0]!.id"
        @update:value="onTabChange(Number($event))"
      >
        <TabList>
          <Tab
            v-for="div in divisions"
            :key="div.id"
            :value="div.id"
            :data-testid="`tournament-division-tab-${div.id}`"
          >
            {{ div.name }}
          </Tab>
        </TabList>

        <TabPanels>
          <TabPanel v-for="div in divisions" :key="div.id" :value="div.id">
            <div class="mt-4">
              <Button
                v-if="roleResolved && canManageScope && activeDivisionId === div.id && !participantsLoading[div.id] && participantsMap[div.id] !== undefined"
                :label="`${t('tournament.detail.teamName')} ${t('common.resume.addRow')}`"
                class="mb-4" data-testid="participant-add-open" @click="openParticipantDialog(div.id)"
              />
              <PageLoading v-if="participantsLoading[div.id]" size="32px" />
              <DashboardErrorState v-else-if="participantsLoadError[div.id]"
                :error="participantsLoadError[div.id]" :message="t('tournament.detail.participantsLoadError')"
                :testid="`participant-load-error-${div.id}`" @retry="loadParticipantsForDivision(div.id)" />
              <template v-else>
                <DashboardEmptyState
                  v-if="!participantsMap[div.id] || participantsMap[div.id]!.length === 0"
                  icon="pi pi-users"
                  :message="t('tournament.detail.noParticipants')"
                />
                <DataTable
                  v-else
                  :value="participantsMap[div.id]"
                  class="text-sm"
                  striped-rows
                >
                  <Column field="teamName" :header="t('tournament.detail.teamName')" />
                  <Column :header="t('tournament.detail.entryCount')">
                    <template #body="{ data }">
                      {{ getEntryCount(div.id, data.id) }}
                    </template>
                  </Column>
                  <Column v-if="isAdminOrDeputy" :header="t('tournament.detail.actions')" style="width: 8rem">
                    <template #body="{ data }">
                      <Button
                        :label="t('tournament.detail.manageEntry')"
                        icon="pi pi-list"
                        size="small"
                        text
                        @click="openEntryModal(data, div.id)"
                      />
                    </template>
                  </Column>
                </DataTable>
              </template>
            </div>
          </TabPanel>
        </TabPanels>
      </Tabs>
    </template>

    <Dialog
      v-if="roleResolved && canManageScope"
      v-model:visible="showDivisionDialog"
      modal
      :header="`${t('tournament.communication.division_space')} ${t('common.resume.addRow')}`"
      :closable="!savingDivision"
      :close-on-escape="!savingDivision"
      :dismissable-mask="false"
    >
      <form @submit.prevent="saveDivision">
        <label for="division-name">{{ t('tournament.entry.name') }}</label>
        <InputText id="division-name" v-model="divisionName" data-testid="division-name" :maxlength="100" :disabled="savingDivision" :invalid="!!divisionNameError" class="w-full" />
        <small v-if="divisionNameError" class="text-red-500" role="alert">{{ divisionNameError }}</small>
        <div class="mt-4 flex justify-end gap-2">
          <Button type="button" :label="t('common.cancel')" text :disabled="savingDivision" @click="showDivisionDialog = false" />
          <Button type="submit" :label="t('common.resume.addRow')" :loading="savingDivision" :disabled="savingDivision" data-testid="division-create-submit" />
        </div>
      </form>
    </Dialog>

    <Dialog v-if="roleResolved && canManageScope" v-model:visible="showParticipantDialog" modal
      :header="`${t('tournament.detail.teamName')} ${t('common.resume.addRow')}`"
      :closable="!savingParticipant" :close-on-escape="!savingParticipant" :dismissable-mask="false">
      <form data-testid="participant-add-form" @submit.prevent="saveParticipant">
        <PageLoading v-if="teamsLoading" size="32px" />
        <div v-else-if="teamsLoadFailed">
          <p role="alert">{{ t('tournament.detail.participantsLoadError') }}</p>
          <Button type="button" :label="t('loadErrorState.retry')" data-testid="participant-teams-retry" @click="loadParticipantTeams" />
        </div>
        <template v-else>
          <p v-if="availableTeams.length === 0" data-testid="participant-teams-empty">{{ t('teamHub.noSearchResults') }}</p>
          <label for="participant-team">{{ t('tournament.detail.teamName') }}</label>
          <select id="participant-team" v-model="selectedTeamId" data-testid="participant-team" :disabled="savingParticipant" class="w-full">
            <option :value="null">{{ t('entity_create.select') }}</option>
            <option v-for="team in availableTeams" :key="team.numericId" :value="team.numericId">{{ team.name }}</option>
          </select>
        </template>
        <div class="mt-4 flex justify-end gap-2">
          <Button type="button" :label="t('common.cancel')" text :disabled="savingParticipant" @click="showParticipantDialog = false" />
          <Button type="submit" :label="t('common.resume.addRow')" :disabled="savingParticipant || teamsLoading || teamsLoadFailed || selectedTeamId == null" :loading="savingParticipant" />
        </div>
      </form>
    </Dialog>

    <!-- エントリー管理モーダル -->
    <TournamentEntryModal
      v-if="selectedParticipant !== null"
      :is-open="selectedParticipant !== null"
      :org-id="orgId"
      :tournament-id="tId"
      :division-id="selectedDivisionId"
      :participant-id="selectedParticipant.id"
      :team-id="String(selectedParticipant.teamId)"
      :is-admin="isAdminOrDeputy"
      @close="selectedParticipant = null"
      @saved="onEntrySaved"
    />

    <!-- 可視性設定ダイアログ（org 管理者のみ） -->
    <Dialog
      v-model:visible="showVisibilityDialog"
      modal
      :header="$t('tournament.visibility.title')"
      :style="{ width: '32rem' }"
      :breakpoints="{ '640px': '95vw' }"
    >
      <div class="flex flex-col gap-4 py-2">
        <p class="text-sm text-surface-500">{{ $t('tournament.visibility.description') }}</p>
        <Select
          v-model="visibilityForm"
          :options="visibilityOptions"
          option-label="label"
          option-value="value"
          class="w-full"
          data-testid="visibility-select"
        >
          <template #option="{ option }">
            <div class="flex flex-col">
              <span class="font-medium">{{ option.label }}</span>
              <span class="text-xs text-surface-500">{{ option.description }}</span>
            </div>
          </template>
        </Select>
        <p class="rounded bg-surface-50 px-3 py-2 text-xs text-surface-600 dark:bg-surface-800">
          {{ $t(`tournament.visibility.levels.${visibilityForm}.description`) }}
        </p>
      </div>
      <template #footer>
        <Button
          :label="$t('common.cancel')"
          text
          :disabled="savingVisibility"
          @click="showVisibilityDialog = false"
        />
        <Button
          :label="$t('tournament.visibility.save')"
          icon="pi pi-check"
          :loading="savingVisibility"
          data-testid="visibility-save-button"
          @click="saveVisibility"
        />
      </template>
    </Dialog>
  </div>
</template>
