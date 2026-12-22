import type {
  OrgTeam,
  OrgPermissionGroup,
  OrgBasicInfoDto,
  OrgHierarchyDto,
  OrgLocationDto,
  OrgVisibilityDto,
  OrgMetadataDto,
  OrgTimestampsDto,
  OrgSocialDto,
} from '~/types/organization'
import { createLatestGuard } from '~/utils/latestRequest'
import { isScopeNotFound } from '~/utils/loadError'

// Wave 3-B: OrganizationResponse ネスト構造に対応
export interface OrgDetail {
  /**
   * URL 識別子（カスタムスラッグ）。実体は slug と同値の string 型。
   * BE #1547 slug移行対応（旧 UUID public_id 方式は廃止済み・project_url_identifier_slug_canonical）。
   */
  id: string
  /**
   * 組織の内部 BIGINT ID（F09.19.10）。URL には使わない（URL 識別子は上記 id/slug が正準）。
   * Spotlight 掲載面など BE が Long スコープ ID を要求する内部連携専用に使用する。
   */
  numericId?: number
  basicInfo?: OrgBasicInfoDto
  hierarchy?: OrgHierarchyDto
  location?: OrgLocationDto
  visibility?: OrgVisibilityDto
  metadata?: OrgMetadataDto
  timestamps?: OrgTimestampsDto
  /**
   * サポーター人数（CMP-261004-1942/1943）。BE OrganizationResponse.social.supporterCount に
   * 一本化し、旧フラット supporterCount は廃止した（移行完了）。
   */
  social?: OrgSocialDto
  description?: string | null
}

/**
 * 詳細の取り直し結果（CMP-261010-1127 AC-27。チームの fetchTeam と同形）。
 *  ok 反映した / denied 403・404 で詳細を閉じた / failed その他の失敗（例外は投げない） / stale 後発・別スコープに追い越された
 */
export type OrgFetchResult = 'ok' | 'denied' | 'failed' | 'stale'

