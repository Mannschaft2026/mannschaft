<script setup lang="ts">
import type { components } from '~/types/generated/index'
import { useLeagueTransfer } from '~/composables/tournament/useLeagueTransfer'
import { useTournamentBase } from '~/composables/tournament/useTournamentBase'
import { createLatestGuard } from '~/utils/latestRequest'
import { classifyLoadError } from '~/utils/loadError'

definePageMeta({ layout: 'organization', middleware: ['auth', 'org-role-guard'] })

type LeagueTransferResponse = components['schemas']['LeagueTransferResponse']
type TransferCandidateResponse = components['schemas']['TransferCandidateResponse']
type TournamentResponse = import('~/types/tournament').TournamentResponse
type TournamentDivision = import('~/types/tournament').TournamentDivision

const { t } = useI18n()
const route = useRoute()
const orgSlug = String(route.params.slug)
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()

const leagueTransfer = useLeagueTransfer(orgSlug)
const { getTournaments, getDivisions } = useTournamentBase()

/** 大会・部の取得状態。失敗を0件と区別する（idle は未要求）。 */
type LoadState = 'idle' | 'loading' | 'error' | 'loaded'

// ===== 送り出しセクション =====
const tournamentsState = ref<LoadState>('loading')
const tournaments = ref<TournamentResponse[]>([])
const selectedTournamentId = ref<number | null>(null)
const candidates = ref<TransferCandidateResponse[]>([])
const candidatesLoading = ref(false)
/** 取得失敗は「候補なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const candidatesLoadFailed = ref(false)
// 同じチームが両方向の候補に居ても連動しないよう、選択は方向ごとに持つ
const selectedPromotionIds = ref<number[]>([])
const selectedRelegationIds = ref<number[]>([])

// 昇格ダイアログ用
const showPromoteDialog = ref(false)
const promoteTargetOrgId = ref<number | null>(null)
const promoteMessage = ref('')
const promoteSaving = ref(false)

// 降格ダイアログ用
const showRelegateDialog = ref(false)
const relegateMessage = ref('')
const relegationSaving = ref(false)

// ===== 受信箱セクション =====
const inboundTransfers = ref<LeagueTransferResponse[]>([])
const inboundLoading = ref(false)
/** 取得失敗は「受信箱なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const inboundLoadFailed = ref(false)

// 承認ダイアログ用
const showApproveDialog = ref(false)
/** 承認先（配属先）の大会。次シーズンの大会なので送り出し用の一覧とは別に持つ。 */
const approveTournaments = ref<TournamentResponse[]>([])
const approveTarget = ref<LeagueTransferResponse | null>(null)
const approveTournamentId = ref<number | null>(null)
const approveDivisionId = ref<number | null>(null)
const approveDivisions = ref<TournamentDivision[]>([])
const approveTournamentsState = ref<LoadState>('idle')
const approveDivisionsState = ref<LoadState>('idle')
// 古い応答が新しい状態を上書きしないための世代ガード
const tournamentsGuard = createLatestGuard()
const approveTournamentsGuard = createLatestGuard()
const approveDivisionsGuard = createLatestGuard()
const candidatesGuard = createLatestGuard()
const inboundGuard = createLatestGuard()
/** 画面を離れた後は取得し直さない（操作の応答が後から届くと、再取得が新しい世代を作るため）。 */
let disposed = false
const approveSaving = ref(false)

// ダイアログを開いた回。送信の応答は、自分が始まった回のダイアログだけを閉じる
let promoteDialogSession = 0
let relegateDialogSession = 0
let approveDialogSession = 0

/**
 * 移籍の状態を変える操作。同じ移籍には同時に送らない（別の移籍は並行して操作できる）。
 * 成功した移籍は、受信箱の再取得が終わる前でも再び送らない。
 */
type TransferOperation = 'approve' | 'decline' | 'cancel'
const sendingOperations = ref(new Map<string, TransferOperation>())
const settledIds = ref(new Set<string>())

function isLocked(id = '') {
  return sendingOperations.value.has(id) || settledIds.value.has(id)
}

/** 行の承認ボタン。承認の送信中は、閉じたダイアログを開き直せるよう押せるままにする。 */
function isApproveBlocked(id = '') {
  return isLocked(id) && (settledIds.value.has(id) || sendingOperations.value.get(id) !== 'approve')
}

// アクティブタブ
const activeTab = ref<'dispatch' | 'inbound'>('dispatch')

/** 失敗の通知。5xx のトーストは useApi が一元的に出すため、重ねて出さない（規約 §12）。 */
function notifyFailure(error: unknown, key: string) {
  if (classifyLoadError(error) !== 'server') notification.error(t(key))
}

