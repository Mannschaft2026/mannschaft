import { useRouter } from '#imports'
import { useAuthStore } from '~/stores/useAuthStore'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import { useTeamStore } from '~/stores/useTeamStore'

/**
 * スコープのレイアウト内の部品（サイドバー・設定ハブ）を、実運用と同じ「ログイン済みでそのスコープのページに居る」
 * 状態で描画するためのテスト補助（CMP-260902-1016 AC-7）。
 *
 * 管理メニュー（/admin/* リンク）は、現在スコープ（useScopeStore().current）を部品のスコープへ揃えたうえで出す。
 * 揃える書き込みは現在のルート（URL のスコープ種別と slug）が部品のスコープと一致するときだけ行うため、
 * テストでもルートをそのスコープへ載せる。/{teams|organizations}/{slug}/** はログイン必須なのでログイン済みにする。
 */
export type ScopeRouteType = 'team' | 'organization'

export function scopeRoutePath(scopeType: ScopeRouteType, slug: string): string {
  return `/${scopeType === 'team' ? 'teams' : 'organizations'}/${slug}`
}

export function signInForScopeRoute(): void {
  useAuthStore().user = { id: 1, email: 'admin@example.com', fullName: 'admin', profileImageUrl: null }
}

/** ログイン状態を戻す（スコープのページ以外で描画する検証を同じファイルに持つとき）。 */
export function signOutFromScopeRoute(): void {
  useAuthStore().user = null
}

/**
 * mountSuspended に渡すルート（ログイン済みにしてから使う）。mountSuspended は route を省くと '/' へ移るので、
 * 描画時のルートは必ずこれで指定する。
 */
export function scopeRouteMountOptions(scopeType: ScopeRouteType, slug: string): { route: string } {
  signInForScopeRoute()
  return { route: scopeRoutePath(scopeType, slug) }
}

/** ログイン済みにして、スコープのページへ移る（描画済みの部品のまま別スコープへ移るとき）。 */
export async function visitScopeRoute(scopeType: ScopeRouteType, slug: string): Promise<void> {
  signInForScopeRoute()
  await useRouter().push(scopeRoutePath(scopeType, slug))
}

/**
 * 初回のスコープページ遷移（と '/' への戻り）はページ部品の読み込みで時間を食う（mountSuspended の既知の罠）ため、beforeAll で先に 1 度遷移しておく。
 * ルート同期（plugins/scope.client.ts）が所属一覧を取りに行かないよう、遷移先の所属を先に置いておく
 * （取りに行くと、応答が後のテストの最中に届いて所属一覧を書き換える）。ログイン状態と所属一覧は戻し、各テストの前提を変えない。
 */
export async function warmUpScopeRoute(): Promise<void> {
  const teamStore = useTeamStore()
  const organizationStore = useOrganizationStore()
  teamStore.myTeams = [{ id: 1, slug: 'warmup', name: 'warmup', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', memberCount: 1 }]
  organizationStore.myOrganizations = [{ id: 1, slug: 'warmup', name: 'warmup', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'x', memberCount: 1 }]
  await visitScopeRoute('team', 'warmup')
  await visitScopeRoute('organization', 'warmup')
  signOutFromScopeRoute()
  // mountSuspended は route を省くと '/' へ戻る。その初回遷移も同じ理由で重いので、ここで済ませておく。
  await useRouter().push('/')
  teamStore.$reset()
  organizationStore.$reset()
}
