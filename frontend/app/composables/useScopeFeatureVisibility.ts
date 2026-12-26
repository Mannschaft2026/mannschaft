import { computed, watch, type MaybeRefOrGetter } from 'vue'
import {
  closureStateOfView,
  extendedScopeRejection,
  extendedScopeViewHeaders,
  fetchWithView,
  useExtendedScopeView,
  type ExtendedScopeView,
} from '~/composables/useExtendedScopeView'
import type { ClosureState } from '~/constants/featureGates'
import type { FeatureDisplayPolicy, FeatureDisplayRole } from '~/types/feature-display'
import type { ViewerRole } from '~/types/dashboard'

type PolicyState = {
  status: 'loading' | 'success' | 'error'
  features: FeatureDisplayPolicy[]
  error?: unknown
  /** 取得した応答の表示版（データと同じ単位で持ち、保存に添える）。 */
  view?: ExtendedScopeView | null
  /** 取得を始めたときの公開フラグの開閉。取得中に開閉が変わったら、その応答は使わない。 */
  startedState?: ClosureState
}
const requests = new WeakMap<object, Map<string, Promise<void>>>()

/** 認可を変更せず、所属scopeの一般導線だけを共通の表示設定で絞る。 */
export function useScopeFeatureVisibility(
  scopeType: MaybeRefOrGetter<'team' | 'organization'>,
  slug: MaybeRefOrGetter<string | undefined | null>,
  // 表示ロール（実ロール）。列挙外の値は eligible にならず、管理者の素通しにも使わない。
  actualRole: MaybeRefOrGetter<FeatureDisplayRole | ViewerRole | null | undefined>,
  memberLens: MaybeRefOrGetter<boolean> = false,
) {
  const api = useApi()
  const auth = useAuthStore()
  const app = useNuxtApp()
  const flagStore = useFeatureFlagStore()
  const { refreshClosure, syncClosure } = useExtendedScopeView()
  const states = useState<Record<string, PolicyState>>('scope-feature-display-policies', () => ({}))
  const key = computed(() =>
    JSON.stringify([auth.user?.id ?? null, toValue(scopeType), toValue(slug)]),
  )
  const eligible = computed(
    () =>
      !!toValue(slug) &&
      ['SUPPORTER', 'MEMBER', 'DEPUTY_ADMIN', 'ADMIN'].includes(
        toValue(actualRole) ?? '',
      ),
  )
  const state = computed(() => states.value[key.value])
  const ready = computed(() => !eligible.value || state.value?.status === 'success')
  const error = computed(() => (eligible.value ? state.value?.error : undefined))
  const loading = computed(
    () => eligible.value && !['success', 'error'].includes(state.value?.status ?? 'idle'),
  )
  let pending = requests.get(app)
  if (!pending) {
    pending = new Map()
    requests.set(app, pending)
  }
  const inflight = pending

  function isMismatched(view: ExtendedScopeView | null): boolean {
    const known = flagStore.closureState
    return view !== null && known !== 'unknown' && closureStateOfView(view) !== known
  }

  /** 公開フラグの開閉と合わない（取り直しが要る）キャッシュか。unknown の間は応答の表示版に従う。 */
  function isStale(entry: PolicyState): boolean {
    const known = flagStore.closureState
    if (known === 'unknown') return false
    if (entry.status === 'success') return isMismatched(entry.view ?? null)
    // 取得中に開閉が変わった（未取得からの確定を含む）応答は使わない。
    return entry.status === 'loading' && entry.startedState !== known
  }

  async function refresh(force = false, reconcileView = true): Promise<void> {
    if (!eligible.value) return
    const requestKey = key.value
    const current = states.value[requestKey]
    if (current && isStale(current)) {
      inflight.delete(requestKey)
      force = true
    }
    if (inflight.has(requestKey)) return inflight.get(requestKey)
    if (!force && states.value[requestKey]?.status === 'success') return
    const entry: PolicyState = { status: 'loading', features: [], startedState: flagStore.closureState }
    states.value[requestKey] = entry
    const requestSlug = toValue(slug)
    const base = toValue(scopeType) === 'team' ? 'teams' : 'organizations'
    const task: Promise<void> = Promise.resolve().then(async () => {
      try {
        if (toRaw(states.value[requestKey]) !== entry) return
        const response = await fetchWithView<{ data: { features: FeatureDisplayPolicy[] } }>(
          api,
          '/api/v1/' +
            base +
            '/' +
            encodeURIComponent(requestSlug ?? '') +
            '/feature-display-policies',
        )
        if (toRaw(states.value[requestKey]) !== entry) return
        // 公開フラグと食い違う応答は使わず、公開フラグを取り直してから 1 回だけ取り直す
        // （2 回目も食い違えば BE の応答に従う）。
        if (reconcileView && isMismatched(response.view)) {
          await refreshClosure()
          if (toRaw(states.value[requestKey]) !== entry) return
          inflight.delete(requestKey)
          return refresh(true, false)
        }
        states.value[requestKey] = {
          status: 'success',
          features: response.data.data.features,
          view: response.view,
        }
        // 公開フラグが未取得なら取り直す（食い違えば閉鎖状態の watch が取り直す）。
        if (reconcileView) void syncClosure(response.view)
      } catch (cause) {
        if (toRaw(states.value[requestKey]) !== entry) return
        states.value[requestKey] = { status: 'error', features: [], error: cause }
      } finally {
        if (inflight.get(requestKey) === task) inflight.delete(requestKey)
      }
    })
    inflight.set(requestKey, task)
    return task
  }

  let generation = 0

  async function save(features: FeatureDisplayPolicy[]): Promise<void> {
    const requestKey = key.value
    const requestGeneration = generation
    const base = toValue(scopeType) === 'team' ? 'teams' : 'organizations'
    try {
      await api(
        '/api/v1/' +
          base +
          '/' +
          encodeURIComponent(toValue(slug) ?? '') +
          '/feature-display-policies',
        {
          method: 'PUT',
          body: { features },
          ...extendedScopeViewHeaders(states.value[requestKey]?.view ?? null),
        },
      )
    } catch (cause) {
      // 画面が古い・閉鎖中の拒否は、公開フラグと一覧を取り直してから呼び出し元へ伝える。
      if (extendedScopeRejection(cause)) {
        await refreshClosure()
        if (requestKey === key.value && requestGeneration === generation) {
          inflight.delete(requestKey)
          await refresh(true)
        }
      }
      throw cause
    }
    if (requestKey !== key.value || requestGeneration !== generation) return
    inflight.delete(requestKey)
    await refresh(true)
    if (state.value?.status === 'error') throw state.value.error
  }

  function isVisible(featureKey?: string): boolean {
    if (!featureKey || !eligible.value) return true
    const role = toValue(actualRole)
    if (!toValue(memberLens) && ['ADMIN', 'DEPUTY_ADMIN'].includes(role ?? ''))
      return true
    if (!ready.value) return false
    const setting = state.value?.features.find((feature) => feature.featureKey === featureKey)
    if (!setting) return true
    return role === 'SUPPORTER' ? setting.supporterVisible : setting.memberVisible
  }

  watch(
    [key, eligible],
    ([, enabled], previous) => {
      if (previous && previous[0] !== key.value && previous[0]) {
        generation++
        Reflect.deleteProperty(states.value, previous[0])
        inflight.delete(previous[0])
      }
      if (enabled && import.meta.client) {
        const nextKey = key.value
        // 所有画面のscope/本人変更watchが実ロールを無効化した後で取得可否を確定する。
        queueMicrotask(() => {
          if (key.value === nextKey && eligible.value) void refresh()
        })
      }
    },
    { immediate: true, flush: 'sync' },
  )
  watch(
    eligible,
    (value) => {
      if (!value) {
        Reflect.deleteProperty(states.value, key.value)
        inflight.delete(key.value)
      }
    },
    { flush: 'sync' },
  )
  watch(
    () => flagStore.closureState,
    () => {
      const current = states.value[key.value]
      if (import.meta.client && current && isStale(current)) void refresh()
    },
  )
  return {
    features: computed(() => state.value?.features ?? []),
    ready,
    loading,
    error,
    refresh,
    save,
    isVisible,
  }
}