// --- 大会の選択肢 ---
/** 大会名は content.name。無いときも空欄にせず ID で識別できるようにする。 */
function toTournamentOptions(list: TournamentResponse[]) {
  return list.map(item => ({ id: item.id, label: item.content?.name || `#${item.id}` }))
}
const tournamentOptions = computed(() => toTournamentOptions(tournaments.value))
const approveTournamentOptions = computed(() => toTournamentOptions(approveTournaments.value))
/** 選択後の欄を折り返して出すための、選択中の大会名。 */
function selectedLabel(options: ReturnType<typeof toTournamentOptions>, id: number | null) {
  return options.find(option => option.id === id)?.label
}
const approveDivisionName = computed(
  () => approveDivisions.value.find(division => division.id === approveDivisionId.value)?.name,
)

// --- 大会一覧ロード ---
const TOURNAMENT_PAGE_SIZE = 100
/** 想定外の取り続けを防ぐ上限（100件 × 50ページ）。 */
const TOURNAMENT_MAX_PAGES = 50

/**
 * 大会を全ページ取得する。一覧APIは既定20件のページ形式のため、1回では21件目以降を選べない。
 * 途中の失敗や上限超えは全体の失敗にする（一部だけの一覧を成功にしない）。
 * 要求が古くなったら次のページを取らずに終える（呼び出し側は同じ判定で結果を捨てる）。
 */
async function fetchAllTournaments(isLatest: () => boolean, params: { status?: string } = {}) {
  // 取得中の作成でページがずれると同じ大会が2度返るため、id で1件にする
  const byId = new Map<number | undefined, TournamentResponse>()
  for (let page = 0; page < TOURNAMENT_MAX_PAGES; page++) {
    if (!isLatest()) return []
    const res = await getTournaments(orgSlug, { ...params, page, size: TOURNAMENT_PAGE_SIZE })
    for (const item of res.data ?? []) byId.set(item.id, item)
    if (page + 1 >= (res.meta?.totalPages ?? 1)) return [...byId.values()]
  }
  throw new Error('tournament page limit exceeded')
}

async function loadTournaments() {
  const isLatest = tournamentsGuard.next()
  tournamentsState.value = 'loading'
  try {
    const list = await fetchAllTournaments(isLatest, { status: 'COMPLETED' })
    if (!isLatest()) return
    tournaments.value = list
    tournamentsState.value = 'loaded'
  } catch (e) {
    if (!isLatest()) return
    tournamentsState.value = 'error'
    notifyFailure(e, 'tournament.transfer.tournaments_load_error')
  }
}

/** 配属先になり得ない大会の状態。 */
const UNASSIGNABLE_STATUSES = new Set<string>(['CANCELLED', 'ARCHIVED'])

async function loadApproveTournaments() {
  const isLatest = approveTournamentsGuard.next()
  approveTournaments.value = []
  approveTournamentsState.value = 'loading'
  try {
    const list = await fetchAllTournaments(isLatest)
    if (!isLatest()) return
    approveTournaments.value = list.filter(
      item => !UNASSIGNABLE_STATUSES.has(item.structure?.status ?? ''),
    )
    approveTournamentsState.value = 'loaded'
  } catch (e) {
    if (!isLatest()) return
    approveTournamentsState.value = 'error'
    notifyFailure(e, 'tournament.transfer.tournaments_load_error')
  }
}

/** 選択中の承認先大会の部を取得する。再試行も同じ処理を通る。 */
async function loadApproveDivisions() {
  const isLatest = approveDivisionsGuard.next()
  approveDivisions.value = []
  const tId = approveTournamentId.value
  if (!tId) {
    approveDivisionsState.value = 'idle'
    return
  }
  approveDivisionsState.value = 'loading'
  try {
    const res = await getDivisions(orgSlug, tId)
    if (!isLatest()) return
    approveDivisions.value = res.data ?? []
    approveDivisionsState.value = 'loaded'
  } catch (e) {
    if (!isLatest()) return
    approveDivisionsState.value = 'error'
    notifyFailure(e, 'tournament.transfer.divisions_load_error')
  }
}

// --- 候補チーム取得 ---
/** 大会を変えたときは、前の大会の選択を持ち越さない。 */
function onSelectedTournamentChange() {
  selectedPromotionIds.value = []
  selectedRelegationIds.value = []
  return loadCandidates()
}

/**
 * 送り先の組織が決まった候補だけを送り出せる。決まらないチームを含めると、BE は要求全体を失敗にする。
 * 昇格の送り先指定は祖先組織しか通らず、未解決（上位組織が無い）には効かないため、両方向で同じ扱いにする。
 */
function isDispatchable(candidate: TransferCandidateResponse) {
  return candidate.resolvedTargetOrganizationId != null
}

