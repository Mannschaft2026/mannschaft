/**
 * スコープ切替（`useScopeStore`）に依らない `/admin/*` ページの入口ガード（CMP-261121-2127）。
 *
 * `useAdminScopeGuard` は「いま選んでいるスコープ」の最低ロールを見る。代理入力の3ページ
 * （`/admin/proxy-desk`・`/admin/proxy/consents`・`/admin/proxy/records`）はページ内で管理対象の
 * 組織を自前で選ぶ設計のため、スコープ切替ではなく「所属先のいずれかで管理ロールを持つか」で入口を絞る。
 * 判定はサイドバーの導線出し分け（SYSTEM_ADMIN の除外を除く）（`useAppNavGroups` の showProxyDeskNav / showProxyAdminNav）と同じ。
 *
 * - `organization`: いずれかの組織で ADMIN または DEPUTY_ADMIN（BE の ProxyInputConsentService は checkAdminOrAbove）
 * - `proxy-desk-team`: NEIGHBORHOOD / CONDO テンプレートのチームで ADMIN または DEPUTY_ADMIN
 *
 * 権限不足は `useAdminScopeGuard` と同じくトースト付きでダッシュボードへ戻す。
 * 所属一覧の取得に失敗したときは権限ありと見なさず（fail closed）同じ扱いにする。
 * 判定が通るまで本文を出さないため、戻り値の `ready`（通ったときだけ true）を返す。
 * ページは本文を `v-if="ready"` で隠す。
 * これは UX（誤遷移の早期遮断）であり、認可の最終判断は BE が担う。
 */
export type AdminAnyScopeKind = 'organization' | 'proxy-desk-team'

const ADMIN_ROLES = ['ADMIN', 'DEPUTY_ADMIN']

export function useAdminAnyScopeGuard(kind: AdminAnyScopeKind) {
  const organizationStore = useOrganizationStore()
  const teamStore = useTeamStore()
  const nuxtApp = useNuxtApp()
  const { t } = useI18n()

  function deny() {
    const toast = nuxtApp.$toast as { add: (opts: Record<string, unknown>) => void } | undefined
    if (toast) {
      toast.add({
        severity: 'error',
        summary: t('adminConsole.middleware.accessDeniedTitle'),
        detail: t('adminConsole.middleware.accessDeniedBody'),
        life: 5000,
      })
    }
    navigateTo('/dashboard')
  }

  async function isAllowed(): Promise<boolean> {
    if (kind === 'organization') {
      if (organizationStore.myOrganizations.length === 0) {
        await organizationStore.fetchMyOrganizations()
      }
      return organizationStore.myOrganizations.some((o) => ADMIN_ROLES.includes(o.role ?? ''))
    }
    if (teamStore.myTeams.length === 0) {
      await teamStore.fetchMyTeams()
    }
    return teamStore.myTeams.some(
      (team) =>
        (team.template === 'NEIGHBORHOOD' || team.template === 'CONDO') &&
        ADMIN_ROLES.includes(team.role ?? ''),
    )
  }

  const ready = ref(false)

  async function check() {
    let allowed = false
    try {
      allowed = await isAllowed()
    } catch {
      // 取得失敗は権限ありに倒さない（fail closed）。
      allowed = false
    }
    if (allowed) ready.value = true
    else deny()
  }

  onMounted(() => {
    void check()
  })
  return { ready }
}
