import { getApiErrorCode } from '~/utils/loadError'

export interface SupporterItem {
  userId: number
  fullName: string
  avatarUrl: string | null
  followedAt: string
}

export interface ApplicationItem {
  id: number
  userId: number
  fullName: string
  avatarUrl: string | null
  message: string | null
  status: 'PENDING' | 'APPROVED' | 'REJECTED'
  createdAt: string
}

/** 一括承認の上限（BE `BulkApproveRequest` の 100 件と同じ）。 */
export const BULK_APPROVE_MAX = 100

/** 申請一覧の 1 ページの件数（BE の既定と同じ）。 */
const APPLICATIONS_PAGE_SIZE = 50

/** 承認の失敗のうち、理由をパネルに出すもの（CMP-261010-1128 AC-1128-35）。 */
const APPROVE_ERROR_KEYS: Record<string, string> = {
  TEAM_004: 'scope_settings.applications.approveBlocked',
  MEMBERSHIP_ACTIVE_EXISTS: 'scope_settings.applications.approveAlreadyMember',
}

export function useSupporterManagement(
  scopeType: Ref<'team' | 'organization'>,
  scopeId: Ref<string>,
  options: { scopeNotFoundOnDenied?: boolean } = {},
) {
  const { markIfDenied } = useScopeNotFound()
  /** 主取得の 403/404 を共通「見つかりません」へ回す（有効時のみ。CMP-261125-1108） */
  const denied = (e: unknown) => options.scopeNotFoundOnDenied === true && markIfDenied(e)
  const teamApi = useTeamApi()
  const orgApi = useOrganizationApi()
  const notification = useNotification()
  const { t } = useI18n()
  const { handleApiError } = useErrorHandler()

  const autoApprove = ref(false)
  const settingsLoading = ref(false)
  const settingsSaving = ref(false)

  const supporters = ref<SupporterItem[]>([])
  const supportersLoading = ref(false)

  const applications = ref<ApplicationItem[]>([])
  const applicationsLoading = ref(false)
  const applicationsLoadingMore = ref(false)
  /**
   * 申請一覧の取得に失敗した。正常な 0 件と区別し、パネルがエラーと再試行を出す（既存の一覧・選択は消さない）。
   * 次の取得の成功で false に戻る。
   */
  const applicationsError = ref(false)
  /** 読み込み済みの最後のページ（0 始まり）と、BE が返した総ページ数。「さらに表示」の可否に使う。 */
  const loadedApplicationPage = ref(-1)
  const applicationTotalPages = ref(0)
  let applicationsSeq = 0

  const selectedApplicationIds = ref<number[]>([])
  const bulkApproving = ref(false)
  const processingIds = ref<number[]>([])
  /** 直近の承認が失敗した理由の文言キー。次の承認の成功で消す。 */
  const approveErrorKey = ref<string | null>(null)

  /** 理由を出せる失敗はパネルに出し、それ以外は従来どおり共通のエラー処理へ回す。 */
  function handleApproveError(error: unknown, context: string) {
    const key = APPROVE_ERROR_KEYS[getApiErrorCode(error) ?? '']
    if (key) approveErrorKey.value = key
    else handleApiError(error, context)
  }

  const pendingApplications = computed(() => applications.value.filter((a) => a.status === 'PENDING'))
  // 再取得に失敗している間は追加ページを取らない（処理で前ページへ繰り上がった申請を飛ばさない）。読み込み済み範囲の再取得が成功すれば再開する
  const hasMoreApplications = computed(() =>
    !applicationsError.value && loadedApplicationPage.value + 1 < applicationTotalPages.value)
  /** 一括承認を押せるか（選択が 1〜100 件のとき。BE の上限と揃える）。 */
  const canBulkApprove = computed(() =>
    !bulkApproving.value
    && selectedApplicationIds.value.length >= 1
    && selectedApplicationIds.value.length <= BULK_APPROVE_MAX
    && !selectedApplicationIds.value.some((id) => processingIds.value.includes(id)))

  function isTeam() {
    return scopeType.value === 'team'
  }

  async function fetchSettings() {
    settingsLoading.value = true
    try {
      const res = isTeam()
        ? await teamApi.getSupporterSettings(scopeId.value)
        : await orgApi.getSupporterSettings(scopeId.value)
      autoApprove.value = res.data.autoApprove
    } catch (e) {
      if (denied(e)) return
      // 設定が取得できない場合はデフォルト値を使用
    } finally {
      settingsLoading.value = false
    }
  }

  async function saveAutoApprove(value: boolean) {
    settingsSaving.value = true
    try {
      if (isTeam()) {
        await teamApi.updateSupporterSettings(scopeId.value, { autoApprove: value })
      } else {
        await orgApi.updateSupporterSettings(scopeId.value, { autoApprove: value })
      }
      autoApprove.value = value
      notification.success(t(value ? 'scope_detail.supporters.auto_approve_on' : 'scope_detail.supporters.auto_approve_off'))
    } catch (error) {
      handleApiError(error, 'サポーター設定更新')
      autoApprove.value = !value
    } finally {
      settingsSaving.value = false
    }
  }

  async function fetchSupporters() {
    supportersLoading.value = true
    try {
      const res = isTeam()
        ? await teamApi.getSupporters(scopeId.value)
        : await orgApi.getSupporters(scopeId.value)
      supporters.value = res.data
    } catch (e) {
      supporters.value = []
      if (denied(e)) return
    } finally {
      supportersLoading.value = false
    }
  }

  function fetchApplicationPage(page: number) {
    // 自動承認の設定に関係なく、PENDING だけを状態で絞って取る（処理済みが先頭ページを埋めても古い PENDING に届く）
    const params = { page, size: APPLICATIONS_PAGE_SIZE, status: 'PENDING' as const }
    return isTeam()
      ? teamApi.getSupporterApplications(scopeId.value, params)
      : orgApi.getSupporterApplications(scopeId.value, params)
  }

  /** 残っている PENDING に無い ID（他の管理者が処理済みなど）を選択から外す。 */
  function pruneSelection() {
    const remaining = new Set(pendingApplications.value.map((a) => a.id))
    selectedApplicationIds.value = selectedApplicationIds.value.filter((id) => remaining.has(id))
  }

  /**
   * 申請一覧（PENDING）を先頭から `upToPage` ページ目まで取り直す。承認・却下の後は、読み込み済みのページまで
   * 取り直して、後ろのページで選んだ申請を無駄に外さない。最後に残っている PENDING に無い選択を整理する。
   */
  async function fetchApplications(upToPage = 0, opts: { silent?: boolean } = {}) {
    const seq = ++applicationsSeq
    applicationsLoading.value = true
    try {
      const items: ApplicationItem[] = []
      let page = 0
      let totalPages = 0
      let loaded = -1
      do {
        const res = await fetchApplicationPage(page)
        if (seq !== applicationsSeq) return
        items.push(...res.data)
        totalPages = res.meta?.totalPages ?? 0
        loaded = page
        page += 1
      } while (page <= upToPage && page < totalPages)
      applications.value = items
      applicationsError.value = false
      loadedApplicationPage.value = loaded
      applicationTotalPages.value = totalPages
      pruneSelection()
    } catch (e) {
      if (seq !== applicationsSeq) return
      // 失敗は 0 件と区別する。読み込み済みの一覧・ページ情報・選択は消さない（承認・却下の直後の再取得が途中で失敗しても残る）
      if (denied(e)) return
      applicationsError.value = true
      // 処理失敗の直後の取り直し（silent）は、直前の失敗トーストと重ねない。失敗は applicationsError のエラー表示と再試行で示す
      if (!opts.silent) handleApiError(e, 'サポーター申請一覧')
    } finally {
      if (seq === applicationsSeq) applicationsLoading.value = false
    }
  }

  /** 失敗した申請一覧の再取得（読み込み済みのページまで取り直す）。 */
  function retryApplications() {
    return fetchApplications(Math.max(loadedApplicationPage.value, 0))
  }

  /** 「さらに表示」: 次のページの PENDING を足す。 */
  async function loadMoreApplications() {
    if (!hasMoreApplications.value || applicationsLoadingMore.value || applicationsLoading.value) return
    const seq = applicationsSeq
    const next = loadedApplicationPage.value + 1
    applicationsLoadingMore.value = true
    try {
      const res = await fetchApplicationPage(next)
      if (seq !== applicationsSeq) return
      // 別の管理者の処理で並びがずれても重複して並べない
      const known = new Set(applications.value.map((a) => a.id))
      applications.value = [...applications.value, ...res.data.filter((a) => !known.has(a.id))]
      loadedApplicationPage.value = next
      applicationTotalPages.value = res.meta?.totalPages ?? applicationTotalPages.value
    } catch (e) {
      // 古い要求（取り直しで世代が進んだ後）の失敗は無視する。403/404 で「見つかりません」へ切り替えたり、通知したりしない
      if (seq !== applicationsSeq) return
      if (denied(e)) return
      handleApiError(e, 'サポーター申請一覧')
    } finally {
      applicationsLoadingMore.value = false
    }
  }

  /**
   * 処理（承認・却下・一括承認）の成功が確定した ID を、旧一覧と選択から外す。再取得の成否に関係なく行う
   * （再取得が失敗して旧一覧を保っても、処理済みの申請を再送できない。未処理の申請と選択は保つ）。
   */
  function removeProcessed(ids: number[]) {
    const done = new Set(ids)
    applications.value = applications.value.filter((a) => !done.has(a.id))
    selectedApplicationIds.value = selectedApplicationIds.value.filter((id) => !done.has(id))
  }

  /**
   * 処理（承認・却下・一括承認）の失敗後に、申請一覧（PENDING）を取り直して選択を整理する。
   * 他の管理者が先に処理した（処理済み・存在しない）申請の行と選択を残さず、一括承認の残りを再度送れるようにする。
   * 取り直しの失敗は fetchApplications が一覧を保持したままエラー状態にする（再試行できる）。自動で再送はしない。
   */
  async function refreshAfterFailure() {
    await fetchApplications(Math.max(loadedApplicationPage.value, 0), { silent: true })
  }

  async function approve(applicationId: number) {
    // 一括承認中、または同じ申請を処理中は受け付けない（同じ申請への要求を並行して送らない）
    if (bulkApproving.value || processingIds.value.includes(applicationId)) return
    processingIds.value.push(applicationId)
    selectedApplicationIds.value = selectedApplicationIds.value.filter((id) => id !== applicationId)
    try {
      if (isTeam()) {
        await teamApi.approveSupporterApplication(scopeId.value, applicationId)
      } else {
        await orgApi.approveSupporterApplication(scopeId.value, applicationId)
      }
      approveErrorKey.value = null
      removeProcessed([applicationId])
      notification.success(t('scope_detail.supporters.approved'))
      await Promise.all([fetchApplications(loadedApplicationPage.value), fetchSupporters()])
    } catch (error) {
      handleApproveError(error, 'サポーター承認')
      await refreshAfterFailure()
    } finally {
      processingIds.value = processingIds.value.filter((id) => id !== applicationId)
    }
  }

  async function reject(applicationId: number) {
    // 一括承認中、または同じ申請を処理中は受け付けない（同じ申請への要求を並行して送らない）
    if (bulkApproving.value || processingIds.value.includes(applicationId)) return
    processingIds.value.push(applicationId)
    selectedApplicationIds.value = selectedApplicationIds.value.filter((id) => id !== applicationId)
    try {
      if (isTeam()) {
        await teamApi.rejectSupporterApplication(scopeId.value, applicationId)
      } else {
        await orgApi.rejectSupporterApplication(scopeId.value, applicationId)
      }
      removeProcessed([applicationId])
      notification.success(t('scope_detail.supporters.rejected'))
      await fetchApplications(loadedApplicationPage.value)
    } catch (error) {
      handleApiError(error, 'サポーター却下')
      await refreshAfterFailure()
    } finally {
      processingIds.value = processingIds.value.filter((id) => id !== applicationId)
    }
  }

  async function bulkApprove() {
    if (!canBulkApprove.value) return
    const ids = [...selectedApplicationIds.value]
    bulkApproving.value = true
    try {
      if (isTeam()) {
        await teamApi.bulkApproveSupporterApplications(scopeId.value, ids)
      } else {
        await orgApi.bulkApproveSupporterApplications(scopeId.value, ids)
      }
      approveErrorKey.value = null
      removeProcessed(ids)
      notification.success(t('scope_detail.supporters.bulk_approved', { count: ids.length }, ids.length))
      await Promise.all([fetchApplications(loadedApplicationPage.value), fetchSupporters()])
    } catch (error) {
      handleApproveError(error, 'サポーター一括承認')
      await refreshAfterFailure()
    } finally {
      bulkApproving.value = false
    }
  }

  /** 全選択は読み込み済みの PENDING の先頭 100 件まで（一括承認の上限）。選び切っていれば全解除する。 */
  function toggleSelectAll() {
    if (bulkApproving.value) return
    const selectable = pendingApplications.value
      .filter((a) => !processingIds.value.includes(a.id))
      .slice(0, BULK_APPROVE_MAX)
      .map((a) => a.id)
    const allSelected = selectable.length > 0 && selectable.every((id) => selectedApplicationIds.value.includes(id))
    selectedApplicationIds.value = allSelected ? [] : selectable
  }

  function toggleSelect(id: number) {
    if (bulkApproving.value || processingIds.value.includes(id)) return
    if (selectedApplicationIds.value.includes(id)) {
      selectedApplicationIds.value = selectedApplicationIds.value.filter((i) => i !== id)
    } else {
      selectedApplicationIds.value.push(id)
    }
  }

  async function init() {
    await Promise.all([fetchSettings(), fetchApplications(), fetchSupporters()])
  }

  return {
    autoApprove,
    settingsLoading,
    settingsSaving,
    supporters,
    supportersLoading,
    applications,
    applicationsLoading,
    applicationsLoadingMore,
    applicationsError,
    retryApplications,
    hasMoreApplications,
    canBulkApprove,
    loadMoreApplications,
    selectedApplicationIds,
    bulkApproving,
    approveErrorKey,
    processingIds,
    pendingApplications,
    saveAutoApprove,
    approve,
    reject,
    bulkApprove,
    toggleSelectAll,
    toggleSelect,
    init,
  }
}
