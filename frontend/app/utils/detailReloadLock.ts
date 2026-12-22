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
 * 永続シェルが 1 つ保持して子の設定欄へ渡す（CMP-261010-1127 検分 高①）。設定欄は渡されなければ自前で持つ。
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

  /** 最新の取り直しの世代。古い要求の完了が、後発の要求の状態を巻き戻さないようにする。 */
  let generation = 0

  async function reloadAfter(next: DetailReloadReason): Promise<DetailReloadResult> {
    const mine = ++generation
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
      if (mine === generation) reloading.value = false
    }
  }

  function retry(): Promise<DetailReloadResult> {
    return reloadAfter(reason.value)
  }

  /**
   * シェルの詳細取得が終わるたびに結果を知らせる（永続シェルが保持する場合）。後発の要求に追い越された `stale` は渡さない。
   * 自分が始めた要求が stale でも、後発の最新取得が ok ならここで解除する（殿の補正 中-2）。failed は解除しない。
   */
  function noteFetchResult(result: DetailReloadResult) {
    // 最新の取得が終わった。先発の要求が未完了でも、取り直しの最中ではなくなる（失敗なら案内と再試行をすぐ出す）。
    reloading.value = false
    if (result === 'ok') unconfirmed.value = false
  }

  /** スコープ（slug）が変わったときの解除。別スコープへ古いロックを持ち越さない。 */
  function reset() {
    generation++
    unconfirmed.value = false
    reloading.value = false
    reason.value = 'saved'
  }

  return { locked, showFailure, reason, reloading, reloadAfter, retry, noteFetchResult, reset }
}

/** 永続シェルが保持して子の設定欄へ渡すロック（タブを往復して設定欄が作り直されても編集禁止を保つ）。 */
export type DetailReloadLock = ReturnType<typeof useDetailReloadLock>