/** 選択のうち、候補にあって送り出せるチームだけを残す。 */
function dispatchableIds(selected: number[], listed: TransferCandidateResponse[]) {
  return selected.filter(id => listed.some(c => c.teamId === id && isDispatchable(c)))
}

/** 取得し直した候補に居ないチーム・送り出せなくなったチームを選択に残さない。 */
function keepListed(selected: Ref<number[]>, listed: TransferCandidateResponse[]) {
  selected.value = dispatchableIds(selected.value, listed)
}

async function loadCandidates() {
  if (disposed) return
  // 大会 ID の比較だけでは A→B→A の最初の応答を弾けないため、世代で判定する
  const isLatest = candidatesGuard.next()
  const tId = selectedTournamentId.value
  if (!tId) {
    candidates.value = []
    candidatesLoading.value = false
    candidatesLoadFailed.value = false
    return
  }
  candidatesLoading.value = true
  candidatesLoadFailed.value = false
  try {
    // 片方の失敗で打ち切ると、もう片方の 5xx を見落として通知が2枚になるため、両方の結果を待つ
    const results = await Promise.allSettled([
      leagueTransfer.getCandidates(tId, 'PROMOTION'),
      leagueTransfer.getCandidates(tId, 'RELEGATION'),
    ])
    if (!isLatest()) return
    const failures = results.filter(result => result.status === 'rejected').map(result => result.reason)
    if (failures.length > 0) {
      throw failures.find(reason => classifyLoadError(reason) === 'server') ?? failures[0]
    }
    const [promotion, relegation] = results.map(result => result.status === 'fulfilled' ? result.value.data ?? [] : [])
    candidates.value = [...promotion!, ...relegation!]
    keepListed(selectedPromotionIds, promotion!)
    keepListed(selectedRelegationIds, relegation!)
  } catch (e) {
    if (!isLatest()) return
    notifyFailure(e, 'tournament.transfer.candidates_load_error')
    candidates.value = []
    // 画面に出ていないチームを送れないようにする
    selectedPromotionIds.value = []
    selectedRelegationIds.value = []
    candidatesLoadFailed.value = true
  } finally {
    if (isLatest()) candidatesLoading.value = false
  }
}

// --- 受信箱取得 ---
async function loadInbound() {
  if (disposed) return
  const isLatest = inboundGuard.next()
  inboundLoading.value = true
  inboundLoadFailed.value = false
  try {
    const res = await leagueTransfer.getInboundTransfers()
    if (!isLatest()) return
    inboundTransfers.value = res.data ?? []
  } catch (e) {
    if (!isLatest()) return
    // 受信箱は画面を成立させる主 API。403/404 は「見つかりません」へ寄せ、通知もエラー状態も出さない
    if (markIfDenied(e)) return
    notifyFailure(e, 'tournament.transfer.inbound_load_error')
    inboundTransfers.value = []
    inboundLoadFailed.value = true
  } finally {
    if (isLatest()) inboundLoading.value = false
  }
}

// --- 送り出し後の候補の更新 ---
/**
 * 送信したチームだけを選択から外して、候補を取得し直す。
 * 応答を待つ間に別の大会へ移っていたら、表示中の選択にも候補にも触らない。
 */
async function refreshAfterDispatch(tournamentId: number, selected: Ref<number[]>, sentIds: number[]) {
  if (selectedTournamentId.value !== tournamentId) return
  selected.value = selected.value.filter(id => !sentIds.includes(id))
  await loadCandidates()
}

// --- 昇格送り出し ---
function openPromoteDialog() {
  promoteTargetOrgId.value = null
  promoteMessage.value = ''
  promoteDialogSession++
  showPromoteDialog.value = true
}

async function doPromote() {
  // :loading は再描画後にしか効かず、閉じるアニメーション中もボタンは押せるためここで弾く
  if (promoteSaving.value || !showPromoteDialog.value) return
  const tournamentId = selectedTournamentId.value
  // 応答を待つ間の選択の変更に影響されないよう、送る内容を写し取る
  const teamIds = dispatchableIds(selectedPromotionIds.value, promotionCandidates.value)
  if (!tournamentId || teamIds.length === 0) return
  promoteSaving.value = true
  const session = promoteDialogSession
  try {
    await leagueTransfer.promote(tournamentId, {
      teamIds,
      targetOrganizationId: promoteTargetOrgId.value ?? undefined,
      message: promoteMessage.value || undefined,
    })
    notification.success(t('tournament.transfer.promote_success'))
    if (session === promoteDialogSession) showPromoteDialog.value = false
    await refreshAfterDispatch(tournamentId, selectedPromotionIds, teamIds)
    await loadInbound()
  } catch (e) {
    notifyFailure(e, 'tournament.transfer.promote_error')
  } finally {
    promoteSaving.value = false
  }
}

