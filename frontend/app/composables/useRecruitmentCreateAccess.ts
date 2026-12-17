/**
 * 募集（札）作成の権限判定（CMP-261005-2105 ⑧）。
 *
 * 作成は MANAGE_RECRUITMENTS で認可する（ADMIN は自動付与、DEPUTY_ADMIN は手動付与。BE の作成 API と同じ判定）。
 * ロール（ADMIN 以上）では判定しない。権限の取得・無効化・「最後の要求が勝つ」は useRoleAccess に任せ、
 * スコープ A→B の遷移では useRoleAccess が同期で旧権限を捨てるため、A の権限・遅延応答で B を許可しない。
 *
 * - loading: 取得前・取得中（フォームを描画しない）
 * - error: 取得失敗（権限不足と区別する。reload で再取得）
 * - denied: 取得成功かつ MANAGE_RECRUITMENTS 無し（SYSTEM_ADMIN 非所属も含む）
 * - allowed: MANAGE_RECRUITMENTS 保有
 */
export type RecruitmentCreateAccessState = 'loading' | 'error' | 'denied' | 'allowed'

export const RECRUITMENT_CREATE_PERMISSION = 'MANAGE_RECRUITMENTS'

export function useRecruitmentCreateAccess(
  scopeType: 'team' | 'organization',
  scopeId: Ref<string>,
) {
  const access = useRoleAccess(scopeType, scopeId)

  const state = computed<RecruitmentCreateAccessState>(() => {
    // 取得中は（許可後の再取得でも）必ず loading。直前の許可を残してフォームを描画しない
    if (access.loading.value) return 'loading'
    if (access.roleLoadFailed.value) return 'error'
    if (!access.roleResolved.value) return 'loading'
    return access.can(RECRUITMENT_CREATE_PERMISSION) ? 'allowed' : 'denied'
  })
  const canCreate = computed(() => state.value === 'allowed')

  function reload() {
    return access.loadPermissions()
  }

  return { state, canCreate, reload, access }
}
