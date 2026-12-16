import { isScopeNotFound } from '~/utils/loadError'
import { navigationSupersededChecker } from '~/utils/navigationGeneration'

/**
 * 管理コンソール（`/teams|organizations/[slug]/admin` 配下）のアクセス制御ミドルウェア。
 *
 * 設計書: docs/features/F10.1.1_team_org_admin_console/01_console_routes.md §5 /
 *         04_security_authorization.md / 05_decisions.md §5・§8
 *
 * ## 方針（§5.1 / 05 §5）
 * - スコープのロールを `useRoleAccess(scopeType, slug)` で解決し `isAdminOrDeputy` を判定する。
 * - **「権限不足（正常に false）」と「取得失敗（例外・タイムアウト・5xx）」を区別する**:
 *   - 取得失敗（`ok: false` の 5xx・通信断・閉鎖）→ エラー画面（503 相当・再試行）。権限なしに倒さない（症状を隠さない）。
 *   - 権限不足（`ok: true` かつ非管理者）→ スコープトップへリダイレクト＋エラートースト。
 *   - 権限情報の 403/404（不在 slug・閲覧できないスコープ）→ 権限不足と同じ（CMP-261124-0159 PR-E2EFIX）。
 *     実在するが権限が無いスコープと見え方（遷移先・トースト）を同じにし、存在オラクルを作らない。スコープトップでは
 *     シェルが詳細の 403/404 を共通の「見つかりません」で出す。
 * - **404 による存在秘匿はしない**（05 §8・プロジェクト慣習）。列挙防止の本丸は BE の scope 絞り込み＋F00 認可。
 *
 * これは UX（誤遷移の早期遮断）のための表示制御であり、認可の最終判断ではない。
 * BE は各 API で必ず認可チェックを通す（04 §2）。
 */
export default defineNuxtRouteMiddleware(async (to) => {
  // ロール取得は client の認証トークン（localStorage）に依存するため SSR ではスキップする。
  // auth ミドルウェアと同じ作法（SSR では判定材料が無いので素通り、client で確定させる）。
  if (import.meta.server) return

  // slug が空の場合はミドルウェアを素通りさせ、ページ側でルート不一致を処理する。
  const slug = String(to.params.slug ?? '')
  if (!slug) return

  const scopeType = to.path.startsWith('/organizations/') ? 'organization' : 'team'
  const basePrefix = scopeType === 'organization' ? '/organizations' : '/teams'

  const nuxtApp = useNuxtApp()
  const t = (key: string): string => nuxtApp.$i18n.t(key)
  // 待ち（所属一覧・権限情報の取得）の間に別の遷移が始まったら、古い応答では何もしない
  // （リダイレクト・拒否トースト・503 が後発の遷移に干渉しない。admin-scope-query と同じ流儀）。
  const superseded = navigationSupersededChecker(nuxtApp, to)

  // 数値 ID の URL（/teams/1/admin/...）: me/permissions は slug 専用（数値だと 404）なので、権限判定の前に
  // 所属一覧から slug を解決して slug 版の同じ path へ replace で寄せる（path 後半・query・hash を保持）。
  // BE は数字だけの slug を禁止している（SlugValidator）ため slug と取り違えない。
  // 所属外・存在しない ID は権限なしと同じ扱い（管理 API・me/permissions は呼ばない）。
  let numericNotMember = false
  if (/^[1-9]\d*$/.test(slug)) {
    const scope = useMyScopeNumericId(scopeType, slug)
    const loaded = await scope.ensureLoaded()
    if (superseded()) return
    if (!loaded.ok) {
      throw createError({
        statusCode: 503,
        statusMessage: t('adminConsole.error.fetchFailedTitle'),
        data: { body: t('adminConsole.error.fetchFailedBody') },
        fatal: true,
      })
    }
    const resolved = scope.scopeSlug.value
    if (resolved && resolved !== slug) {
      // to.params.slug はデコード済み・to.path はエンコード済み（/teams/%31/... は slug='1'）なので、長さで
      // slice せず、生のパスのセグメント境界（['', 'teams', <識別子>, ...]）で識別子セグメントだけを置き換える。
      // エンコード済みの数値 ID（%31）も同じ数値 ID として解決する（別の URL は決して作らない）。
      const segments = to.path.split('/')
      segments[2] = encodeURIComponent(resolved)
      return navigateTo(
        { path: segments.join('/'), query: to.query, hash: to.hash },
        { replace: true },
      )
    }
    if (!resolved) numericNotMember = true
  }

  const scopeTop = `${basePrefix}/${slug}`

  // 所属外の数値 ID は権限情報を引かず、権限なしと同じ扱いにする（me/permissions は slug 専用）。
  const access = useRoleAccess(scopeType, slug)
  const result = numericNotMember ? { ok: true as const } : await access.loadPermissions()
  if (superseded()) return

  // 取得失敗（BE 障害等）。権限なしに倒さず 503 でフルページエラーへ落とす（握りつぶさない）。
  // 取得失敗は 503 で正直に伝播。リッチな再試行画面 UX（専用 error.vue）は本フェーズ対象外。
  // 権限情報の 403/404 は「取得失敗」ではなく「権限なし」の結果（下の権限不足と同じ扱い）。
  // 不在 slug だけをエラー画面にすると、実在するスコープとの見え方の差が存在オラクルになる。
  const denied = !result.ok && isScopeNotFound(result.error)
  if (!result.ok && !denied) {
    throw createError({
      statusCode: 503,
      statusMessage: t('adminConsole.error.fetchFailedTitle'),
      data: { body: t('adminConsole.error.fetchFailedBody') },
      // fatal: true = Nuxt フルページエラーに落とす（権限なしへの誤倒しを防ぐ正しい挙動）。
      fatal: true,
    })
  }

  // 権限不足: プロジェクト慣習に従いスコープトップへ戻す（404 にしない）＋エラートースト。
  if (denied || numericNotMember || !access.isAdminOrDeputy.value) {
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
    return navigateTo(scopeTop)
  }
})
