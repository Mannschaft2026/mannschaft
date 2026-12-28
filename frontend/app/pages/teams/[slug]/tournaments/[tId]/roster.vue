<script setup lang="ts">
import { parseOrgQuery } from '~/composables/match/useMatchOrgContext'
import type {
  FixtureRosterResponse,
  RosterCandidate,
  RosterPlayerEntry,
  RosterPlayerResponse,
  RosterStaffEntry,
  SubmitRosterRequest,
  ApplyRosterTemplateRequest,
  EntryTemplate,
} from '~/types/tournament'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const tournamentId = Number(route.params.tId)

// 試合選択
const selectedMatchId = ref<number | null>(null)

// 試合一覧はエントリーの参加チームから取得できないため、
// チームが参加している試合の matchId をクエリパラメータから受け取る対応を想定
// （将来的には参加試合一覧 API から取得）
onMounted(() => {
  const qMatch = route.query.matchId
  if (typeof qMatch !== 'string' || !/^[0-9]+$/.test(qMatch)) return
  const matchId = Number(qMatch)
  if (!Number.isSafeInteger(matchId) || matchId <= 0) return
  selectedMatchId.value = matchId
  void loadRoster(matchId)
})

// composable（内部で useToast を inject する）は setup で 1 回だけ取得し、試合 ID は実行時に ref から読む
const rosterApi = useMatchRoster(tournamentId, selectedMatchId)

const roster = ref<FixtureRosterResponse | null>(null)
const loadingRoster = ref(false)

// エントリーテンプレ一覧
const { getEntryTemplates } = useTournamentApi()
const templates = ref<EntryTemplate[]>([])
const loadingTemplates = ref(false)
const templatesError = ref(false)
const templatesUnavailable = ref(false)
const { resolveContext } = useMatchOrgContext()
const { handleApiError } = useErrorHandler()

// 選手フォーム状態。displayName は表示専用（提出時には送らない）。null は BE が氏名を解決できなかった行
interface PlayerRow extends RosterPlayerEntry {
  displayName: string | null
}
const playerRows = ref<PlayerRow[]>([])
const staffRows = ref<RosterStaffEntry[]>([])

/** BE の選手行を編集用の行へ変換する。isStarter の null は false（null を送り返さない）、uniformSetId は保持する */
function toPlayerRows(players: RosterPlayerResponse[]): PlayerRow[] {
  return players.map(p => ({
    userId: p.userId,
    displayName: p.displayName ?? null,
    isStarter: p.isStarter ?? false,
    jerseyNumber: p.jerseyNumber,
    position: p.position ?? undefined,
    registrationNumber: p.registrationNumber ?? undefined,
    uniformSetId: p.uniformSetId ?? undefined,
  }))
}

// テンプレ選択モーダル
const showTemplateModal = ref(false)
const selectedTemplateId = ref<string | null>(null)
const overwriteExisting = ref(false)

// 権限
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)

// 締切状態（編集可否の判定に使うので先に定義する）
const isLocked = computed(() => {
  if (!roster.value) return false
  return roster.value.locked
})

/** 代表者かつ締切前のときだけ編集できる（一般メンバー・締切後は読み取り専用で、候補 API も呼ばない） */
const canEdit = computed(() => isAdminOrDeputy.value && !isLocked.value)

// 選手候補（提出者のチームの割当可能メンバー。BE の候補 API だけを候補源にする）
const candidates = ref<RosterCandidate[]>([])
const loadingCandidates = ref(false)
const candidatesError = ref(false)
const selectedCandidateId = ref<number | null>(null)

/** 選択済みの選手を除いた候補（行を削除すると自動で戻る） */
const availableCandidates = computed(() => {
  const used = new Set(playerRows.value.map(r => r.userId))
  return candidates.value.filter(c => !used.has(c.userId))
})

/** 候補を取得できていない間（取得中・失敗）は選手を追加できない */
const canAddPlayer = computed(() => canEdit.value && !candidatesError.value && !loadingCandidates.value)

async function loadCandidates() {
  loadingCandidates.value = true
  candidatesError.value = false
  try {
    candidates.value = await rosterApi.getCandidates()
  } catch (err) {
    candidates.value = []
    candidatesError.value = true
    handleApiError(err, 'tournament.roster.loadCandidates')
  } finally {
    loadingCandidates.value = false
  }
}

// 編集できる状態で試合のメンバー表が読み込まれたら候補を取得する（権限の解決がメンバー表より遅れても拾える）
watch(
  () => (canEdit.value && roster.value ? roster.value.matchId : null),
  (matchId) => {
    if (matchId !== null) void loadCandidates()
  },
  { immediate: true },
)

// ===== メンバー表のロード =====

