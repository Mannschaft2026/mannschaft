/**
 * 権限グループの一覧を表示版と同じ単位で持つ（陣 A4-7 T8a。CMP-261217-2355）。チーム・組織・管理の 3 画面で使う。
 *
 * - 開閉の状態が表示版と食い違うようになったら取り直す（開閉の正本は featureFlags の closureState）。
 * - 取得に失敗したら一覧を空にする（古い内容を操作させない）。
 * - `requestCount` は取得を始めるたびに進む。書き込みの拒否後、監視が取り直しを始めたかの判定に使う。
 * - `generation` は取得に成功するたびに進む。開いているダイアログはこれを見て選択を初期化する。
 */
import { useConsistentViewFetch } from '~/composables/useConsistentViewFetch'
import type { ExtendedScopeView, Viewed } from '~/composables/useExtendedScopeView'

export function usePermissionGroupList<T>(
  fetcher: () => Promise<Viewed<{ data: T[] }>>,
  canLoad: () => boolean,
) {
  const store = useFeatureFlagStore()
  const { fetchConsistent, disagrees } = useConsistentViewFetch()

  const groups = shallowRef<T[]>([])
  const view = ref<ExtendedScopeView | null>(null)
  const loading = ref(false)
  const loadFailed = ref(false)
  /** 失敗の原因（画面の案内の出し分けに使う。成功・取得中は undefined）。 */
  const loadError = shallowRef<unknown>(undefined)
  const generation = ref(0)

  /** 最後の要求の応答だけを反映する（スコープ切替・再試行で古い応答が新しい表示を上書きしない）。 */
  const requestCount = ref(0)

  async function load(): Promise<void> {
    const seq = ++requestCount.value
    view.value = null
    loadFailed.value = false
    loadError.value = undefined
    if (!canLoad()) {
      groups.value = []
      loading.value = false
      return
    }
    loading.value = true
    try {
      const response = await fetchConsistent(fetcher, () => seq !== requestCount.value)
      if (!response) return
      groups.value = response.data.data
      view.value = response.view
      generation.value++
    }
    catch (error) {
      if (seq !== requestCount.value) return
      console.error('[permission-groups] 権限グループの取得に失敗しました', error)
      groups.value = []
      loadFailed.value = true
      loadError.value = error
    }
    if (seq === requestCount.value) loading.value = false
  }

  watch(() => store.closureState, () => {
    if (disagrees(view.value)) void load()
  })

  onScopeDispose(() => {
    requestCount.value++
  })

  return { groups, view, loading, loadFailed, loadError, generation, requestCount, load }
}
