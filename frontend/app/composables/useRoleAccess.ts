type RoleName = 'ADMIN' | 'DEPUTY_ADMIN' | 'MEMBER' | 'SUPPORTER' | 'GUEST'

interface EffectivePermissions {
  roleName: RoleName
  permissions: string[]
  /**
   * 対象スコープの ADMIN 割当があるか（BE の AccessControlService.isAdmin と同じ判定）。
   * roleName は対象スコープの実ロール（運営ロールは返らない）。
   * 旧 BE は返さない（undefined）。
   */
  scopeAdmin?: boolean
  /**
   * ADMIN 専用権限（MANAGE_ORG_AFFILIATION 等）を含む権限グループの作成・更新・割当（付与・剥奪）ができるか。
   * BE の AccessControlService#canActAsScopeAdminOnly（スコープ ADMIN 本人で、かつ SYSTEM_ADMIN でない）。
   * SYSTEM_ADMIN 兼任者は scopeAdmin=true でも false。旧 BE は返さない（undefined）。
   */
  canGrantAdminOnlyPermissions?: boolean
  /** 作成 API と同じ、対象スコープの投票セッション作成可否。旧 BE では省略される。 */
  canCreateVoteSession?: boolean
  /**
   * 対象スコープの ADMIN または DEPUTY_ADMIN か（BE の AccessControlService#isAdminOrAbove）。
   * SYSTEM_ADMIN 単独は false、SYSTEM_ADMIN とスコープ ADMIN/DEPUTY_ADMIN の兼任は true。旧 BE は返さない（undefined）。
   */
  scopeAdminOrDeputy?: boolean
  /**
   * 対象チームの予約を管理できるか（BE の ReservationManageAccessGate#canManage と同じ値。CMP-261225-0240）。
   * ADMIN、または MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN で、かつチームに在籍する有効な人。
   * 返さない旧 BE・組織スコープでは undefined。
   */
  canManageReservations?: boolean
  /**
   * 対象スコープの募集を管理できるか（BE の RecruitmentManageAccessGate#canManage と同じ値。CMP-261217-1436）。
   * 在籍中の ADMIN、または MANAGE_RECRUITMENTS を持つ在籍中の DEPUTY_ADMIN。SYSTEM_ADMIN 単独は false。
   * チームと組織の両方で返す。返さない旧 BE では undefined。
   */
  canManageRecruitments?: boolean
  /**
   * クイック確認（確認通知）を管理できるか（CMP-261020-1531。BE の hasAdminOrPermissionInScope(…, SEND_NOTIFICATION)、
   * 送信・宛先プレビューの門と同じ値）。チームと組織の両方で返す。返さない旧 BE では undefined。
   */
  canManageConfirmable?: boolean
}

/** 募集の管理の権限名（ADMIN は自動付与、DEPUTY_ADMIN は権限グループで手動付与）。 */
const RECRUITMENT_MANAGE_PERMISSION = 'MANAGE_RECRUITMENTS'

