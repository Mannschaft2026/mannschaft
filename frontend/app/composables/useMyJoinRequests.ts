import { computed, onScopeDispose, ref, shallowRef, watch } from 'vue'
import type { components } from '~/types/generated'
import type { JoinRequestScopeType } from '~/composables/useJoinRequestApi'

/** 申請者本人の参加申請一覧の1行（BE `MyJoinRequestSummaryResponse`・CMP-260910-1118）。 */
export type MyJoinRequestSummary = components['schemas']['MyJoinRequestSummaryResponse']

/**
 * 自分が出したチーム・組織への参加申請の一覧と取消（CMP-260910-1118 / CMP-260909-1033）。
 *
 * - 取得: `GET /api/v1/me/join-requests`（本人の申請だけ。全スコープ横断・新しい順）
 * - 取消: 各行の scopeType / scopeId / id で `POST .../join-requests/{id}/withdraw`
 *
 * 利用者が切り替わったら旧表示と取得世代を無効にし、前の利用者の応答を画面へ適用しない
 * （金型: `useVillageJoinRequestHistory`）。取得失敗は空一覧へ潰さず `error` として保持する。
 */
export function useMyJoinRequests() {
  const api = useApi()
  const auth = useAuthStore()
  const { withdrawJoinRequest } = useJoinRequestApi()
  const { handleApiError } = useErrorHandler()
  const { captureQuiet } = useErrorReport()
  const notification = useNotification()
  const t = (key: string) => useNuxtApp().$i18n.t(key)

  const actor = computed(() => auth.user?.id ?? null)
  const requests = ref<MyJoinRequestSummary[]>([])
  const loading = ref(false)
  const error = shallowRef<unknown>(null)
  /** 取消を送信中の申請 ID。 */
  const withdrawingId = ref<string | null>(null)
  let generation = 0

  watch(
    actor,
    () => {
      generation++
      requests.value = []
      error.value = null
      loading.value = false
    },
    { flush: 'sync' },
  )

  async function load() {
    const requestActor = actor.value
    if (requestActor === null) return
    const requestGeneration = ++generation
    const isCurrent = () => generation === requestGeneration && actor.value === requestActor
    loading.value = true
    error.value = null
    try {
      const res = await api<{ data: MyJoinRequestSummary[] }>('/api/v1/me/join-requests')
      if (!isCurrent()) return
      requests.value = res.data
    }
    catch (caught) {
      if (!isCurrent()) return
      error.value = caught
      captureQuiet(caught)
    }
    finally {
      if (isCurrent()) loading.value = false
    }
  }

  /**
   * PENDING の申請を取り消す。成功したら一覧を取り直して状態を BE の実態に合わせる。
   * 失敗（例: 審査が先に確定して 409）も通知したうえで取り直し、PENDING のまま取り残さない。
   */
  async function withdraw(item: MyJoinRequestSummary) {
    if (item.status !== 'PENDING' || !item.id || item.scopeId === undefined) return
    const scopeType: JoinRequestScopeType = item.scopeType === 'TEAM' ? 'team' : 'organization'
    withdrawingId.value = item.id
    try {
      await withdrawJoinRequest(scopeType, item.scopeId, item.id)
      notification.success(t('joinRequest.withdrawSuccess'))
    }
    catch (caught) {
      handleApiError(caught, '参加申請の取消')
    }
    finally {
      withdrawingId.value = null
    }
    await load()
  }

  watch(actor, () => {
    void load()
  }, { immediate: true })
  onScopeDispose(() => {
    generation++
  })

  return { requests, loading, error, withdrawingId, load, withdraw }
}
