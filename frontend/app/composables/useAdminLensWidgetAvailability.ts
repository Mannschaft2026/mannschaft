import type { MaybeRefOrGetter } from 'vue'
import type { ScopeTabType } from '~/types/dashboard-scope'
import type { components } from '~/types/generated'

type WidgetSettingResponse = components['schemas']['WidgetSettingResponse']

/**
 * 管理者レンズの範囲外カードを描画してよいかを、BE のウィジェット一覧（`GET /api/v1/dashboard/widgets`）で決める
 * （先行リリース 戦役 CMP-261201-2347 陣 A3-3）。
 *
 * 範囲外が閉じている間、BE は範囲外の機能のキー（`ADMIN_ORG_PAYMENTS`・`ADMIN_*_REPORTS`・`ADMIN_TEAM_RESERVATIONS`・
 * `ADMIN_*_BUDGET`）を一覧に載せない。メンバー向けダッシュボード（`useDashboardWidgets`）と同じく、一覧に載った
 * キーだけを描画する。一覧が未取得・取得中・取得失敗のときは描画しない（fail-closed。閉鎖中に範囲外 API を叩かない）。
 * 取得失敗は `failed` で返し、呼び出し側が画面に出す（握りつぶさない）。
 *
 * @param scopeType TEAM / ORGANIZATION
 * @param scopeId チーム / 組織の数値 ID（API のクエリへは数値のスコープ ID だけを渡す。slug は渡さない）
 */
export function useAdminLensWidgetAvailability(
  scopeType: MaybeRefOrGetter<ScopeTabType>,
  scopeId: MaybeRefOrGetter<number>,
) {
  const api = useApi()
  /** BE が一覧に載せたキー。未確定（取得前・取得中・失敗）は null。 */
  const listedKeys = ref<Set<string> | null>(null)
  const failed = ref(false)
  let seq = 0

  async function load() {
    const current = ++seq
    listedKeys.value = null
    failed.value = false
    try {
      const res = await api<{ data: WidgetSettingResponse[] }>('/api/v1/dashboard/widgets', {
        query: { scopeType: toValue(scopeType) === 'TEAM' ? 'team' : 'organization', scopeId: toValue(scopeId) },
      })
      if (current !== seq) return
      listedKeys.value = new Set(
        (res.data ?? []).map((s) => s.widgetKey).filter((k): k is string => typeof k === 'string'),
      )
    } catch (e) {
      if (current !== seq) return
      console.error('[useAdminLensWidgetAvailability] widget list fetch failed', e)
      failed.value = true
    }
  }

  /** BE の一覧に載ったキーか（未確定なら false）。 */
  function isListed(widgetKey: string): boolean {
    return listedKeys.value?.has(widgetKey) ?? false
  }

  // 本人の設定一覧はブラウザーで取得する（SSR では認証が無い）。
  onMounted(load)
  watch(() => [toValue(scopeType), toValue(scopeId)], load)

  return { isListed, failed, reload: load }
}
