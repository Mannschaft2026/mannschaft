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

/**
 * スコープ内ロール（対象団体での割当）の順位。運営の表示ロールはここに置かない（Codex4 P1-b）。
 * 所属一覧は運営兼任者の role を、対象団体での実際の割当にかかわらず運営の表示ロールで返すため、それを ADMIN と
 * 同順位にすると、対象団体では MEMBER の運営兼任者が管理画面へ入れてしまう（運営ロールの素通し。§3.6）。
 * ここに無いロールは `checkAdminScopeAccess` が権限 API の実ロールで確かめる。
 */
const ROLE_RANK: Record<string, number> = {
  GUEST: -1,
  SUPPORTER: -1,
  MEMBER: 0,
  DEPUTY_ADMIN: 1,
  ADMIN: 2,
}

export type AdminScopeMinRole = 'ADMIN' | 'DEPUTY_ADMIN'

/** 所属一覧の role がスコープ内ロール（対象団体での実際の割当）か。 */
function isScopeRole(role: string): boolean {
  return Object.prototype.hasOwnProperty.call(ROLE_RANK, role)
}

/**
 * スコープ内ロールの role が要求ロール以上か。未所属（role なし）・スコープ内ロールでない role は常に false。
 * 所属一覧の role だけで判定するときは `checkAdminScopeAccess` を使うこと（運営兼任者を実ロールで判定する）。
 */
export function meetsAdminScopeMinRole(role: string | undefined, minRole: AdminScopeMinRole): boolean {
  if (!role) return false
  // 左辺（実際に持っているロール）が未知なら -1（＝権限なし扱い）で fail closed。
  // 右辺（要求ロール）が未知の場合は、逆に「誰でも通る」低い値に倒すと認可が素通しになる
  // （未知の要求ロールをどんな所持ロールでも満たせてしまう）ため、到達不能に高い値で
  // 拒否側に倒す（MAX_SAFE_INTEGER 以上の所持ロールは存在しないため必ず false になる）。
  const requiredRank = ROLE_RANK[minRole] ?? Number.MAX_SAFE_INTEGER
  return (ROLE_RANK[role] ?? -1) >= requiredRank
}

/** 対象スコープの自分の権限（/api/v1/{teams|organizations}/{slug}/me/permissions）のうち、実ロールの判定に使う部分。 */
interface ScopeRoleFlags {
  /** 対象スコープの ADMIN 割当があるか（運営ロールの有無とは独立）。 */
  scopeAdmin?: unknown
  /** 対象スコープの ADMIN または DEPUTY_ADMIN 割当があるか（運営ロール単独は false）。 */
  scopeAdminOrDeputy?: unknown
}

export interface AdminScopeAccess {
  /** 要求ロールを満たすか。 */
  allowed: boolean
  /** 所属していればその slug（未所属は null）。 */
  slug: string | null
}

/**
 * 横断ルート（/admin/*）の入口判定。所属一覧で所属を確かめ、対象スコープでの実ロールが要求ロール以上かを返す。
 * middleware/admin-scope-query.ts（リンクのスコープの確認）と `useAdminScopeGuard`（ページ内ガード）が共有する。
 *
 * - 未所属は拒否。
 * - 所属一覧の role がスコープ内ロールなら、その順位で判定する。
 * - スコープ内ロールでない role（BE `MeController` は運営兼任者について、対象団体での割当にかかわらず運営の表示ロールを返す）
 *   は、対象スコープの権限 API の `scopeAdmin`（ADMIN 必須）/ `scopeAdminOrDeputy`（DEPUTY_ADMIN 以上）で実ロールを確かめる。
 *   フィールドが真偽値 true でなければ拒否側に倒す（運営ロールを理由に通さない。docs/security/03_role_authority_model.md §3.6）。
 * - 所属一覧・権限 API の取得失敗は例外（呼び出し元で「確認できなかった」として扱い、権限なしとは断定しない）。
 */
export function useAdminScopeAccessCheck() {
  const { findMyAffiliation } = useMyAffiliationLookup()
  const api = useApi()

  async function checkAdminScopeAccess(
    type: 'team' | 'organization',
    id: string,
    minRole: AdminScopeMinRole,
  ): Promise<AdminScopeAccess> {
    const affiliation = await findMyAffiliation(type, id)
    if (!affiliation) return { allowed: false, slug: null }
    if (isScopeRole(affiliation.role)) {
      return { allowed: meetsAdminScopeMinRole(affiliation.role, minRole), slug: affiliation.slug }
    }
    const base = type === 'team' ? 'teams' : 'organizations'
    const response = await api<{ data?: ScopeRoleFlags }>(
      `/api/v1/${base}/${encodeURIComponent(affiliation.slug)}/me/permissions`,
    )
    const flag = minRole === 'ADMIN' ? response?.data?.scopeAdmin : response?.data?.scopeAdminOrDeputy
    return { allowed: flag === true, slug: affiliation.slug }
  }

  return { checkAdminScopeAccess }
}

