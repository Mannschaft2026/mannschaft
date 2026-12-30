/**
 * 試合メンバー表 composable（F08.7.1/05）。
 *
 * 対象 API:
 *   GET    /api/v1/tournaments/{tId}/matches/{matchId}/rosters/me
 *   GET    /api/v1/tournaments/{tId}/matches/{matchId}/rosters/me/candidates （選手候補・代表者のみ）
 *   PUT    /api/v1/tournaments/{tId}/matches/{matchId}/rosters/me
 *   POST   /api/v1/tournaments/{tId}/matches/{matchId}/rosters/me/apply-template
 *   GET    /api/v1/tournaments/{tId}/matches/{matchId}/rosters          （主催者）
 *   PATCH  /api/v1/tournaments/{tId}/matches/{matchId}                  （締切設定）
 */
import { toValue, type MaybeRefOrGetter } from 'vue'
import { resolveApiErrorMessage } from '~/utils/resolveApiErrorMessage'
import type {
  FixtureRosterResponse,
  RosterCandidate,
  OrganizerRosterView,
  SubmitRosterRequest,
  ApplyRosterTemplateRequest,
} from '~/types/tournament'

/**
 * 注意: 本 composable は useNotification（PrimeVue useToast＝inject）を内部で呼ぶため、
 * 必ず setup（または setup と同期の onMounted 等）で呼ぶこと。クリックハンドラ等
 * setup 外から呼ぶと `No PrimeVue Toast provided!` で失敗する。
 * 試合 ID は実行時に決まるため ref / getter で受け、各 API 呼び出しの時点で評価する。
 */
export function useMatchRoster(tournamentId: number, matchId: MaybeRefOrGetter<number | null>) {
  const api = useApi()
  const notification = useNotification()
  const { t, te } = useI18n()

  /**
   * 提出・テンプレ適用の失敗文言。TOUR_021（在籍外）/ 063（重複）/ 064（相手チームが登録済み）は固有文言、
   * それ以外は従来の汎用文言（unresolvedKey）に落とす。
   */
  function rosterErrorMessage(err: unknown, genericKey: string): string {
    const code = (err as { data?: { error?: { code?: string } } } | null)?.data?.error?.code
    if (!code) return t(genericKey)
    return resolveApiErrorMessage({ t, te }, code, undefined, undefined, genericKey)
  }

  /** 呼び出し時点の試合 ID でベース URL を組み立てる（未選択なら例外） */
  function basePath(): string {
    const id = toValue(matchId)
    if (id === null || id === undefined) {
      throw new Error('useMatchRoster: matchId が未選択です')
    }
    return `/api/v1/tournaments/${tournamentId}/matches/${id}`
  }

  const myRoster = ref<FixtureRosterResponse | null>(null)
  const allRosters = ref<OrganizerRosterView[]>([])
  const loadingMy = ref(false)
  const loadingAll = ref(false)
  const submitting = ref(false)
  const applyingTemplate = ref(false)
  const updatingDeadline = ref(false)

  // ===== 自チームメンバー表取得 =====

  async function getMyRoster(): Promise<FixtureRosterResponse | null> {
    loadingMy.value = true
    try {
      const res = await api<{ data: FixtureRosterResponse }>(`${basePath()}/rosters/me`)
      myRoster.value = res.data
      return res.data
    } catch (err) {
      notification.error(t('tournament.roster.error.load_failed'))
      throw err
    } finally {
      loadingMy.value = false
    }
  }

  // ===== 選手候補（代表者のみ・提出者のチームの割当可能メンバー） =====

  async function getCandidates(): Promise<RosterCandidate[]> {
    const res = await api<{ data: RosterCandidate[] }>(`${basePath()}/rosters/me/candidates`)
    return res.data
  }

  // ===== 自チームメンバー表提出 =====

  async function submitMyRoster(request: SubmitRosterRequest): Promise<FixtureRosterResponse> {
    submitting.value = true
    try {
      const res = await api<{ data: FixtureRosterResponse }>(`${basePath()}/rosters/me`, {
        method: 'PUT',
        body: request,
      })
      myRoster.value = res.data
      notification.success(t('tournament.roster.submit_success'))
      return res.data
    } catch (err) {
      notification.error(rosterErrorMessage(err, 'tournament.roster.error.submit_failed'))
      throw err
    } finally {
      submitting.value = false
    }
  }

  // ===== テンプレ適用（1 タップ） =====

  async function applyTemplate(req: ApplyRosterTemplateRequest): Promise<FixtureRosterResponse> {
    applyingTemplate.value = true
    try {
      const res = await api<{ data: FixtureRosterResponse }>(`${basePath()}/rosters/me/apply-template`, {
        method: 'POST',
        body: req,
      })
      myRoster.value = res.data
      notification.success(t('tournament.roster.apply_template_success'))
      const skipped = res.data.skippedPlayerCount ?? 0
      if (skipped > 0) {
        notification.warn(t('tournament.roster.skipped_players', { count: skipped }))
      }
      return res.data
    } catch (err) {
      notification.error(rosterErrorMessage(err, 'tournament.roster.error.apply_template_failed'))
      throw err
    } finally {
      applyingTemplate.value = false
    }
  }

  // ===== 全チームメンバー表閲覧（主催者） =====

  async function getAllRosters(isCurrent: () => boolean = () => true): Promise<OrganizerRosterView[]> {
    loadingAll.value = true
    try {
      const res = await api<{ data: OrganizerRosterView[] }>(`${basePath()}/rosters`)
      if (isCurrent()) allRosters.value = res.data
      return res.data
    } catch (err) {
      if (isCurrent()) notification.error(t('tournament.roster.error.load_all_failed'))
      throw err
    } finally {
      if (isCurrent()) loadingAll.value = false
    }
  }

  // ===== 提出締切設定（主催者） =====

  async function updateDeadline(rosterDeadline: string | null): Promise<void> {
    updatingDeadline.value = true
    try {
      await api(basePath(), {
        method: 'PATCH',
        body: { rosterDeadline },
      })
      notification.success(t('tournament.roster.deadline_updated'))
    } catch (err) {
      notification.error(t('tournament.roster.error.update_deadline_failed'))
      throw err
    } finally {
      updatingDeadline.value = false
    }
  }

  // ===== ヘルパー =====

  /** 現在時刻と rosterDeadline を比較し締切済みかどうかを返す */
  function isDeadlinePassed(deadline: string | null): boolean {
    if (!deadline) return false
    return new Date(deadline) < new Date()
  }

  return {
    myRoster,
    allRosters,
    loadingMy,
    loadingAll,
    submitting,
    applyingTemplate,
    updatingDeadline,
    getMyRoster,
    getCandidates,
    submitMyRoster,
    applyTemplate,
    getAllRosters,
    updateDeadline,
    isDeadlinePassed,
  }
}
