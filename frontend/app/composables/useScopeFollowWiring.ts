import type { Ref } from 'vue'
import type { FollowStatusApi, PermissionReloadResult } from './useFollowSelfStatus'

/**
 * 組織・チームのシェルページ（`pages/organizations/[slug].vue` / `pages/teams/[slug].vue`）の
 * フォロー（サポーター）結線を1か所にまとめる composable（CMP-261001-0835 検分修繕2）。
 *
 * ページ側はこの戻り値をヘッダ・確認ダイアログへ渡すだけにし、ラッパー（状態取得・解除・
 * 権限再試行）をこの composable の単体テストで検証できるようにする
 * （ページ本体の mountSuspended は実行時依存が重く、ソーステキスト検査ではラッパー内部の
 * 退行を検出できないため）。
 */
export interface ScopeFollowRoleAccess {
  roleName: Ref<string | null>
  /** 直近の権限の取得が失敗したか（`useRoleAccess().roleLoadFailed`）。 */
  roleLoadFailed?: Readonly<Ref<boolean>>
  loadPermissions: () => Promise<PermissionReloadResult>
}

export function useScopeFollowWiring(options: {
  scopeSlug: Ref<string>
  api: FollowStatusApi
  roleAccess: ScopeFollowRoleAccess
  /**
   * 応援（follow）・解除（unfollow）が成功した直後に呼ぶ、スコープ詳細（人数等）の
   * 取り直し関数（CMP-261004-1942。チーム=fetchTeam、組織=fetchOrg）。
   * follow/unfollow 自体が失敗した場合や、操作中に別スコープへ切り替わった場合は呼ばない。
   * reject しても応援/解除自体の失敗として扱わない（取り直し関数側が失敗時の通知・状態反映を
   * 内部で済ませているため、ここでは二重通知も状態巻き戻しもしない）。
   */
  refreshDetail?: () => Promise<unknown>
  /**
   * 先行リリースの範囲外機能が開いているか（ページは `useExtendedScopeOpen()` を渡す。陣 A4-2 T5・CMP-261201-2347）。
   * フォロー（サポーター）は範囲外機能なので、`false`（閉鎖中・閉鎖状態が未取得・取得失敗）の間は
   * フォロー状態の取得・応援・解除の API を 1 回も呼ばない。
   */
  extendedScopeOpen: Readonly<Ref<boolean>>
}) {
  const { scopeSlug, api, roleAccess, refreshDetail, extendedScopeOpen } = options
  const core = useFollowSelfStatus(api)
  const showCancelSupporterConfirm = ref(false)
  /**
   * 閉鎖状態が確定する前（未取得）にページが状態取得を頼んだか。開放が確定したら、頼まれたスコープのまま
   * なら 1 回だけ取得する（起動時プラグインがハイドレーション後に閉鎖状態を取り直すため、取得の順序に依らず
   * 開放中は従来どおり状態を出す）。スコープが変わったら捨てる（ページが新しいスコープで改めて頼む）。
   */
  let deferredFetchSlug: string | null = null
  /** 開放中に状態取得を頼まれたスコープ（開放→閉鎖のとき、再開放で取り直す対象を覚えておく）。 */
  let fetchedSlug: string | null = null

  // スコープ（slug）が変わった瞬間に同期的に世代を進める。ページの slug watch（詳細取得を
  // await してから状態を取り直す）より前に旧スコープの遅延応答を無効化するため flush: 'sync'。
  watch(scopeSlug, (next) => {
    showCancelSupporterConfirm.value = false
    deferredFetchSlug = null
    fetchedSlug = null
    core.resetForScope(next)
  }, { flush: 'sync' })

  // ほかの経路（「つながり」タブの再試行など）で権限の取得が成功したら、残っている同期失敗の表示を消す。
  watch(() => roleAccess.roleLoadFailed?.value, (failed) => {
    if (failed === false) core.followPermissionSyncError.value = false
  })

  watch(extendedScopeOpen, (open) => {
    if (!open) {
      // 開放→閉鎖: 取得済みの状態・確認ダイアログを捨て、進行中の応答も世代で無効にする（再開放時に古い状態を出さない）。
      // 状態を頼まれていたスコープなら、再開放時に取り直す（UNKNOWN のまま導線が消えたままにしない）。
      showCancelSupporterConfirm.value = false
      if (fetchedSlug === scopeSlug.value) deferredFetchSlug = fetchedSlug
      fetchedSlug = null
      core.resetForScope(scopeSlug.value)
      return
    }
    if (deferredFetchSlug === null) return
    const slug = deferredFetchSlug
    deferredFetchSlug = null
    if (slug !== scopeSlug.value) return
    fetchedSlug = slug
    void core.fetchFollowStatus(slug)
  })

  /**
   * AC-5: ロールの有無に関係なく常に取得する（SUPPORTER ロール自身の状態も含む）。
   * 閉鎖中は呼ばない（状態は `UNKNOWN` のままで、ヘッダーはフォロー系の要素を出さない）。
   */
  async function fetchFollowStatus() {
    if (!extendedScopeOpen.value) {
      deferredFetchSlug = scopeSlug.value
      return
    }
    fetchedSlug = scopeSlug.value
    await core.fetchFollowStatus(scopeSlug.value)
  }

  /**
   * refreshDetail の reject は応援/解除自体の失敗として扱わない（CMP-261004-1942）。
   * fetchTeam/fetchOrg は失敗時に内部で handleApiError 済みで reject しない実装だが、
   * 呼び出し元（試練のモック等）が reject する場合に備えた防御。
   */
  async function refreshDetailSafely() {
    if (!refreshDetail) return
    try {
      await refreshDetail()
    }
    catch (error) {
      // 応援/解除の失敗通知や状態巻き戻しは行わない（取り直し関数側の責務ではないため）。
      // ただし例外を握りつぶさず、根治調査のために表面化させる。
      console.warn('[useScopeFollowWiring] 詳細の取り直しに失敗', error)
    }
  }

  /** サポーター登録。成功後は権限（loadPermissions）を取り直し、再読み込みなしでメニューを出す（CMP-261226-0029 A-13）。 */
  async function applySupporter() {
    if (!extendedScopeOpen.value) return
    const succeeded = await core.applySupporter(scopeSlug.value, roleAccess.loadPermissions)
    if (succeeded) await refreshDetailSafely()
  }

  /**
   * フォロー解除。成功後は権限（loadPermissions）を再取得する（AC-7/AC-9）。
   * ダイアログは同一スコープのまま解除 API が成功した場合のみ閉じる（AC-8）。
   * 同様に成功後は詳細（人数）の取り直しを行う（CMP-261004-1942）。
   */
  async function cancelSupporter() {
    if (!extendedScopeOpen.value) return
    const succeeded = await core.cancelSupporter(scopeSlug.value, roleAccess.loadPermissions)
    if (succeeded) {
      showCancelSupporterConfirm.value = false
      await refreshDetailSafely()
    }
  }

  /** AC-6: フォロー状態取得エラー時の再試行導線。 */
  async function retryFollowStatus() {
    await fetchFollowStatus()
  }

  /** AC-9 の再試行導線: 権限再取得のみをやり直す。 */
  async function retryFollowPermissionSync() {
    if (!extendedScopeOpen.value) return
    await core.retryFollowPermissionSync(roleAccess.loadPermissions)
  }

  return {
    followStatus: core.followStatus,
    followLoading: core.followLoading,
    followPermissionSyncError: core.followPermissionSyncError,
    followPermissionReloading: core.followPermissionReloading,
    showCancelSupporterConfirm,
    fetchFollowStatus,
    applySupporter,
    cancelSupporter,
    retryFollowStatus,
    retryFollowPermissionSync,
  }
}
