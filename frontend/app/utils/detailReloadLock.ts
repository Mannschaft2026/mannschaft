import { computed, ref } from 'vue'

/** シェルの詳細の取り直し結果（`useOrgDetail.fetchOrg`・`pages/teams/[slug].vue` の fetchTeam と同形）。 */
export type DetailReloadResult = 'ok' | 'denied' | 'failed' | 'stale'

/** 取り直しの理由。表示する文言を分ける（保存は成功した／競合で最新を取りに行った）。 */
export type DetailReloadReason = 'saved' | 'conflict'

/**
 * 設定の保存後・409 の後に、シェルの詳細の取り直し結果で編集欄を止めるための状態（CMP-261010-1127 AC-27・殿の補正 中-2）。
 *
 * - 取り直しが `ok` を返すまで編集禁止を保つ。`failed`（例外を投げない失敗）だけでなく `stale`（後発の要求に追い越された）も同じ。
 *   同一スコープの stale は「最新の要求の成功を確認できていない」状態なので、古い版で次の保存を送らない。
 * - 再試行（`retry`）で `ok` になれば解除する。`denied` は詳細が閉じる（シェルが「見つかりません」を出す）ので、解除せず止めたままにする。
 * - 取り直しの最中も編集禁止（古い版で送らない）。
 *
 * 組織・チームの両方の設定欄で使うため、Vue の API は明示的に import している（コンポーネント単体の試験で自動 import に依存しない）。
 */
export function useDetailReloadLock(reload: () => Promise<DetailReloadResult>) {
  const unconfirmed = ref(false)
  const reloading = ref(false)
  const reason = ref<DetailReloadReason>('saved')

  /** 取り直しの結果が最新と確認できるまで true。この間は欄とスイッチを操作できない。 */
  const locked = computed(() => unconfirmed.value || reloading.value)
  /** 取り直しの失敗を表示する（取り直しの最中は出さない）。 */
  const showFailure = computed(() => unconfirmed.value && !reloading.value)

  async function reloadAfter(next: DetailReloadReason): Promise<DetailReloadResult> {
    reason.value = next
    unconfirmed.value = true
    reloading.value = true
    try {
      const result = await reload()
      if (result === 'ok') unconfirmed.value = false
      return result
    }
    catch {
      // 取り直しは例外を投げない契約だが、投げられても確認できていない扱いで止めたままにする。
      return 'failed'
    }
    finally {
      reloading.value = false
    }
  }

  function retry(): Promise<DetailReloadResult> {
    return reloadAfter(reason.value)
  }

  return { locked, showFailure, reason, reloading, reloadAfter, retry }
}