async function loadRoster(matchId: number) {
  selectedMatchId.value = matchId
  loadingRoster.value = true
  try {
    const data = await rosterApi.getMyRoster()
    roster.value = data
    if (data) {
      playerRows.value = toPlayerRows(data.players)
      staffRows.value = data.staff.map(s => ({
        role: s.role,
        name: s.name,
        userId: s.userId ?? undefined,
      }))
    }
  } catch {
    // エラーはcomposable内で通知済み
  } finally {
    loadingRoster.value = false
  }
}

// ===== テンプレ一覧のロード =====

async function loadTemplates() {
  loadingTemplates.value = true
  templatesError.value = false
  templatesUnavailable.value = false
  try {
    // BE は /organizations/{orgId}/teams/{teamId}/entry-templates（teamId は数値）。
    // orgId は「チームの親組織」（大会主催組織ではない）。URL クエリ org で選択できる。
    const ctx = await resolveContext(teamSlug, { orgId: parseOrgQuery(route.query.org) })
    if (ctx === null || ctx.orgId === null) {
      // 組織を解決できない場合はテンプレ機能のみ無効（手動入力は可能）
      templates.value = []
      templatesUnavailable.value = true
      return
    }
    const { data } = await getEntryTemplates(String(ctx.orgId), String(ctx.teamId))
    templates.value = data
  } catch (err) {
    templates.value = []
    templatesError.value = true
    handleApiError(err, 'tournament.roster.loadTemplates')
  } finally {
    loadingTemplates.value = false
  }
}

// ===== テンプレ適用 =====

async function applyTemplate() {
  if (!selectedMatchId.value || !selectedTemplateId.value) return
  const req: ApplyRosterTemplateRequest = {
    templateId: selectedTemplateId.value,
    overwriteExisting: overwriteExisting.value,
  }
  try {
    const data = await rosterApi.applyTemplate(req)
    roster.value = data
    playerRows.value = toPlayerRows(data.players)
    staffRows.value = data.staff.map(s => ({
      role: s.role,
      name: s.name,
      userId: s.userId ?? undefined,
    }))
    showTemplateModal.value = false
  } catch {
    // エラーはcomposable内で通知済み
  }
}

// ===== メンバー表提出 =====

const submitting = ref(false)

async function submitRoster() {
  if (!selectedMatchId.value || hasUnknownRows.value) return
  submitting.value = true
  const req: SubmitRosterRequest = {
    // displayName は表示専用なので送らない。isStarter は null を送らず未指定は false
    players: playerRows.value.map(r => ({
      userId: r.userId,
      isStarter: r.isStarter ?? false,
      jerseyNumber: r.jerseyNumber,
      position: r.position,
      registrationNumber: r.registrationNumber,
      uniformSetId: r.uniformSetId,
    })),
    staff: staffRows.value,
  }
  try {
    const data = await rosterApi.submitMyRoster(req)
    roster.value = data
  } catch {
    // エラーはcomposable内で通知済み
  } finally {
    submitting.value = false
  }
}

// ===== 選手行の操作 =====

/** 候補から選んだ選手を表に追加する（userId=0 の行は作らない）。先発の既定は false */
function addPlayerFromCandidate(userId: number) {
  const candidate = availableCandidates.value.find(c => c.userId === userId)
  if (!candidate) return
  playerRows.value.push({ userId: candidate.userId, displayName: candidate.displayName, isStarter: false })
}

/** 不明な行が残っている間は提出できない（BE が 422 にするので、先に削除してもらう） */
const hasUnknownRows = computed(() => playerRows.value.some(isUnknownRow))

function onCandidateSelected(userId: number | null) {
  if (userId !== null) addPlayerFromCandidate(userId)
  // 選択後は未選択に戻し、続けて次の選手を選べるようにする
  selectedCandidateId.value = null
}

/** 氏名が解決できない行（userId<=0 や、既に存在しないユーザー）。提出前に削除してもらう */
function isUnknownRow(row: PlayerRow): boolean {
  return row.userId <= 0 || !row.displayName
}

function removePlayer(index: number) {
  playerRows.value.splice(index, 1)
}

function addStaff() {
  staffRows.value.push({ role: '', name: '' })
}

function removeStaff(index: number) {
  staffRows.value.splice(index, 1)
}

// ===== 締切表示 =====

const { formatDateTime } = useDatetime()

const deadlineLabel = computed(() => {
  if (!roster.value?.rosterDeadline) return t('tournament.roster.deadline_none')
  return formatDateTime(roster.value.rosterDeadline)
})

// ===== 初期化 =====

