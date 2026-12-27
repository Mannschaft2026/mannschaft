import type { DwellingUnit } from '~/types/resident'
import { createLatestGuard } from '~/utils/latestRequest'

/**
 * 住民台帳の画面（組織・チーム共通）の入口判定と居室の一覧（CMP-261226-0545）。
 *
 * 居室の一覧を見られるのは、そのスコープの管理者・副管理者だけ。確定するまで一覧 API を呼ばない。
 *   - loading: 権限の確認中 / error: 権限の取得失敗（再試行できる）
 *   - outsider: ロールなし。権限の有無を示さず共通の「見つかりません」にする（FE規約 §12）
 *   - denied: 会員・サポーター。権限が無い旨だけを出す
 */
export function useDwellingUnitRegistry(scopeType: 'team' | 'organization', slug: string) {
  const { getUnits } = useResidentApi()
  const { markIfDenied, markDenied } = useScopeNotFound()
  const access = useRoleAccess(scopeType, slug)

  const accessError = ref<unknown>(null)
  const accessState = computed<'loading' | 'error' | 'outsider' | 'denied' | 'allowed'>(() => {
    if (access.loading.value) return 'loading'
    if (access.roleLoadFailed.value) return 'error'
    if (!access.roleResolved.value) return 'loading'
    if (access.canManageScope.value) return 'allowed'
    // ロールが無いとき、応答に roleName が無いこともある
    return (access.roleName.value ?? null) === null ? 'outsider' : 'denied'
  })

  const units = ref<DwellingUnit[]>([])
  const unitsLoading = ref(false)
  const unitsError = ref<unknown>(null)
  const unitsGuard = createLatestGuard()

  async function loadAccess() {
    accessError.value = null
    const result = await access.loadPermissions()
    if (!result.ok && !markIfDenied(result.error)) accessError.value = result.error
  }

  async function loadUnits() {
    if (accessState.value !== 'allowed') return
    const isLatest = unitsGuard.next()
    unitsLoading.value = true
    unitsError.value = null
    try {
      const res = await getUnits(scopeType, slug)
      if (isLatest()) units.value = res.data ?? []
    }
    catch (e) {
      if (!isLatest()) return
      units.value = []
      unitsError.value = e
      markIfDenied(e)
    }
    finally {
      if (isLatest()) unitsLoading.value = false
    }
  }

  // 権限を失った・確かめ直しになったら、読み込み済みの一覧と応答待ちを捨てる。
  // 権限の破棄は項目ごとに行われ、途中で一瞬「ロールなし」に見えるため、sync にしない
  watch(accessState, (state) => {
    unitsGuard.next()
    units.value = []
    unitsError.value = null
    unitsLoading.value = false
    if (state === 'outsider') markDenied()
    if (state === 'allowed') void loadUnits()
  })

  return { accessState, accessError, loadAccess, units, unitsLoading, unitsError, loadUnits }
}