export function useOrgDetail(orgId: Ref<string>) {
  const orgApi = useOrganizationApi()
  const notification = useNotification()
  const { handleApiError } = useErrorHandler()
  const { t } = useI18n()

  const org = ref<OrgDetail | null>(null)
  const orgTeams = ref<OrgTeam[]>([])
  const orgTeamsError = ref(false)
  const orgTeamsLoading = ref(false)
  const permissionGroups = ref<OrgPermissionGroup[]>([])
  const loading = ref(false)
  /**
   * 詳細取得が 403/404（非所属・権限なし）だった。シェルは共通の「見つかりません」を出す
   * （CMP-261125-1108。エラートースト・再試行は出さない）。slug 変更・取得成功で false に戻る。
   */
  const detailDenied = ref(false)

  // フォロー（サポーター）状態の取得・申請・解除はページ側の `useScopeFollowWiring` に一本化
  // （CMP-261001-0835。権限再取得 loadPermissions との結線をページ単位で持つため）。
  const showLeaveConfirm = ref(false)

  /**
   * MEMBER 参加申請（柱③-A・CMP-260901-1538）。
   * 申請者本人は PENDING 中に取り消せる（CMP-260909-1033）。
   *
   * 自分の申請状態の取得・送信は `useJoinRequestSelfStatus` に一本化している
   * （Codex 検分第1巡 P1-1: 取得失敗を NONE に潰す fail-open を是正）。
   */
  const {
    joinRequestStatus,
    joinRequestLoading,
    withdrawLoading: joinRequestWithdrawLoading,
    fetchJoinRequestStatus: fetchJoinRequestStatusRaw,
    applyJoinRequest: applyJoinRequestRaw,
    withdrawPendingJoinRequest,
  } = useJoinRequestSelfStatus('organization')

  /**
   * 組織詳細の取得（CMP-261004-1942/1943）。
   *
   * - 静かな再取得: 既に org が取得済み（null でない）なら `loading` を立てない。
   *   応援・解除後の人数取り直しで全画面スピナーを出し、ヘッダ・確認ダイアログを
   *   一瞬消さないため（AC-1/AC-2）。
   * - 世代ガード: 「最後に発行した要求」かつ「スコープが要求時と同じ」応答だけを反映する（AC-5）。
   *   スコープ一致だけでは、同一スコープの取り直し①（応援後・1人）が遅延中に取り直し②（解除後・0人）が
   *   先に反映されると、後着の①で古い人数に戻る。A→B→A の切替でも古い A の応答が新しい A を上書きする。
   *   403 で詳細を閉じた後に、それより前に発行した要求の遅延 200 が詳細を再表示することも防ぐ。
   *   （連番は useRoleAccess と同じ作法）
   * - AC-11: 取得失敗が 403（権限喪失）のときは org を null にして保護された詳細表示を閉じる。
   */
  let fetchOrgSeq = 0
  async function fetchOrg(): Promise<OrgFetchResult> {
    const seq = ++fetchOrgSeq
    const requestedId = orgId.value
    const isCurrent = () => seq === fetchOrgSeq && orgId.value === requestedId
    const quiet = org.value !== null
    if (!quiet) loading.value = true
    try {
      const result = await orgApi.getOrganization(requestedId)
      if (!isCurrent()) return 'stale'
      org.value = result.data as OrgDetail
      detailDenied.value = false
      return 'ok'
    } catch (error) {
      if (!isCurrent()) return 'stale'
      // 403/404 は共通の「見つかりません」表示（CMP-261125-1108）。トーストは出さない。
      // 404 の旧 slug（MOVED）解決は呼び出し側（loadShellData）が org=null を見て先に試す。
      if (isScopeNotFound(error)) {
        org.value = null
        detailDenied.value = true
        return 'denied'
      }
      detailDenied.value = false
      handleApiError(error, '組織詳細取得')
      return 'failed'
    } finally {
      // 後発の要求が無いときだけ解く（後発がある場合はその要求の完了で解く）
      if (seq === fetchOrgSeq) loading.value = false
    }
  }

  /**
   * 所属チーム一覧の取得（F01.2.1 8-C 検分で根治）。
   *
   * - 世代ガード: 最後に発行した要求、かつ要求時と同じ組織の応答だけを反映する。割当の連続・承認後・グループ編集後・
   *   組織切替で再取得が重なっても、古い応答が最新の所属を上書きしない（一括割当の対象を誤らせない）。
   * - 失敗は握りつぶさない: `orgTeamsError` を立てて公開し、直前の一覧は空に差し替えない
   *   （「該当チームなし」と取得失敗を区別するため。一覧側が再試行を出す）。次の成功でエラーは消える。
   * - `orgTeamsLoading`: 最新の要求が終わるまで立つ。呼び出し側は完了まで操作を止められる。
   */
  const orgTeamsGuard = createLatestGuard()
  async function fetchOrgTeams() {
    const isLatest = orgTeamsGuard.next()
    const requestedId = orgId.value
    const isCurrent = () => isLatest() && orgId.value === requestedId
    orgTeamsLoading.value = true
    try {
      const result = await orgApi.getTeamsInOrg(requestedId)
      if (!isCurrent()) return
      orgTeams.value = result.data
      orgTeamsError.value = false
    } catch {
      if (!isCurrent()) return
      orgTeamsError.value = true
    } finally {
      if (isLatest()) orgTeamsLoading.value = false
    }
  }

  async function fetchPermissionGroups() {
    try {
      const result = await orgApi.getPermissionGroups(orgId.value)
      permissionGroups.value = result.data
    } catch {
      permissionGroups.value = []
    }
  }

  async function fetchJoinRequestStatus(roleName: Ref<string | null>) {
    if (roleName.value) return
    if (org.value?.visibility?.visibility !== 'PUBLIC') return
    if (!org.value?.numericId) return
    await fetchJoinRequestStatusRaw(org.value.numericId)
  }

  async function applyJoinRequest() {
    if (!org.value?.numericId) return
    await applyJoinRequestRaw(org.value.numericId)
  }

  async function withdrawJoinRequest() {
    if (!org.value?.numericId) return
    await withdrawPendingJoinRequest(org.value.numericId)
  }

  async function leaveOrganization() {
    try {
      await orgApi.leaveOrganization(orgId.value)
      notification.success(t('orgShell.action.left'))
      navigateTo('/dashboard')
    } catch (error) {
      handleApiError(error, '組織退出')
    } finally {
      showLeaveConfirm.value = false
    }
  }

  return {
    org,
    orgTeams,
    orgTeamsError,
    orgTeamsLoading,
    permissionGroups,
    loading,
    detailDenied,
    joinRequestStatus,
    joinRequestLoading,
    joinRequestWithdrawLoading,
    showLeaveConfirm,
    fetchOrg,
    fetchOrgTeams,
    fetchPermissionGroups,
    fetchJoinRequestStatus,
    applyJoinRequest,
    withdrawJoinRequest,
    leaveOrganization,
  }
}