onMounted(async () => {
  await loadPermissions()
  // テンプレ適用は ADMIN/DEPUTY のみ。一般メンバーには取得もエラー表示もしない
  if (isAdminOrDeputy.value) await loadTemplates()
})
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <div class="mb-4 flex items-center gap-3">
      <PageHeader :title="$t('tournament.roster.title')" :back-to="`/teams/${teamSlug}/tournaments`" :back-label="$t('tournament.roster.title')" />
    </div>

    <!-- テンプレ機能が使えない理由（手動入力は可能） -->
    <p
      v-if="templatesUnavailable"
      class="mb-4 text-sm text-surface-500"
      data-testid="roster-templates-unavailable"
    >
      {{ $t('tournament.roster.templates_unavailable') }}
    </p>
    <p
      v-else-if="templatesError"
      class="mb-4 text-sm text-red-600"
      role="alert"
      data-testid="roster-templates-error"
    >
      {{ $t('tournament.roster.templates_load_failed') }}
    </p>

    <!-- 試合未選択の場合 -->
    <DashboardEmptyState
      v-if="!selectedMatchId"
      icon="pi pi-list"
      :message="$t('tournament.roster.select_match')"
    />

    <template v-else>
      <!-- ロード中 -->
      <PageLoading v-if="loadingRoster" size="40px" />

      <template v-else>
        <!-- 締切情報 -->
        <SectionCard v-if="roster" class="mb-4">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex items-center gap-2 text-sm">
              <span class="text-surface-500">{{ $t('tournament.roster.deadline') }}:</span>
              <span
                :class="isLocked ? 'font-semibold text-red-600' : 'text-surface-700'"
              >
                {{ deadlineLabel }}
              </span>
              <span
                v-if="isLocked"
                class="rounded bg-red-100 px-2 py-0.5 text-xs font-medium text-red-600"
              >
                {{ $t('tournament.roster.deadline_passed') }}
              </span>
            </div>
            <span
              v-if="roster.locked"
              class="rounded bg-orange-100 px-2 py-0.5 text-xs text-orange-700"
            >
              {{ $t('tournament.roster.locked_message') }}
            </span>
          </div>
        </SectionCard>

        <!-- テンプレ適用ボタン（ADMIN/DEPUTY かつ未ロック） -->
        <div
          v-if="isAdminOrDeputy && !isLocked && templates.length > 0"
          class="mb-4"
        >
          <Button
            :label="$t('tournament.roster.apply_template')"
            icon="pi pi-copy"
            outlined
            @click="showTemplateModal = true"
          />
        </div>

        <!-- 選手セクション -->
        <SectionCard :title="$t('tournament.roster.player_section')" class="mb-4">
          <!-- 狭い画面（390px）でも操作できるよう、表は横スクロールにする -->
          <div class="overflow-x-auto">
          <DataTable :value="playerRows" class="text-sm" table-style="min-width: 44rem">
            <Column header="#" style="width: 3rem">
              <template #body="{ index }">
                {{ index + 1 }}
              </template>
            </Column>
            <Column :header="$t('tournament.roster.player_name')" style="min-width: 9rem">
              <template #body="{ data: row }: { data: PlayerRow }">
                <span
                  v-if="isUnknownRow(row)"
                  class="inline-flex items-center gap-1 text-amber-600"
                  data-testid="roster-unknown-player"
                >
                  <i class="pi pi-exclamation-triangle" aria-hidden="true" />
                  {{ $t('tournament.roster.unknown_user') }}
                </span>
                <span v-else data-testid="roster-player-name">{{ row.displayName }}</span>
              </template>
            </Column>
            <Column :header="$t('tournament.roster.jersey_number')" style="width: 6rem">
              <template #body="{ data: row }: { data: RosterPlayerEntry }">
                <InputNumber
                  v-model="row.jerseyNumber"
                  :disabled="isLocked || !isAdminOrDeputy"
                  :min="1"
                  :max="999"
                  input-class="w-16 text-center"
                />
              </template>
            </Column>
            <Column :header="$t('tournament.roster.registration_number')" style="width: 8rem">
              <template #body="{ data: row }: { data: RosterPlayerEntry }">
                <InputText
                  v-model="row.registrationNumber"
                  :disabled="isLocked || !isAdminOrDeputy"
                  class="w-full"
                />
              </template>
            </Column>
            <Column :header="$t('tournament.roster.position')" style="width: 8rem">
              <template #body="{ data: row }: { data: RosterPlayerEntry }">
                <InputText
                  v-model="row.position"
                  :disabled="isLocked || !isAdminOrDeputy"
                  class="w-full"
                />
              </template>
            </Column>
            <Column :header="$t('tournament.roster.starter')" style="width: 6rem">
              <template #body="{ data: row }: { data: RosterPlayerEntry }">
                <Checkbox
                  v-model="row.isStarter"
                  :binary="true"
                  :disabled="isLocked || !isAdminOrDeputy"
                />
              </template>
            </Column>
            <Column v-if="canEdit" style="width: 4rem">
              <template #body="{ index }">
                <Button
                  icon="pi pi-trash"
                  text
                  severity="danger"
                  size="small"
                  :aria-label="$t('tournament.roster.remove')"
                  @click="removePlayer(index)"
                />
              </template>
            </Column>
          </DataTable>
          </div>

          <!-- 選手の追加: チームの正式メンバー（候補 API）から選ぶ。選択済みは候補から除く -->
          <div v-if="canEdit" class="mt-3">
            <Select
              v-model="selectedCandidateId"
              :options="availableCandidates"
              option-label="displayName"
              option-value="userId"
              :placeholder="$t('tournament.roster.add_player')"
              :empty-message="$t('tournament.roster.no_candidates')"
              :disabled="!canAddPlayer"
              :loading="loadingCandidates"
              filter
              append-to="body"
              class="w-full md:w-72"
              data-testid="roster-add-player"
              @update:model-value="onCandidateSelected"
            />
            <p
              v-if="candidatesError"
              class="mt-2 text-sm text-red-600"
              role="alert"
              data-testid="roster-candidates-error"
            >
              {{ $t('tournament.roster.candidates_load_failed') }}
            </p>
          </div>
        </SectionCard>

        <!-- ベンチ役員セクション -->
        <SectionCard :title="$t('tournament.roster.staff_section')" class="mb-4">
          <DataTable :value="staffRows" class="text-sm">
            <Column :header="$t('tournament.roster.staff_role')" style="width: 8rem">
              <template #body="{ data: row }: { data: RosterStaffEntry }">
                <InputText
                  v-model="row.role"
                  :disabled="isLocked || !isAdminOrDeputy"
                  class="w-full"
                />
              </template>
            </Column>
            <Column :header="$t('tournament.roster.staff_name')">
              <template #body="{ data: row }: { data: RosterStaffEntry }">
                <InputText
                  v-model="row.name"
                  :disabled="isLocked || !isAdminOrDeputy"
                  class="w-full"
                />
              </template>
            </Column>
            <Column v-if="isAdminOrDeputy && !isLocked" style="width: 4rem">
              <template #body="{ index }">
                <Button
                  icon="pi pi-trash"
                  text
                  severity="danger"
                  size="small"
                  @click="removeStaff(index)"
                />
              </template>
            </Column>
          </DataTable>

          <Button
            v-if="isAdminOrDeputy && !isLocked"
            :label="$t('tournament.roster.add_staff')"
            icon="pi pi-plus"
            text
            class="mt-2"
            @click="addStaff"
          />
        </SectionCard>

        <!-- 提出ボタン（不明な行が残っている間は無効） -->
        <div v-if="isAdminOrDeputy && !isLocked" class="flex flex-col items-end gap-2">
          <p
            v-if="hasUnknownRows"
            class="text-sm text-amber-600"
            role="alert"
            data-testid="roster-unknown-rows-notice"
          >
            {{ $t('tournament.roster.unknown_rows_notice') }}
          </p>
          <Button
            :disabled="hasUnknownRows"
            data-testid="roster-submit"
            :label="$t('tournament.roster.submit')"
            icon="pi pi-send"
            :loading="submitting"
            @click="submitRoster"
          />
        </div>
      </template>
    </template>

    <!-- テンプレ選択ダイアログ -->
    <Dialog
      v-model:visible="showTemplateModal"
      :header="$t('tournament.roster.select_template')"
      modal
      :style="{ width: '28rem' }"
    >
      <div class="flex flex-col gap-3">
        <div
          v-for="tmpl in templates"
          :key="tmpl.id"
          class="flex cursor-pointer items-center gap-3 rounded-lg border p-3 transition-colors"
          :class="
            selectedTemplateId === tmpl.id
              ? 'border-primary bg-primary-50'
              : 'border-surface-200 hover:border-primary-300'
          "
          @click="selectedTemplateId = tmpl.id"
        >
          <i
            class="pi"
            :class="selectedTemplateId === tmpl.id ? 'pi-check-circle text-primary' : 'pi-circle'"
          />
          <div>
            <p class="text-sm font-medium">{{ tmpl.name }}</p>
            <p class="text-xs text-surface-400">{{ $t('tournament.roster.player_count', { count: tmpl.memberCount }) }}</p>
          </div>
        </div>

        <div class="flex items-center gap-2">
          <Checkbox v-model="overwriteExisting" :binary="true" input-id="overwrite" />
          <label for="overwrite" class="text-sm">{{ $t('tournament.roster.overwrite_existing') }}</label>
        </div>
      </div>

      <template #footer>
        <Button
          :label="$t('common.cancel')"
          text
          @click="showTemplateModal = false"
        />
        <Button
          :label="$t('tournament.roster.apply_template')"
          :disabled="!selectedTemplateId"
          @click="applyTemplate"
        />
      </template>
    </Dialog>
  </div>
</template>
