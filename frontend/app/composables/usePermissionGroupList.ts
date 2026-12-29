/**
 * 権限グループの一覧を表示版と同じ単位で持つ（陣 A4-7 T8a。CMP-261217-2355）。チーム・組織・管理の 3 画面で使う。
 *
 * - 開閉の状態が表示版と食い違うようになったら取り直す（開閉の正本は featureFlags の closureState）。
 * - 取得に失敗したら一覧を空にする（古い内容を操作させない）。
 * - `reloadSince` は書き込みの後の取り直し（`useViewWriteOperations`）に使う。
 * - `extra` は一覧と同じ取得で得る付随の値（操作可否など）。一覧と一緒にだけ反映し、片方だけを新しくしない。失敗したら捨てる。
 * - `refresh` は画面を読み込み中にせず（開いているダイアログを閉じず）取り直す。取得は `load` と同じで、一覧・表示版・
 *   付随の値を一緒に反映する。一覧を取り直す経路はこの 2 つだけにし、表示版を捨てる取得を画面に作らない。
 * - `load`・`refresh`・`reloadSince` は、呼び出しの応答を反映できたか（`ReloadResult`）を返す。画面の破棄の後は取りに行かない。
 * - `generation` は取得に成功するたびに進む。開いているダイアログはこれを見て選択を初期化する。
 */
import { getLoadErrorHttpStatus, isScopeNotFound } from '~/utils/loadError'
import { AccessLostError, joinFetches } from '~/utils/joinFetches'
import { useLatestRequest } from '~/composables/useGenerationActivity'
import { useConsistentViewFetch } from '~/composables/useConsistentViewFetch'
import { confirmAdopted, nextLoadTick, subscribeScopeWrites, type ReloadResult } from '~/composables/useViewWriteOperations'
import type { ExtendedScopeView, Viewed } from '~/composables/useExtendedScopeView'

/** 操作可否。editable: ADMIN 本人／readonly: 権限なし／failed: 確認の取得に失敗（操作させない）。 */
export type GrantState = 'editable' | 'readonly' | 'failed'
export interface ScopeGrant { slug: string, state: GrantState }

/**
 * チーム・組織の画面の一覧取得。操作可否（`/me/permissions`）を同じ取得で揃え、権限が変わった後に古い操作を出し続けない。
 */
export async function fetchGroupsWithGrant<T>(
  api: <R>(url: string) => Promise<R>,
  scopePath: 'teams' | 'organizations',
  slug: string,
  list: () => Promise<Viewed<{ data: T[] }>>,
  onLost: () => void,
): Promise<Viewed<{ data: T[], extra: ScopeGrant }>> {
  const grant = async (): Promise<GrantState> => {
    try {
      const response = await api<{ data: { canGrantAdminOnlyPermissions?: boolean } }>(
        `/api/v1/${scopePath}/${slug}/me/permissions`)
      return response.data.canGrantAdminOnlyPermissions === true ? 'editable' : 'readonly'
    }
    catch (error) {
      const status = getLoadErrorHttpStatus(error)
      return status === 403 || status === 404 ? 'readonly' : 'failed'
    }
  }
  const [response, state] = await joinFetches<[Viewed<{ data: T[] }>, GrantState]>(
    [list(), grant()], value => value === 'readonly', onLost)
  return { view: response.view, data: { data: response.data.data, extra: { slug, state } } }
}