export function useRoleAccess(
  scopeType: 'team' | 'organization',
  scopeId: Ref<string> | string,
  options: { watchScope?: boolean } = {},
) {
  const api = useApi()
  const auth = useAuthStore()
  const permissions = ref<string[]>([])
  const roleName = ref<RoleName | null>(null)
  const scopeAdminFromApi = ref<boolean | null>(null)
  const canGrantFromApi = ref<boolean | null>(null)
  const voteCreationAccess = shallowRef<{ scopeId: string; allowed: boolean } | null>(null)
  const scopeAdminOrDeputyFromApi = ref<boolean | null>(null)
  /** 予約の管理可否（BE の門の値）。取得したスコープと組で持ち、別スコープの値を使わない。 */
  const manageReservationsAccess = shallowRef<{ scopeId: string; allowed: boolean | null } | null>(null)
  /** 募集の管理可否（BE の門の値）。取得したスコープと組で持ち、別スコープの値を使わない（CMP-261217-1436）。 */
  const manageRecruitmentsAccess = shallowRef<{ scopeId: string; allowed: boolean | null } | null>(null)
  /**
   * クイック確認の管理可否（BE の判定値）と、その取得元スコープ。返さない旧 BE は allowed=null、未取得・取得失敗は null。
   * 反映のたびに新しい値か null で必ず上書きし、旧い true を残さない（CMP-261020-1531 AC-05(c)）。
   * 取得元スコープを持つのは、異なるスコープの資格を使用しないための一致確認（資格は取得元と現在のスコープが一致する間だけ使う）。
   */
  const confirmableAccess = shallowRef<{ scopeId: string; allowed: boolean | null } | null>(null)
  /**
   * クイック確認の資格の世代。スコープが変わるたびに進め、切替前に出した要求の応答では資格を復元しない。
   * watchScope:false では requestSeq を進めない（他の権限値の手動取得の契約を変えない）ため、資格の失効だけ別に数える。
   */
  let confirmableEpoch = 0
  const loading = ref(false)
  /**
   * ロール解決が完了したか（成功・失敗いずれでも true）。roleName=null は「読込中」「未所属」
   * 「取得失敗」で同じになるため、呼び出し元がこの2つの状態で区別する（CMP-261013-1226）。
   */
  const roleResolved = ref(false)
  /** 直近のロール解決が失敗したか（roleResolved=true かつ true のとき取得失敗）。 */
  const roleLoadFailed = ref(false)
  /** 直近のロール解決の失敗の中身（失敗していなければ undefined）。403/404 と一時的な失敗を見分けるために使う。 */
  const roleLoadError = shallowRef<unknown>()

  const resolvedId = computed(() => isRef(scopeId) ? scopeId.value : scopeId)

  type LoadResult = { ok: true } | { ok: false; error: unknown }

  /**
   * 「最後の要求が勝つ」ための要求番号（CMP-261001-0835 検分修繕2）。
   * 永続シェルでのスコープ遷移やフォロー解除後の再取得で要求が重なると、古い応答が後から
   * 返って roleName/権限を上書きしうる。反映前に「最新の要求か・要求時のスコープのままか」を
   * 判定し、古い応答は反映しない。
   */
  let requestSeq = 0
  let latestRequest: Promise<LoadResult> | null = null

  /**
   * 権限取得の成否。
   *
   * - `ok: true`  … 正常応答（roleName が確定。MEMBER 等の「権限不足」も含む正常結果）
   * - `ok: false` … 取得失敗（例外・タイムアウト・5xx）。roleName は null のまま。
   *
   * F10.1.1 §5.2 / 05_decisions §5: 「権限不足（正常に false）」と「取得失敗」を
   * 区別するために導入。無言 catch で取得失敗を「権限なし」に倒すと、BE 障害時に
   * 管理者を誤って弾く（症状を隠す対処療法）ため、成否を呼び出し元へ正直に返す。
   *
   * 既存呼び出し元は戻り値を無視すれば従来どおり動作する（後方互換）。
   */
  function loadPermissions(): Promise<LoadResult> {
    // scopeId 未確定時は取得を行わない。判定材料が無いだけで「失敗」ではないため ok: true。
    if (!resolvedId.value) return Promise.resolve({ ok: true })
    const seq = ++requestSeq
    const request = runLoad(seq, resolvedId.value)
    latestRequest = request
    return request
  }

  async function runLoad(seq: number, requestedId: string): Promise<LoadResult> {
    const isCurrent = () => seq === requestSeq && resolvedId.value === requestedId
    const epoch = confirmableEpoch
    loading.value = true
    let result: LoadResult
    try {
      const base = scopeType === 'team' ? 'teams' : 'organizations'
      const response = await api<{ data: EffectivePermissions }>(
        `/api/v1/${base}/${requestedId}/me/permissions`,
      )
      if (isCurrent()) {
        permissions.value = response.data.permissions
        roleName.value = response.data.roleName
        scopeAdminFromApi.value = response.data.scopeAdmin ?? null
        roleResolved.value = true
        roleLoadFailed.value = false
        roleLoadError.value = undefined
        canGrantFromApi.value = response.data.canGrantAdminOnlyPermissions ?? null
        voteCreationAccess.value = {
          scopeId: requestedId,
          allowed: response.data.canCreateVoteSession ?? isScopeAdmin.value,
        }
        scopeAdminOrDeputyFromApi.value = response.data.scopeAdminOrDeputy ?? null
        manageReservationsAccess.value = {
          scopeId: requestedId,
          allowed: typeof response.data.canManageReservations === 'boolean' ? response.data.canManageReservations : null,
        }
        manageRecruitmentsAccess.value = {
          scopeId: requestedId,
          allowed: typeof response.data.canManageRecruitments === 'boolean' ? response.data.canManageRecruitments : null,
        }
        // 要求後にスコープが変わっていたら（元のスコープへ戻った場合を含む）資格は復元しない
        confirmableAccess.value = epoch === confirmableEpoch
          ? {
              scopeId: requestedId,
              allowed: typeof response.data.canManageConfirmable === 'boolean' ? response.data.canManageConfirmable : null,
            }
          : null
      }
      result = { ok: true }
    }
    catch (error) {
      // 取得失敗。権限なしに倒さず、roleName=null かつ ok=false を返す（症状を隠さない）。
      if (isCurrent()) {
        permissions.value = []
        roleName.value = null
        scopeAdminFromApi.value = null
        roleResolved.value = true
        roleLoadFailed.value = true
        roleLoadError.value = error
        canGrantFromApi.value = null
        voteCreationAccess.value = null
        scopeAdminOrDeputyFromApi.value = null
        manageReservationsAccess.value = null
        manageRecruitmentsAccess.value = null
        confirmableAccess.value = null
      }
      result = { ok: false, error }
    }
    finally {
      if (seq === requestSeq) loading.value = false
    }
    // 後発の要求に追い越された場合は、呼び出し元にも最新要求の成否を返す
    // （古い要求の成否で同期失敗を判定させない）。
    if (seq !== requestSeq && latestRequest) return latestRequest
    return result
  }

  const can = (permission: string): boolean => {
    return permissions.value.includes(permission)
  }

  const isAdmin = computed(() =>
    roleName.value === 'ADMIN',
  )

  /**
   * 対象スコープの ADMIN 割当があるか。スコープ ADMIN 専用の画面・操作の出し分けに使う
   * （BE が対象スコープの ADMIN 割当で 403 を返す操作）。
   * scopeAdmin を返さない旧 BE では roleName === 'ADMIN' で代用する。
   */
  const isScopeAdmin = computed(() =>
    scopeAdminFromApi.value ?? roleName.value === 'ADMIN',
  )

  /**
   * ADMIN 専用権限を含む権限グループを操作できるか（BE の checkScopeAdminOnly と同じ結果を BE が返す）。
   * 返さない旧 BE では roleName === 'ADMIN' で代用する。
   */
  const canGrantAdminOnlyPermissions = computed(() =>
    canGrantFromApi.value ?? roleName.value === 'ADMIN',
  )

  const canCreateVoteSession = computed(() => {
    const access = voteCreationAccess.value
    return !loading.value && access !== null && access.scopeId === resolvedId.value && access.allowed
  })

  /**
   * BE が返した予約の管理可否（CMP-261225-0240）。返さない旧 BE、未取得、取得失敗、別スコープの値は null。
   * 判定は useReservationPermission が行う（null のときだけロールと権限の式で代用する）。
   */
  const canManageReservationsFromApi = computed<boolean | null>(() => {
    const access = manageReservationsAccess.value
    return access !== null && access.scopeId === resolvedId.value ? access.allowed : null
  })

  /**
   * 募集の管理（作成・編集・公開・取り下げ・アーカイブ・配信対象・参加者管理・申込確定）とテンプレートの管理ができるか
   * （CMP-261217-1436）。BE が返す門の値 canManageRecruitments をそのまま使い、明示的な false を代用の式で上書きしない
   * （在籍を失ってロールだけ残る ADMIN は、権限の一覧に MANAGE_RECRUITMENTS があっても false）。
   * 値を返さない旧 BE だけ MANAGE_RECRUITMENTS の保有で代用する。取得中・未取得・取得失敗・別スコープの値は false。
   */
  const canManageRecruitments = computed(() => {
    const access = manageRecruitmentsAccess.value
    if (loading.value || access === null || access.scopeId !== resolvedId.value) return false
    return access.allowed ?? can(RECRUITMENT_MANAGE_PERMISSION)
  })

  const isAdminOrDeputy = computed(() =>
    isAdmin.value || roleName.value === 'DEPUTY_ADMIN',
  )

  /**
   * 対象スコープの管理者（ADMIN/DEPUTY_ADMIN）か。管理者 UI（活動統計の管理操作など）の出し分けに使う。
   * BE の scopeAdminOrDeputy（対象スコープの権限ロール割当）を使う。roleName は SYSTEM_ADMIN を返さない。
   * scopeAdminOrDeputy を返さない旧 BE では roleName が ADMIN/DEPUTY_ADMIN のときだけ true。
   */
  const canManageScope = computed(() =>
    scopeAdminOrDeputyFromApi.value ?? (roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'),
  )

  /**
   * 確認通知（クイック確認）を管理できるか（CMP-261020-1531）。BE が返す判定値
   * {@code canManageConfirmable}（送信・宛先プレビューの門 hasAdminOrPermissionInScope(…, SEND_NOTIFICATION) と同じ値）を
   * そのまま使い、明示的な false を代用の式で上書きしない。値を返さない旧 BE だけ
   * isScopeAdmin || (DEPUTY_ADMIN && SEND_NOTIFICATION) で代用する（委任なしの DEPUTY_ADMIN は false になる既知の制約）。
   * 未取得・取得失敗、または取得元スコープが現在のスコープと一致しない間（watchScope:false でのスコープ変更後、再取得前）は、
   * API の値も代用の式も使わず false にする。
   * サイドバー（access 'confirmable-manage'）・画面ガード（confirmable-notification-guard）・
   * 導線（ConfirmableCirculationGuide の表示）がここを参照し、判定を二重定義しない。
   */
  const canManageConfirmable = computed(() => {
    const access = confirmableAccess.value
    if (access === null || access.scopeId !== resolvedId.value) return false
    return access.allowed
      ?? (isScopeAdmin.value || (roleName.value === 'DEPUTY_ADMIN' && can('SEND_NOTIFICATION')))
  })

  /** ADMIN/DEPUTY_ADMIN/MEMBER は書き込み可（SUPPORTER/GUEST は不可） */
  const isMember = computed(() =>
    isAdminOrDeputy.value || roleName.value === 'MEMBER',
  )

  // scope/本人切替の瞬間に旧権限を破棄し、旧応答も反映させない。
  function invalidatePermissions() {
    ++requestSeq
    latestRequest = null
    roleName.value = null
    permissions.value = []
    scopeAdminFromApi.value = null
    canGrantFromApi.value = null
    voteCreationAccess.value = null
    scopeAdminOrDeputyFromApi.value = null
    manageReservationsAccess.value = null
    manageRecruitmentsAccess.value = null
    confirmableAccess.value = null
    roleResolved.value = false
    roleLoadFailed.value = false
    roleLoadError.value = undefined
    loading.value = false
  }
  if (isRef(scopeId)) {
    // 自動の再取得の有無（watchScope）とは分離して、スコープが変わったらクイック確認の資格を必ず失効させる
    // （watchScope:false で A → B → A と戻っても、再取得するまで A の資格を復活させない）。
    watch(scopeId, () => {
      ++confirmableEpoch
      confirmableAccess.value = null
    }, { flush: 'sync' })
  }
  if (isRef(scopeId) && options.watchScope !== false) {
    watch(scopeId, (newId) => {
      invalidatePermissions()
      if (newId) void loadPermissions()
    }, { flush: 'sync' })
  }
  watch(() => auth.user?.id, (userId) => {
    invalidatePermissions()
    if (userId && resolvedId.value) void loadPermissions()
  }, { flush: 'sync' })

  return {
    permissions,
    roleName,
    roleResolved,
    roleLoadFailed,
    roleLoadError,
    loading,
    loadPermissions,
    can,
    isAdmin,
    isScopeAdmin,
    canGrantAdminOnlyPermissions,
    canCreateVoteSession,
    canManageReservationsFromApi,
    canManageRecruitments,
    canGrantAdminOnlyPermissionsConfirmed: computed(() => !loading.value && roleResolved.value && !roleLoadFailed.value && canGrantFromApi.value === true),
    isAdminOrDeputy,
    canManageScope,
    canManageConfirmable,
    isMember,
  }
}
