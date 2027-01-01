import { createLatestGuard } from '~/utils/latestRequest'
import { isScopeNotFound } from '~/utils/loadError'

/**
 * 重要事項説明書の画面（一覧・編集・出力履歴）共通の入口判定（CMP-261226-1810）。
 *
 * 見られるのは組織の管理者・副管理者だけ。確定するまで disclosure の API を呼ばない。
 *   - unspecified: クエリ `?organizationId=` が無い
 *   - loading: 組織の解決と権限の確認中
 *   - error: 確認そのものの失敗（再試行できる）
 *   - denied: 会員・サポーター・所属していない組織。権限が無い旨だけを出す
 *   - allowed: 管理者・副管理者。このときだけ `numericOrgId` が入る
 *
 * クエリは数値の組織 ID でも slug でも来る。権限の API（`/organizations/{slug}/me/permissions`）は slug 専用、
 * disclosure の API は数値 ID 専用なので、先に所属組織の一覧から両方を引く。
 */
export type DisclosureAccessState = 'unspecified' | 'loading' | 'error' | 'denied' | 'allowed'

export function useDisclosureAccess(organizationId: Ref<string>) {
  const api = useApi()
  const auth = useAuthStore()

  const accessState = ref<DisclosureAccessState>(organizationId.value ? 'loading' : 'unspecified')
  const accessError = ref<unknown>(null)
  const numericOrgId = ref<number | null>(null)
  const organizationSlug = ref('')
  const guard = createLatestGuard()
  /** 直近の入口判定がまだ有効か（組織・利用者の切替や確かめ直しで false になる）。 */
  let isLatest = guard.next()

  /** 判定をやり直す前の状態へ戻す。以前の応答待ちは、すべてここで無効になる。 */
  function reset() {
    isLatest = guard.next()
    accessState.value = organizationId.value ? 'loading' : 'unspecified'
    accessError.value = null
    numericOrgId.value = null
    organizationSlug.value = ''
  }

  // useRoleAccess も利用者の切替を監視する。前の利用者の組織で権限を取り直させないよう、先に slug を空にする
  watch(() => auth.user?.id, (userId) => {
    reset()
    if (userId) void loadAccess()
  }, { flush: 'sync' })
  watch(organizationId, () => void loadAccess(), { flush: 'sync' })

  // slug の解決と権限の取得を下の loadAccess で順に待つため、slug の監視による自動取得は使わない
  const role = useRoleAccess('organization', organizationSlug, { watchScope: false })

  async function loadAccess(): Promise<void> {
    reset()
    const isCurrent = isLatest
    const requested = organizationId.value
    if (!requested) return
    try {
      // アーカイブ済みの組織は既定では含まれない。含めないと、その管理者が「権限なし」になる
      const res = await api<{ data: Array<{ id: number; slug: string }> }>(
        '/api/v1/me/organizations?includeArchived=true')
      if (!isCurrent()) return
      const organizations = res.data ?? []
      const organization = organizations.find(o => String(o.id) === requested)
        ?? organizations.find(o => o.slug === requested)
      if (!organization) {
        accessState.value = 'denied'
        return
      }
      organizationSlug.value = organization.slug
      const result = await role.loadPermissions()
      if (!isCurrent()) return
      if (!result.ok && !isScopeNotFound(result.error)) throw result.error
      if (!result.ok || !role.canManageScope.value) {
        accessState.value = 'denied'
        return
      }
      numericOrgId.value = organization.id
      accessState.value = 'allowed'
    }
    catch (error) {
      if (!isCurrent()) return
      accessError.value = error
      accessState.value = 'error'
    }
  }

  /**
   * 操作の開始時に呼び、応答を反映してよいかの判定関数を受け取る。
   * 組織または利用者が替わっていれば false。画面を離れた後も、同じ利用者なら true のまま
   * （出力中に別の画面へ移っても、出力したファイルは開ける）。
   */
  function captureAccess(): () => boolean {
    const isCurrent = isLatest
    const userId = auth.user?.id
    return () => isCurrent() && auth.user?.id === userId
  }

  return {
    accessState,
    accessError,
    numericOrgId,
    /** 期限延長は管理者だけ（副管理者には出さない）。 */
    isAdmin: role.isAdmin,
    loadAccess,
    captureAccess,
  }
}