// --- 降格送り出し ---
function openRelegateDialog() {
  relegateMessage.value = ''
  relegateDialogSession++
  showRelegateDialog.value = true
}

async function doRelegate() {
  if (relegationSaving.value || !showRelegateDialog.value) return
  const tournamentId = selectedTournamentId.value
  // 応答を待つ間の選択の変更に影響されないよう、送る内容を写し取る
  const teamIds = dispatchableIds(selectedRelegationIds.value, relegationCandidates.value)
  if (!tournamentId || teamIds.length === 0) return
  relegationSaving.value = true
  const session = relegateDialogSession
  try {
    await leagueTransfer.relegate(tournamentId, {
      teamIds,
      message: relegateMessage.value || undefined,
    })
    notification.success(t('tournament.transfer.relegate_success'))
    if (session === relegateDialogSession) showRelegateDialog.value = false
    await refreshAfterDispatch(tournamentId, selectedRelegationIds, teamIds)
    await loadInbound()
  } catch (e) {
    notifyFailure(e, 'tournament.transfer.relegate_error')
  } finally {
    relegationSaving.value = false
  }
}

// --- 承認 ---
async function openApproveDialog(transfer: LeagueTransferResponse) {
  approveTarget.value = transfer
  approveTournamentId.value = null
  approveDivisionId.value = null
  // 前に開いたときの部の一覧・取得状態を持ち越さない
  void loadApproveDivisions()
  approveDialogSession++
  showApproveDialog.value = true
  await loadApproveTournaments()
}

// 閉じた後に届く応答は反映も通知もしない
watch(showApproveDialog, (visible) => {
  if (visible) return
  approveTournamentsGuard.next()
  approveDivisionsGuard.next()
})

async function onApproveTournamentChange() {
  // 前の大会の部を選んだまま承認できないようにする
  approveDivisionId.value = null
  await loadApproveDivisions()
}

async function doApprove() {
  if (approveSaving.value || !showApproveDialog.value) return
  const id = approveTarget.value?.id
  if (!id || isLocked(id)) return
  if (!approveTournamentId.value || !approveDivisionId.value) return
  approveSaving.value = true
  sendingOperations.value.set(id, 'approve')
  const session = approveDialogSession
  try {
    await leagueTransfer.approve(
      approveTournamentId.value,
      approveDivisionId.value,
      id,
    )
    settledIds.value.add(id)
    notification.success(t('tournament.transfer.approve_success'))
    if (session === approveDialogSession) showApproveDialog.value = false
    await loadInbound()
  } catch (e) {
    notifyFailure(e, 'tournament.transfer.approve_error')
  } finally {
    approveSaving.value = false
    sendingOperations.value.delete(id)
  }
}

// --- 却下 ---
async function doDecline(transfer: LeagueTransferResponse) {
  const id = transfer.id
  if (!id || isLocked(id)) return
  sendingOperations.value.set(id, 'decline')
  try {
    await leagueTransfer.decline(id)
    settledIds.value.add(id)
    notification.success(t('tournament.transfer.decline_success'))
    await loadInbound()
  } catch (e) {
    notifyFailure(e, 'tournament.transfer.decline_error')
  } finally {
    sendingOperations.value.delete(id)
  }
}

// --- 取消 ---
async function doCancel(transfer: LeagueTransferResponse) {
  const id = transfer.id
  if (!id || isLocked(id)) return
  sendingOperations.value.set(id, 'cancel')
  try {
    await leagueTransfer.cancel(id)
    settledIds.value.add(id)
    notification.success(t('tournament.transfer.cancel_success'))
    await loadInbound()
  } catch (e) {
    notifyFailure(e, 'tournament.transfer.cancel_error')
  } finally {
    sendingOperations.value.delete(id)
  }
}

// --- ステータスラベル ---
function statusLabel(status?: string): string {
  switch (status) {
    case 'DISPATCHED': return t('tournament.transfer.status_dispatched')
    case 'PLACED': return t('tournament.transfer.status_placed')
    case 'DECLINED': return t('tournament.transfer.status_declined')
    case 'CANCELLED': return t('tournament.transfer.status_cancelled')
    default: return status ?? '-'
  }
}

function statusClass(status?: string): string {
  switch (status) {
    case 'DISPATCHED': return 'bg-blue-100 text-blue-700'
    case 'PLACED': return 'bg-green-100 text-green-700'
    case 'DECLINED': return 'bg-red-100 text-red-700'
    case 'CANCELLED': return 'bg-surface-100 text-surface-500'
    default: return 'bg-surface-100'
  }
}

function directionLabel(direction?: string): string {
  if (direction === 'PROMOTION') return t('tournament.transfer.direction_promotion')
  if (direction === 'RELEGATION') return t('tournament.transfer.direction_relegation')
  return direction ?? '-'
}