export function usePermissionGroupList<T, E = never>(
  /**
   * `isSuperseded` は、この取得が後の取得・画面の破棄で失効したか（続きの通信を始めない）。
   * `onLost` は、権限喪失・操作不可・対象消失が確定した時点で呼ぶ（`joinFetches` に渡す）。
   */
  fetcher: (isSuperseded: () => boolean, onLost: () => void) => Promise<Viewed<{ data: T[], extra?: E }>>,
  canLoad: () => boolean,
  scopes: () => string[],
) {
  const store = useFeatureFlagStore()
  const { fetchConsistent, disagrees } = useConsistentViewFetch()

  const groups = shallowRef<T[]>([])
  const extra = shallowRef<E>()
  const view = ref<ExtendedScopeView | null>(null)
  const loading = ref(false)
  const loadFailed = ref(false)
  /** `load`・`refresh` の取得中（`refresh` は `loading` を立てないので、書き込みの送信可否はこちらを見る）。 */
  const reloading = ref(false)
  /** 失敗の原因（画面の案内の出し分けに使う。成功・取得中は undefined）。 */
  const loadError = shallowRef<unknown>(undefined)
  const generation = ref(0)
  /**
   * 喪失が確定した回数。進んだら開いている入力を捨てる（`useDialogRetention`）。確定はその取得の結末
   * （再試行の成功・失敗・後の取得への引き継ぎ）によらず消えないので、戻さない。
   */
  const losses = ref(0)

  /** 最後の要求の応答だけを反映する（スコープ切替・再試行で古い応答が新しい表示を上書きしない）。 */
  let requestSeq = 0
  /** 最後に始めた取得の通し番号と、その完了。 */
  let startedTick = 0
  const requests = useLatestRequest<ReloadResult>('discarded')
  let disposed = false
  /** 進行中の `refresh` の要求番号（無ければ 0）。開閉の食い違いはその応答が解消するので、読み込み直さない。 */
  let refreshingSeq = 0

  function load(): Promise<ReloadResult> {
    startedTick = nextLoadTick()
    return requests.start(() => fetchList())
  }

  /** 後の取得に追い越されたら、最後の取得の結果を返す。 */
  async function latestResult(): Promise<ReloadResult> {
    const result = await requests.result()
    return disposed ? 'discarded' : result
  }

  /** `mark` より後に始まった取得があれば待ち、無ければ取り直す。 */
  async function reloadSince(mark: number): Promise<ReloadResult> {
    if (startedTick <= mark || loadFailed.value) void load()
    return latestResult()
  }

  async function refresh(): Promise<ReloadResult> {
    startedTick = nextLoadTick()
    void requests.start(() => fetchList(true))
    const seq = requestSeq
    refreshingSeq = seq
    const result = await latestResult()
    if (refreshingSeq === seq) refreshingSeq = 0
    return result
  }

  async function fetchList(keepShown = false): Promise<ReloadResult> {
    if (disposed) return 'discarded'
    const seq = ++requestSeq
    if (!keepShown) view.value = null
    loadFailed.value = false
    loadError.value = undefined
    if (!canLoad()) {
      groups.value = []
      extra.value = undefined
      loading.value = false
      reloading.value = false
      return 'discarded'
    }
    if (!keepShown) loading.value = true
    reloading.value = true
    /** この世代の取得で喪失が確定した。表示版の不一致による再試行をはさんでも戻さない。 */
    let lost = false
    try {
      const listed = scopes()
      /** 採用する応答の取得を始めた番号。 */
      let started = 0
      const superseded = () => seq !== requestSeq || disposed
      const confirmLost = () => {
        if (superseded()) return
        lost = true
        losses.value++
      }
      const response = await fetchConsistent(() => {
        started = nextLoadTick()
        return fetcher(superseded, confirmLost)
      }, superseded)
      // 取得の中の確認からここまでに、後の取得や破棄が入りうる。反映の直前に同期して確かめる。
      if (!response || superseded()) return 'discarded'
      groups.value = response.data.data
      extra.value = response.data.extra
      view.value = response.view
      generation.value++
      confirmAdopted(listed, started, response.data.data as Parameters<typeof confirmAdopted>[2])
    }
    catch (error) {
      if (seq !== requestSeq) return 'discarded'
      console.error('[permission-groups] 権限グループの取得に失敗しました', error)
      groups.value = []
      extra.value = undefined
      loadFailed.value = true
      loadError.value = lost && !isScopeNotFound(error) ? new AccessLostError(error) : error
    }
    if (seq !== requestSeq) return 'discarded'
    loading.value = false
    reloading.value = false
    return loadFailed.value ? 'failed' : 'applied'
  }

  watch(() => store.closureState, () => {
    if (refreshingSeq !== requestSeq && disagrees(view.value)) void load()
  })

  // 別の画面で始めた書き込み（保存中に離れた場合）の完了を受け取り、まだ反映していなければ取り直す。
  // 完了後に始めた取得があればそれで足りる（失敗していればエラー区画から再試行する）。
  subscribeScopeWrites(scopes, (mark) => {
    if (startedTick <= mark) void load()
  })

  onScopeDispose(() => {
    disposed = true
    requestSeq++
  })

  return { groups, extra, view, loading, reloading, loadFailed, loadError, losses, generation, load, refresh, reloadSince }
}
