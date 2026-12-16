/**
 * 管理メニューのリンク（`/admin/*?scope=teams|organizations&scopeId=<数値 ID>`）で開いた画面を、
 * リンクのスコープで動かすミドルウェア（CMP-260902-1016 AC-7。Codex 再検分 P1）。
 *
 * ## なぜ必要か
 * `/admin/line-settings` 等は `useScopeStore().current` で操作対象を決める。current は新しいタブでは
 * `plugins/scope.client.ts` が共有 localStorage（＝別タブで最後に開いた団体）から復元する。団体 A のメニューを開いた後に
 * 別タブで団体 B を開き、A のリンクを新しいタブで開くと、リンクにスコープが無ければ画面は B を操作してしまう
 * （両団体の管理者なら BE の認可も通る）。そこでリンクが対象スコープを運び、ここで current をそれに揃える。
 *
 * ## 方針
 * - クエリ（`scope` と `scopeId`）が無い直打ち・ブックマークは従来どおり（current を使う。ページ内ガードが判定する）。
 * - クエリがあれば、そのスコープについて所属と必要ロール（共通定義 `useScopeAdminMenuItems` の `requiredRole`）を
 *   所属一覧で確かめ、満たすときだけ current をそのスコープへ揃えてからページへ進める。確かめるまでページは
 *   描画されないので、管理 API は呼ばれない。
 * - クエリ不正（slug・0・負数・片方だけ）・所属なし（他テナントの ID への差し替えを含む）・ロール不足は、部外者と同じ
 *   拒否（エラートースト＋`/dashboard`。`useAdminScopeGuard` と同じ導線）。current は書き換えない。
 * - 所属一覧の取得失敗は権限なしに倒さず 503 のエラー画面（`admin-console` と同じ扱い）。current は書き換えない。
 * - SYSTEM_ADMIN を理由に素通しさせない（判定は所属一覧のスコープ内ロールだけ。docs/security/03_role_authority_model.md §3.6）。
 *
 * これは UX（誤操作の早期遮断）のための表示制御で、認可の最終判断は BE が各 API で行う。
 * 対象ページは `definePageMeta({ middleware: ['auth', 'admin-scope-query'] })` を指定する
 * （番人: tests/unit/middleware/admin-scope-query.spec.ts）。
 */
import { findScopeAdminPageItem, parseAdminScopeQuery } from '~/composables/useScopeAdminMenuItems'
import { meetsAdminScopeMinRole } from '~/composables/useAdminScopeGuard'

export default defineNuxtRouteMiddleware(async (to) => {
  // 所属一覧の取得は client の認証トークン（localStorage）に依存し、current の永続化もクライアントだけの関心事。
  // SSR では判定材料が無いので素通りし、client で確定させる（admin-console / auth と同じ作法）。
  if (import.meta.server) return

  const requested = parseAdminScopeQuery(to.query)
  if (requested === null) return

  const nuxtApp = useNuxtApp()
  const t = (key: string): string => nuxtApp.$i18n.t(key)

  function deny() {
    const toast = nuxtApp.$toast as
      | { add: (opts: Record<string, unknown>) => void }
      | undefined
    toast?.add({
      severity: 'error',
      summary: t('adminConsole.middleware.accessDeniedTitle'),
      detail: t('adminConsole.middleware.accessDeniedBody'),
      life: 5000,
    })
    return navigateTo('/dashboard')
  }

  if (requested === 'invalid') return deny()

  const { scopeType, numericScopeId } = requested
  // 必要ロールは管理メニューの共通定義から引く（メンバー権限は ADMIN、他は DEPUTY_ADMIN 以上）。
  // 共通定義に無いページで使われた場合も DEPUTY_ADMIN を下限にする（緩める方向には倒さない）。
  const minRole = findScopeAdminPageItem(scopeType, to.path)?.requiredRole === 'ADMIN' ? 'ADMIN' : 'DEPUTY_ADMIN'

  const { findMyAffiliation } = useMyAffiliationLookup()
  let affiliation: Awaited<ReturnType<typeof findMyAffiliation>>
  try {
    affiliation = await findMyAffiliation(scopeType, String(numericScopeId))
  }
  catch (error) {
    // 取得失敗は「権限なし」と断定しない。ページ（管理 API）へも進ませない（握りつぶさず 503 で伝える）。
    console.error('[admin-scope-query] 所属一覧の取得に失敗しました', error)
    throw createError({
      statusCode: 503,
      statusMessage: t('adminConsole.error.fetchFailedTitle'),
      data: { body: t('adminConsole.error.fetchFailedBody') },
      fatal: true,
    })
  }

  if (!meetsAdminScopeMinRole(affiliation?.role, minRole)) return deny()

  const scopeStore = useScopeStore()
  const current = scopeStore.current
  if (current.type === scopeType && current.id === String(numericScopeId)) return
  if (scopeType === 'team') {
    const team = useTeamStore().myTeams.find(item => item.id === numericScopeId)
    scopeStore.setTeamScope(numericScopeId, team ? team.nickname1 || team.name : (affiliation?.slug ?? ''))
  }
  else {
    const organization = useOrganizationStore().myOrganizations.find(item => item.id === numericScopeId)
    scopeStore.setOrganizationScope(numericScopeId, organization ? organization.nickname1 || organization.name : (affiliation?.slug ?? ''))
  }
})
