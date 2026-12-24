/**
 * 権限グループの一覧を表示版と同じ単位で持つ（陣 A4-7 T8a。CMP-261217-2355）。チーム・組織・管理の 3 画面で使う。
 *
 * - 開閉の状態が表示版と食い違うようになったら取り直す（開閉の正本は featureFlags の closureState）。
 * - 取得に失敗したら一覧を空にする（古い内容を操作させない）。
 * - `reloadSince` は書き込みの後の取り直し（`useViewWriteOperations`）に使う。
 * - `extra` は一覧と同じ取得で得る付随の値（操作可否など）。一覧と一緒にだけ反映し、片方だけを新しくしない。失敗したら捨てる。
 * - `generation` は取得に成功するたびに進む。開いているダイアログはこれを見て選択を初期化する。
 */
import { useConsistentViewFetch } from '~/composables/useConsistentViewFetch'
import { nextLoadTick, subscribeScopeWrites } from '~/composables/useViewWriteOperations'
import type { ExtendedScopeView, Viewed } from '~/composables/useExtendedScopeView'

export function usePermissionGroupList<T, E = never>(
  fetcher: () => Promise<Viewed<{ data: T[], extra?: E }>>,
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
  /** 失敗の原因（画面の案内の出し分けに使う。成功・取得中は undefined）。 */
  const loadError = shallowRef<unknown>(undefined)
  const generation = ref(0)

  /** 最後の要求の応答だけを反映する（スコープ切替・再試行で古い応答が新しい表示を上書きしない）。 */
  let requestSeq = 0
  /** 最後に始めた取得の通し番号と、その完了。 */
  let startedTick = 0
  let latest: Promise<void> = Promise.resolve()

  function load(): Promise<void> {
    startedTick = nextLoadTick()
    latest = fetchList()
    return latest
  }

  /** `mark` より後に始まった取得があれば待ち、無ければ取り直す。最後の取得が成功したら true。 */
  async function reloadSince(mark: number): Promise<boolean> {
    if (startedTick <= mark || loadFailed.value) void load()
    for (;;) {
      const awaited = latest
      await awaited
      if (awaited === latest) return !loadFailed.value
    }
  }

  async function fetchList(): Promise<void> {
    const seq = ++requestSeq
    view.value = null
    loadFailed.value = false
    loadError.value = undefined
    if (!canLoad()) {
      groups.value = []
      extra.value = undefined
      loading.value = false
      return
    }
    loading.value = true
    try {
      const response = await fetchConsistent(fetcher, () => seq !== requestSeq)
      if (!response) return
      groups.value = response.data.data
      extra.value = response.data.extra
      view.value = response.view
      generation.value++
    }
    catch (error) {
      if (seq !== requestSeq) return
      console.error('[permission-groups] 権限グループの取得に失敗しました', error)
      groups.value = []
      extra.value = undefined
      loadFailed.value = true
      loadError.value = error
    }
    if (seq === requestSeq) loading.value = false
  }

  watch(() => store.closureState, () => {
    if (disagrees(view.value)) void load()
  })

  // 別の画面で始めた書き込み（保存中に離れた場合）の完了を受け取り、まだ反映していなければ取り直す。
  // 完了後に始めた取得があればそれで足りる（失敗していればエラー区画から再試行する）。
  subscribeScopeWrites(scopes, (mark) => {
    if (startedTick <= mark) void load()
  })

  onScopeDispose(() => {
    requestSeq++
  })

  return { groups, extra, view, loading, loadFailed, loadError, generation, load, reloadSince }
}