// --- 選択チェックボックス ---
function toggleCandidate(selected: number[], candidate: TransferCandidateResponse) {
  const teamId = candidate.teamId
  if (teamId === undefined || !isDispatchable(candidate)) return
  const idx = selected.indexOf(teamId)
  if (idx >= 0) {
    selected.splice(idx, 1)
  } else {
    selected.push(teamId)
  }
}

function isCandidateSelected(selected: number[], teamId: number | undefined): boolean {
  return teamId !== undefined && selected.includes(teamId)
}

// 昇格候補と降格候補を分類
const promotionCandidates = computed(() =>
  candidates.value.filter(c => c.direction === 'PROMOTION'),
)
const relegationCandidates = computed(() =>
  candidates.value.filter(c => c.direction === 'RELEGATION'),
)

// 受信箱のうち DISPATCHED のみ操作可能
const pendingInbound = computed(() =>
  inboundTransfers.value.filter(t => t.status === 'DISPATCHED'),
)
const historyInbound = computed(() =>
  inboundTransfers.value.filter(t => t.status !== 'DISPATCHED'),
)

// 画面を離れたら、取得中の応答は反映も通知もしない（大会の残りのページも取らない）
onBeforeUnmount(() => {
  disposed = true
  tournamentsGuard.next()
  approveTournamentsGuard.next()
  approveDivisionsGuard.next()
  candidatesGuard.next()
  inboundGuard.next()
})

// 初期ロード
onMounted(async () => {
  await Promise.all([loadTournaments(), loadInbound()])
})

watch(selectedTournamentId, onSelectedTournamentChange)
</script>

