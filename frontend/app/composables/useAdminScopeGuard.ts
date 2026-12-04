/**
 * `/admin/*` 配下の横断ルート向け直リンク防御（CMP-260917-1351 課題B）。
 *
 * これらのページはスコープ配下（`organizations/[slug]/...`）ではなく横断ルートに置かれており、
 * `to.params.slug` が存在しないため `middleware/org-role-guard.ts`（slug ベース）をそのまま
 * 適用できない。スコープの表し方も呼び出し元によって2系統ある:
 *  - `useScopeStore`（アプリ全体で選択中のスコープ。既定）… receipts / receipt-settings /
 *    line-settings / sns-settings / schedule-settings / bulletin-categories
 *  - URL クエリ `?scope=teams|organizations&scopeId=N`（`vendors/index.vue` のみ、他スコープを
 *    横断表示できる設計のため独立）
 *
 * いずれも `scopeId` は数値 ID（`useScopeStore` 由来）であり、権限 API
 * `/api/v1/{organizations|teams}/{slug}/me/permissions` は slug でしか解決できない
 * （`OrganizationService#resolveOrgId`）ため、素朴に数値 ID を渡すと 404 になる。
 * ここでは `useOrganizationStore` / `useTeamStore` が既に保持する「自分の所属一覧＋各スコープの
 * role」（`/api/v1/me/organizations` `/api/v1/me/teams`）を使う。role は確定済みで返るため、
 * 追加の権限 API 呼び出しや slug 解決が不要（`useShiftBudgetAdminAccess.ts` の数値ID→slug 解決
 * より単純な経路）。
 *
 * 方針は `middleware/admin-console.ts` / `middleware/org-role-guard.ts` と揃える
 * （権限不足はダッシュボードへ誘導＋トースト、`/login` へは飛ばさない）。
 * 個人スコープ（team/organization どちらでもない）はこのガードの対象外とする
 * （各ページ自身が「対象外」の案内を出す設計のため、ここで横取りしない）。
 *
 * 判定が済むまで admin API を呼ばせないため、戻り値の `ready` を返す（方式: 判定 ready フラグ）。
 * `ready` は「判定が通った（または対象外）」ときだけ true。判定中・拒否・取得失敗は false。
 * ページは本文を `v-if="ready"` で隠し、初回読み込みも `ready` が true になってから走らせる
 * （`whenAdminGuardReady`）。route middleware 化は slug を持たない横断ルートの既存ページにも
 * 波及するため今回は採らない。
 */

const ROLE_RANK: Record<string, number> = {
  GUEST: -1,
  SUPPORTER: -1,
  MEMBER: 0,
  DEPUTY_ADMIN: 1,
  ADMIN: 2,
  SYSTEM_ADMIN: 2,
}

export type AdminScopeMinRole = 'ADMIN' | 'DEPUTY_ADMIN'

/** 所属一覧に role が存在し、かつ要求ロール以上か。未所属（found なし）は常に false。 */
function meetsMinRole(role: string | undefined, minRole: AdminScopeMinRole): boolean {
  if (!role) return false
  // 左辺（実際に持っているロール）が未知なら -1（＝権限なし扱い）で fail closed。
  // 右辺（要求ロール）が未知の場合は、逆に「誰でも通る」低い値に倒すと認可が素通しになる
  // （未知の要求ロールをどんな所持ロールでも満たせてしまう）ため、到達不能に高い値で
  // 拒否側に倒す（MAX_SAFE_INTEGER 以上の所持ロールは存在しないため必ず false になる）。
  const requiredRank = ROLE_RANK[minRole] ?? Number.MAX_SAFE_INTEGER
  return (ROLE_RANK[role] ?? -1) >= requiredRank
}

export interface AdminScopeGuardSource {
  /** 'team' | 'organization' | 'personal' など。team/organization 以外は判定対象外。 */
  scopeType: Ref<string> | ComputedRef<string>
  /** 数値スコープID（文字列化済み）。空文字は「未確定」として扱う。 */
  scopeId: Ref<string> | ComputedRef<string>
}

/**
 * 要求ロールを満たさなければダッシュボードへ戻す（トースト付き）。
 * ページの `<script setup>` 冒頭で呼ぶこと。
 *
 * @param minRole 要求する最低ロール（既定 DEPUTY_ADMIN）
 * @param source 明示的なスコープ源（省略時は `useScopeStore().current` を使う）
 */
export function useAdminScopeGuard(
  minRole: AdminScopeMinRole = 'DEPUTY_ADMIN',
  source?: AdminScopeGuardSource,
) {
  const scopeStore = useScopeStore()
  const scopeType = source?.scopeType ?? computed(() => scopeStore.current.type)
  const scopeId = source?.scopeId ?? computed(() => scopeStore.current.id ?? '')

  const organizationStore = useOrganizationStore()
  const teamStore = useTeamStore()
  const nuxtApp = useNuxtApp()
  const { t } = useI18n()

  function deny() {
    const toast = nuxtApp.$toast as
      | { add: (opts: Record<string, unknown>) => void }
      | undefined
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

  const ready = ref(false)
  /** 最後に始めた判定の通し番号。古い判定の結果で ready を立てない。 */
  let latestCheck = 0

  async function isAllowed(type: string, id: string): Promise<boolean> {
    if (type === 'organization') {
      if (organizationStore.myOrganizations.length === 0) {
        await organizationStore.fetchMyOrganizations()
      }
      const found = organizationStore.myOrganizations.find(o => String(o.id) === id)
      return meetsMinRole(found?.role, minRole)
    }
    if (teamStore.myTeams.length === 0) {
      await teamStore.fetchMyTeams()
    }
    const found = teamStore.myTeams.find(team => String(team.id) === id)
    return meetsMinRole(found?.role, minRole)
  }

  async function check() {
    const request = ++latestCheck
    // 判定が済むまでは本文も読み込みも出さない（スコープ切替の追随漏れもここで閉じる）。
    ready.value = false
    const type = scopeType.value
    const id = scopeId.value
    // 個人スコープ・未確定はこのガードの対象外（ページ自身の案内に任せる）。
    if (!id || (type !== 'organization' && type !== 'team')) {
      ready.value = true
      return
    }
    let allowed = false
    try {
      allowed = await isAllowed(type, id)
    }
    catch {
      // 所属一覧の取得失敗は権限ありに倒さない（fail closed）。
      allowed = false
    }
    if (request !== latestCheck) return
    if (allowed) ready.value = true
    else deny()
  }

  onMounted(() => {
    void check()
  })
  watch([scopeType, scopeId], () => { void check() })
  return { ready }
}

/**
 * 入口ガードの判定が通ってから読み込みを走らせる。`ready` が true になったとき（初回・スコープ切替後の
 * 再判定を含む）に `load` を呼ぶ。権限なしでは一度も呼ばれない。
 */
export function whenAdminGuardReady(ready: Ref<boolean>, load: () => unknown) {
  watch(ready, (value) => {
    if (value) void load()
  }, { immediate: true })
}
