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
 * （`whenAdminGuardReady`）。取得失敗（`loadError`）は本文を隠したままにせず、失敗の表示と `retry` を出す。route middleware 化は slug を持たない横断ルートの既存ページにも
 * 波及するため今回は採らない。
 */

/**
 * スコープ内ロール（対象団体での割当）の順位。SYSTEM_ADMIN はここに置かない（運営専用でスコープでは部外者と同じ。
 * docs/security/03_role_authority_model.md §3.6）。ここに無いロールは常に拒否する。
 */
const ROLE_RANK: Record<string, number> = {
  GUEST: -1,
  SUPPORTER: -1,
  MEMBER: 0,
  DEPUTY_ADMIN: 1,
  ADMIN: 2,
}

export type AdminScopeMinRole = 'ADMIN' | 'DEPUTY_ADMIN'

/**
 * スコープ内ロールの role が要求ロール以上か。未所属（role なし）・スコープ内ロールでない role は常に false。
 * 所属一覧で判定するときは `checkAdminScopeAccess` を使うこと。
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

export interface AdminScopeAccess {
  /** 要求ロールを満たすか。 */
  allowed: boolean
  /** 所属していればその slug（未所属は null）。 */
  slug: string | null
}

/**
 * 横断ルート（/admin/*）の入口判定。所属一覧で所属を確かめ、対象スコープでの role が要求ロール以上かを返す。
 * middleware/admin-scope-query.ts（リンクのスコープの確認）と `useAdminScopeGuard`（ページ内ガード）が共有する。
 *
 * - 未所属は拒否。
 * - 所属一覧の role がスコープ内ロール（ADMIN / DEPUTY_ADMIN / MEMBER / GUEST / SUPPORTER）なら、その順位で判定する。
 * - スコープ内ロールでない role（SYSTEM_ADMIN 表示を含む）は、権限 API も呼ばずに拒否する（部外者と同じ扱い）。
 *   SYSTEM_ADMIN は運営専用で通常のチーム・組織に所属しない（docs/security/03_role_authority_model.md §3.6）ため、
 *   スコープ ADMIN / DEPUTY_ADMIN との兼任向けの分岐は持たない。
 * - 所属一覧の取得失敗は例外（呼び出し元で「確認できなかった」として扱い、権限なしとは断定しない）。
 */
export function useAdminScopeAccessCheck() {
  const { findMyAffiliation } = useMyAffiliationLookup()

  async function checkAdminScopeAccess(
    type: 'team' | 'organization',
    id: string,
    minRole: AdminScopeMinRole,
  ): Promise<AdminScopeAccess> {
    const affiliation = await findMyAffiliation(type, id)
    if (!affiliation) return { allowed: false, slug: null }
    // isScopeRole でないロールは ROLE_RANK に無く meetsAdminScopeMinRole が false を返す（fail closed）。
    return { allowed: meetsAdminScopeMinRole(affiliation.role, minRole), slug: affiliation.slug }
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
 * `ready` だけで本文を `v-if` するページは、取得失敗のとき本文が空白のまま戻れなくなる。ページは `loadError` を読んで
 * 失敗を表示し、`retry` で判定をやり直せるようにすること（CMP-261225-0902）。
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
   * 所属一覧から要求ロールを満たすかを判定する。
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
      // 所属一覧の取得失敗は権限ありに倒さない（ready は false のまま＝本文も読み込みも出さない）。
      // ただし「権限なし」とも断定できないので、ダッシュボードへ追い出さずにエラーを知らせる。
      if (request !== latestCheck) return
      console.error('[useAdminScopeGuard] 所属一覧の取得に失敗しました', error)
      reportLoadError()
      return
    }
    if (request !== latestCheck) return
    if (allowed) ready.value = true
    else deny()
  }

  /**
   * 判定をやり直す（所属一覧の取得失敗の表示に置く再試行ボタン用）。取得できれば ready が立ち、
   * `whenAdminGuardReady` で登録した読み込みが走る（ブラウザの再読み込みなしで回復する）。
   */
  function retry(): Promise<void> {
    return check()
  }

  onMounted(() => {
    void check()
  })
  watch([scopeType, scopeId], () => { void check() })
  return { ready, loadError, retry }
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