<template>
  <div class="p-4 max-w-5xl mx-auto">
    <h1 class="text-2xl font-bold mb-6">
      {{ $t('tournament.transfer.title') }}
    </h1>

    <!-- タブ切り替え -->
    <div class="flex gap-2 mb-6 border-b border-surface-200">
      <button
        class="min-h-11 px-4 py-2 text-sm font-medium transition-colors"
        :class="activeTab === 'dispatch' ? 'border-b-2 border-primary-500 text-primary-600' : 'text-surface-600 hover:text-surface-900'"
        @click="activeTab = 'dispatch'"
      >
        {{ $t('tournament.transfer.dispatch') }}
      </button>
      <button
        class="min-h-11 px-4 py-2 text-sm font-medium transition-colors"
        :class="activeTab === 'inbound' ? 'border-b-2 border-primary-500 text-primary-600' : 'text-surface-600 hover:text-surface-900'"
        @click="activeTab = 'inbound'"
      >
        {{ $t('tournament.transfer.inbound') }}
        <span
          v-if="pendingInbound.length > 0"
          class="ml-1 bg-red-500 text-white text-xs px-1.5 py-0.5 rounded-full"
        >{{ pendingInbound.length }}</span>
      </button>
    </div>

    <!-- ===== 送り出しセクション ===== -->
    <div v-if="activeTab === 'dispatch'">
      <!-- 大会選択 -->
      <div class="mb-4">
        <label class="block text-sm font-medium text-surface-700 mb-1">{{ $t('tournament.transfer.select_tournament') }}</label>
        <Select
          v-model="selectedTournamentId"
          :options="tournamentOptions"
          option-label="label"
          option-value="id"
          :placeholder="$t('tournament.transfer.select_tournament')"
          :loading="tournamentsState === 'loading'"
          overlay-class="w-min max-w-[calc(100vw-2rem)]"
          class="min-h-11 w-full max-w-sm"
        >
          <template #value="{ placeholder }">
            <span class="block min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ selectedLabel(tournamentOptions, selectedTournamentId) ?? placeholder }}</span>
          </template>
          <template #option="{ option }">
            <span class="min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ option.label }}</span>
          </template>
        </Select>
        <p
          v-if="tournamentsState === 'loaded' && tournaments.length === 0"
          data-testid="league-transfer-tournaments-empty"
          class="mt-1 text-sm text-surface-500"
        >
          {{ $t('tournament.transfer.empty_tournaments') }}
        </p>
      </div>

      <DashboardErrorState
        v-if="tournamentsState === 'error'"
        testid="league-transfer-tournaments-error-state"
        @retry="loadTournaments"
      />

      <div v-if="candidatesLoading" class="text-center py-8 text-surface-500">
        <i class="pi pi-spin pi-spinner text-xl" />
      </div>

      <DashboardErrorState
        v-else-if="selectedTournamentId && candidatesLoadFailed"
        testid="league-transfer-candidates-error-state"
        @retry="loadCandidates"
      />

      <template v-else-if="selectedTournamentId">
        <!-- 昇格候補 -->
        <div class="mb-6">
          <h2 class="text-lg font-semibold mb-3">
            {{ $t('tournament.transfer.direction_promotion') }} — {{ $t('tournament.transfer.candidates') }}
          </h2>
          <div v-if="promotionCandidates.length === 0" class="text-surface-400 text-sm py-4">
            {{ $t('tournament.transfer.empty_candidates') }}
          </div>
          <div v-else class="space-y-2">
            <label
              v-for="c in promotionCandidates"
              :key="c.teamId"
              :for="`league-transfer-promotion-${c.teamId}`"
              class="flex min-h-11 items-center gap-3 p-3 border border-surface-200 rounded-lg"
              :class="isDispatchable(c) ? 'hover:bg-surface-50' : 'cursor-not-allowed'"
            >
              <Checkbox
                :model-value="isCandidateSelected(selectedPromotionIds, c.teamId)"
                :input-id="`league-transfer-promotion-${c.teamId}`"
                binary
                :disabled="!isDispatchable(c)"
                class="shrink-0"
                @change="toggleCandidate(selectedPromotionIds, c)"
              />
              <span class="min-w-0 flex-1 [overflow-wrap:anywhere]">
                <span class="font-medium">{{ $t('tournament.transfer.team') }} #{{ c.teamId }}</span>
                <span class="ml-3 text-sm text-surface-500">{{ c.sourceDivisionName }}</span>
                <span class="ml-3 text-sm text-surface-500">{{ $t('tournament.transfer.rank') }}: {{ c.finalRank ?? '-' }}</span>
                <span
                  v-if="!isDispatchable(c)"
                  :data-testid="`league-transfer-unresolved-promotion-${c.teamId}`"
                  class="mt-1 block text-sm text-orange-700 dark:text-orange-300"
                >
                  <i class="pi pi-exclamation-triangle mr-1" aria-hidden="true" />{{ $t('tournament.transfer.unresolved_promotion_target') }}
                </span>
              </span>
            </label>
          </div>
          <Button
            v-if="promotionCandidates.length > 0"
            class="mt-3"
            :label="$t('tournament.transfer.promote')"
            icon="pi pi-arrow-up"
            severity="success"
            :disabled="selectedPromotionIds.length === 0"
            @click="openPromoteDialog"
          />
        </div>

        <!-- 降格候補 -->
        <div>
          <h2 class="text-lg font-semibold mb-3">
            {{ $t('tournament.transfer.direction_relegation') }} — {{ $t('tournament.transfer.candidates') }}
          </h2>
          <div v-if="relegationCandidates.length === 0" class="text-surface-400 text-sm py-4">
            {{ $t('tournament.transfer.empty_candidates') }}
          </div>
          <div v-else class="space-y-2">
            <label
              v-for="c in relegationCandidates"
              :key="c.teamId"
              :for="`league-transfer-relegation-${c.teamId}`"
              class="flex min-h-11 items-center gap-3 p-3 border border-surface-200 rounded-lg"
              :class="isDispatchable(c) ? 'hover:bg-surface-50' : 'cursor-not-allowed'"
            >
              <Checkbox
                :model-value="isCandidateSelected(selectedRelegationIds, c.teamId)"
                :input-id="`league-transfer-relegation-${c.teamId}`"
                binary
                :disabled="!isDispatchable(c)"
                class="shrink-0"
                @change="toggleCandidate(selectedRelegationIds, c)"
              />
              <span class="min-w-0 flex-1 [overflow-wrap:anywhere]">
                <span class="font-medium">{{ $t('tournament.transfer.team') }} #{{ c.teamId }}</span>
                <span class="ml-3 text-sm text-surface-500">{{ c.sourceDivisionName }}</span>
                <span class="ml-3 text-sm text-surface-500">{{ $t('tournament.transfer.rank') }}: {{ c.finalRank ?? '-' }}</span>
                <span
                  v-if="!isDispatchable(c)"
                  :data-testid="`league-transfer-unresolved-relegation-${c.teamId}`"
                  class="mt-1 block text-sm text-orange-700 dark:text-orange-300"
                >
                  <i class="pi pi-exclamation-triangle mr-1" aria-hidden="true" />{{ $t('tournament.transfer.unresolved_relegation_target') }}
                </span>
              </span>
            </label>
          </div>
          <Button
            v-if="relegationCandidates.length > 0"
            class="mt-3"
            :label="$t('tournament.transfer.relegate')"
            icon="pi pi-arrow-down"
            severity="warning"
            :disabled="selectedRelegationIds.length === 0"
            @click="openRelegateDialog"
          />
        </div>
      </template>

      <div v-else-if="tournaments.length > 0" class="text-surface-400 text-sm py-8 text-center">
        {{ $t('tournament.transfer.select_tournament') }}
      </div>
    </div>

    <!-- ===== 受信箱セクション ===== -->
    <div v-if="activeTab === 'inbound'">
      <div v-if="inboundLoading" class="text-center py-8 text-surface-500">
        <i class="pi pi-spin pi-spinner text-xl" />
      </div>

      <DashboardErrorState
        v-else-if="inboundLoadFailed"
        testid="league-transfer-inbound-error-state"
        @retry="loadInbound"
      />

      <template v-else>
        <!-- 審査中 -->
        <h2 class="text-lg font-semibold mb-3">
          {{ $t('tournament.transfer.status_dispatched') }}
        </h2>
        <div v-if="pendingInbound.length === 0" class="text-surface-400 text-sm py-4 mb-6">
          {{ $t('tournament.transfer.empty_inbound') }}
        </div>
        <div v-else class="space-y-3 mb-8">
          <div
            v-for="tr in pendingInbound"
            :key="tr.id"
            class="p-4 border border-surface-200 rounded-lg"
          >
            <div class="flex flex-wrap items-start justify-between gap-x-4 gap-y-2">
              <div class="space-y-1">
                <div class="flex items-center gap-2">
                  <span
                    class="px-2 py-0.5 rounded text-xs font-medium"
                    :class="statusClass(tr.status)"
                  >{{ statusLabel(tr.status) }}</span>
                  <span class="text-sm font-medium">{{ directionLabel(tr.direction) }}</span>
                </div>
                <div class="text-sm text-surface-600">
                  {{ $t('tournament.transfer.team') }} #{{ tr.teamId }}
                  <span v-if="tr.season"> — {{ $t('tournament.transfer.season') }}: {{ tr.season }}</span>
                  <span v-if="tr.finalRank"> — {{ $t('tournament.transfer.rank') }}: {{ tr.finalRank }}</span>
                </div>
                <div v-if="tr.message" class="text-sm text-surface-500 italic">{{ tr.message }}</div>
              </div>
              <div class="flex max-w-full flex-wrap gap-2 shrink-0">
                <Button
                  :label="$t('tournament.transfer.approve')"
                  icon="pi pi-check"
                  size="small"
                  :disabled="isApproveBlocked(tr.id)"
                  @click="openApproveDialog(tr)"
                />
                <Button
                  :label="$t('tournament.transfer.decline')"
                  icon="pi pi-times"
                  severity="danger"
                  outlined
                  size="small"
                  :loading="sendingOperations.get(tr.id ?? '') === 'decline'"
                  :disabled="isLocked(tr.id)"
                  @click="doDecline(tr)"
                />
              </div>
            </div>
          </div>
        </div>

        <!-- 履歴 -->
        <h2 class="text-lg font-semibold mb-3">
          {{ $t('tournament.transfer.history_title') }}
        </h2>
        <div v-if="historyInbound.length === 0" class="text-surface-400 text-sm py-4">
          {{ $t('tournament.transfer.empty_history') }}
        </div>
        <div v-else class="space-y-2">
          <div
            v-for="tr in historyInbound"
            :key="tr.id"
            class="flex items-center gap-3 p-3 border border-surface-100 rounded-lg"
          >
            <span
              class="px-2 py-0.5 rounded text-xs font-medium"
              :class="statusClass(tr.status)"
            >{{ statusLabel(tr.status) }}</span>
            <span class="text-sm">{{ directionLabel(tr.direction) }}</span>
            <span class="text-sm text-surface-600">{{ $t('tournament.transfer.team') }} #{{ tr.teamId }}</span>
            <span v-if="tr.season" class="text-sm text-surface-400">{{ tr.season }}</span>
            <Button
              v-if="tr.status === 'DISPATCHED'"
              :label="$t('tournament.transfer.cancel')"
              icon="pi pi-ban"
              severity="secondary"
              outlined
              size="small"
              class="ml-auto"
              :loading="sendingOperations.get(tr.id ?? '') === 'cancel'"
              :disabled="isLocked(tr.id)"
              @click="doCancel(tr)"
            />
          </div>
        </div>
      </template>
    </div>

    <!-- ===== 昇格確認ダイアログ ===== -->
    <Dialog
      v-model:visible="showPromoteDialog"
      modal
      :header="$t('tournament.transfer.promote')"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <p class="text-sm text-surface-700">{{ $t('tournament.transfer.confirm_promote') }}</p>
        <div>
          <label class="block text-sm font-medium text-surface-700 mb-1">
            {{ $t('tournament.transfer.target_division') }} {{ $t('tournament.transfer.target_org_id_hint') }}
          </label>
          <InputNumber
            v-model="promoteTargetOrgId"
            :placeholder="$t('tournament.transfer.target_division')"
            class="w-full"
          />
        </div>
        <div>
          <label class="block text-sm font-medium text-surface-700 mb-1">{{ $t('tournament.transfer.message_optional') }}</label>
          <Textarea
            v-model="promoteMessage"
            rows="2"
            class="w-full"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('common.cancel')" severity="secondary" outlined @click="showPromoteDialog = false" />
        <Button
          :label="$t('tournament.transfer.promote')"
          icon="pi pi-arrow-up"
          severity="success"
          :loading="promoteSaving"
          :disabled="promoteSaving || selectedPromotionIds.length === 0"
          @click="doPromote"
        />
      </template>
    </Dialog>

    <!-- ===== 降格確認ダイアログ ===== -->
    <Dialog
      v-model:visible="showRelegateDialog"
      modal
      :header="$t('tournament.transfer.relegate')"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <p class="text-sm text-surface-700">{{ $t('tournament.transfer.confirm_relegate') }}</p>
        <div>
          <label class="block text-sm font-medium text-surface-700 mb-1">{{ $t('tournament.transfer.message_optional') }}</label>
          <Textarea
            v-model="relegateMessage"
            rows="2"
            class="w-full"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('common.cancel')" severity="secondary" outlined @click="showRelegateDialog = false" />
        <Button
          :label="$t('tournament.transfer.relegate')"
          icon="pi pi-arrow-down"
          severity="warning"
          :loading="relegationSaving"
          :disabled="relegationSaving || selectedRelegationIds.length === 0"
          @click="doRelegate"
        />
      </template>
    </Dialog>

    <!-- ===== 承認ダイアログ ===== -->
    <Dialog
      v-model:visible="showApproveDialog"
      modal
      :header="$t('tournament.transfer.approve')"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <p class="text-sm text-surface-700">{{ $t('tournament.transfer.confirm_approve') }}</p>
        <div>
          <label class="block text-sm font-medium text-surface-700 mb-1">{{ $t('tournament.transfer.select_tournament') }}</label>
          <Select
            v-model="approveTournamentId"
            :options="approveTournamentOptions"
            option-label="label"
            option-value="id"
            :placeholder="$t('tournament.transfer.select_tournament')"
            :loading="approveTournamentsState === 'loading'"
            overlay-class="w-min max-w-[calc(100vw-2rem)]"
            class="w-full"
            @change="onApproveTournamentChange"
          >
            <template #value="{ placeholder }">
              <span class="block min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ selectedLabel(approveTournamentOptions, approveTournamentId) ?? placeholder }}</span>
            </template>
            <template #option="{ option }">
              <span class="min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ option.label }}</span>
            </template>
          </Select>
          <p
            v-if="approveTournamentsState === 'loaded' && approveTournaments.length === 0"
            data-testid="league-transfer-approve-tournaments-empty"
            class="mt-1 text-sm text-surface-500"
          >
            {{ $t('tournament.transfer.empty_approve_tournaments') }}
          </p>
          <DashboardErrorState
            v-if="approveTournamentsState === 'error'"
            testid="league-transfer-approve-tournaments-error-state"
            @retry="loadApproveTournaments"
          />
        </div>
        <div>
          <label class="block text-sm font-medium text-surface-700 mb-1">{{ $t('tournament.transfer.target_division') }}</label>
          <Select
            v-model="approveDivisionId"
            :options="approveDivisions"
            option-label="name"
            option-value="id"
            :placeholder="$t('tournament.transfer.target_division')"
            :disabled="approveDivisions.length === 0"
            :loading="approveDivisionsState === 'loading'"
            overlay-class="w-min max-w-[calc(100vw-2rem)]"
            class="w-full"
          >
            <template #value="{ placeholder }">
              <span class="block min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ approveDivisionName ?? placeholder }}</span>
            </template>
            <template #option="{ option }">
              <span class="min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ option.name }}</span>
            </template>
          </Select>
          <p
            v-if="approveDivisionsState === 'loaded' && approveDivisions.length === 0"
            data-testid="league-transfer-approve-divisions-empty"
            class="mt-1 text-sm text-surface-500"
          >
            {{ $t('tournament.transfer.empty_divisions') }}
          </p>
          <DashboardErrorState
            v-if="approveDivisionsState === 'error'"
            testid="league-transfer-approve-divisions-error-state"
            @retry="loadApproveDivisions"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('common.cancel')" severity="secondary" outlined @click="showApproveDialog = false" />
        <Button
          :label="$t('tournament.transfer.approve')"
          icon="pi pi-check"
          :loading="approveSaving"
          :disabled="approveSaving || !approveTournamentId || !approveDivisionId || isLocked(approveTarget?.id)"
          @click="doApprove"
        />
      </template>
    </Dialog>
  </div>
</template>