export interface AdminScopeGuardSource {
  /** 'team' | 'organization' | 'personal' など。team/organization 以外は判定対象外。 */
  scopeType: Ref<string> | ComputedRef<string>
  /** 数値スコープID（文字列化済み）。空文字は「未確定」として扱う。 */
  scopeId: Ref<string> | ComputedRef<string>
}

/**
 * 要求ロールを満たさなければダッシュボードへ戻す（トースト付き）。
 * 所属一覧の取得に失敗したとき（通信失敗・5xx）は「権限なし」と断定せず、追い出さずに `loadError` を立てて
 * エラーのトーストを出す（`ready` は false のまま。本文も読み込みも出さない）。
 * ページの `<script setup>` 冒頭で呼ぶこと。
 *
 * @param minRole 要求する最低ロール（既定 DEPUTY_ADMIN）
 * @param source 明示的なスコープ源（省略時は `useScopeStore().current` を使う）
 */
export interface AdminScopeGuardOptions {
  /**
   * 所属一覧の取得失敗をガード自身のトーストで知らせない（ページが自前でエラーを表示する場合）。
   * 失敗時に追い出さない・ready を立てない点は変わらない。
   */
  silentLoadError?: boolean
}

export function useAdminScopeGuard(
  minRole: AdminScopeMinRole = 'DEPUTY_ADMIN',
  source?: AdminScopeGuardSource,
  options: AdminScopeGuardOptions = {},
) {
  const scopeStore = useScopeStore()
  const scopeType = source?.scopeType ?? computed(() => scopeStore.current.type)
  const scopeId = source?.scopeId ?? computed(() => scopeStore.current.id ?? '')

  const { checkAdminScopeAccess } = useAdminScopeAccessCheck()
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
  /** 所属一覧の取得に失敗し、権限を確認できなかった（権限なしとは別。ページがエラー表示に使える）。 */
  const loadError = ref(false)
  /** 最後に始めた判定の通し番号。古い判定の結果で ready を立てない。 */
  let latestCheck = 0

  /**
   * 所属一覧（運営兼任者は権限 API の実ロール）から要求ロールを満たすかを判定する。
   * 取得に失敗したら例外（呼び出し元で「確認できなかった」として扱う）。
   */
  async function isAllowed(type: 'team' | 'organization', id: string): Promise<boolean> {
    return (await checkAdminScopeAccess(type, id, minRole)).allowed
  }

  /** 所属一覧を取得できなかった（通信失敗・5xx）。権限なしとは区別し、追い出さない。 */
  function reportLoadError() {
    loadError.value = true
    if (options.silentLoadError) return
    const toast = nuxtApp.$toast as
      | { add: (opts: Record<string, unknown>) => void }
      | undefined
    toast?.add({
      severity: 'error',
      summary: t('adminConsole.error.fetchFailedTitle'),
      detail: t('adminConsole.error.fetchFailedBody'),
      life: 5000,
    })
  }

  async function check() {
    const request = ++latestCheck
    // 判定が済むまでは本文も読み込みも出さない（スコープ切替の追随漏れもここで閉じる）。
    ready.value = false
    loadError.value = false
    const type = scopeType.value
    const id = scopeId.value
    // 個人スコープ・未確定はこのガードの対象外（ページ自身の案内に任せる）。
    if (!id || (type !== 'organization' && type !== 'team')) {
      ready.value = true
      return
    }
    let allowed: boolean
    try {
      allowed = await isAllowed(type, id)
    }
    catch (error) {
      // 所属一覧・権限 API の取得失敗は権限ありに倒さない（ready は false のまま＝本文も読み込みも出さない）。
      // ただし「権限なし」とも断定できないので、ダッシュボードへ追い出さずにエラーを知らせる。
      if (request !== latestCheck) return
      console.error('[useAdminScopeGuard] 所属一覧・権限の取得に失敗しました', error)
      reportLoadError()
      return
    }
    if (request !== latestCheck) return
    if (allowed) ready.value = true
    else deny()
  }

  onMounted(() => {
    void check()
  })
  watch([scopeType, scopeId], () => { void check() })
  return { ready, loadError }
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
