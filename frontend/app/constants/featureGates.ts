/**
 * 未公開機能の route 層隔離（Gate 基盤工事②）の URL パスプレフィクス対応表と純関数群。
 *
 * ## gate_key の発行元
 * `gate_key` の**唯一の発行元は棚卸し台帳** `docs/inventory/feature-inventory.yaml` の
 * `release.gate_key`（SCREAMING_SNAKE）である。本ファイルはそれに **route を束縛する**だけで、
 * 新しい gate_key をここで生み出してはならない。
 *
 * ## なぜ FE 側の定数なのか（YAML を読まない理由）
 * FE に YAML パーサ依存を足したりビルド時コード生成を挟むと、FE のビルド経路が台帳の書式に
 * 結合してしまう。よって束縛表は素の TypeScript 定数として持ち、台帳との二重管理の破綻は
 * 番人テスト `FeatureGateRouteMapGuardTest`（BE 側・ソース走査型）が CI で検出する。
 *
 * ## なぜ global middleware ＋ 対応表なのか（definePageMeta 自己申告にしない理由）
 * named middleware ＋ `definePageMeta` の自己申告方式は、宣言忘れがそのまま fail-open
 * （= 未公開機能の漏洩）になる。global middleware ＋ 対応表なら、漏れは「余計に弾く」側へ倒れる。
 */

// nuxt.config.ts が本ファイルを直接 import する（buildGateRouteRules）ため、別名 `~` ではなく相対パスで読む。
import { EXTENDED_SCOPE_CLOSED_ROUTES } from './extendedScopeRoutes.generated'

/** 拒否時の戻り先。ガード対象外である必要がある（無限リダイレクト防止）。 */
export const GATE_FALLBACK_PATH = '/dashboard'

/**
 * gate_key → ガード対象の URL パスプレフィクス。
 *
 * 台帳で隔離対象（`release.beta` が β限定 / 内部限定 / 停止）かつ `gate_key` が発行済みの機能は、
 * ここに必ず束縛が必要（番人 `FeatureGateRouteMapGuardTest` の (ii) が検出する）。
 * 実ページを1枚も持たない機能だけ台帳側の `gate_key` を null のままにする
 * （現時点では weather-health のみ）。
 *
 * **入口だけでなく所属ページを網羅すること。** `/shift` を1本書いても `/my/shift` や
 * `/teams/{slug}/shifts` は覆われない。番人 `FeatureGatePageCoverageGuardTest` が
 * `frontend/app/pages/` を走査し、台帳の `release.route_keywords` に一致するのに
 * 覆われていないページを red にする。
 *
 * **束縛しないページは台帳の `route_coverage_exclusions` に理由付きで宣言する。**
 * 配信停止（`/ads/unsubscribe`）や招待受諾（`/care-links/invitations/[token]`）は
 * `definePageMeta({ auth: false })` の未ログイン導線であり、塞ぐと機能自体が成立しないため除外した。
 */
export const GATE_ROUTE_MAP: Record<string, string[]> = {
  FEATURE_SHIFT_ENABLED: [
    '/shift',
    '/my/shift',
    '/my/shifts',
    '/my/shift-availability',
    '/my/shift-request',
    '/admin/shift-budget',
    '/teams/*/shifts',
    '/teams/*/settings/shift',
  ],
  FEATURE_MATCHING_ENABLED: [
    '/matching',
    '/jobs',
    '/me/jobs',
    '/me/match-analytics',
    '/teams/*/jobs',
    '/teams/*/matching',
    '/teams/*/admin/matching',
    '/teams/*/match-analytics',
    '/teams/*/members/*/match-analytics',
  ],
  FEATURE_BILLING_PAYMENT_ENABLED: [
    '/billing',
    '/payments',
    '/contracts',
    '/wallet',
    '/settings/billing',
    '/system-admin/billing',
    '/me/payments',
    '/organizations/*/payments',
    '/organizations/*/payment-requests',
    '/organizations/*/settings/billing',
    '/teams/*/payments',
    '/teams/*/payment-requests',
    '/teams/*/billing',
    '/teams/*/settings/billing',
  ],
  FEATURE_PROMOTION_ENABLED: [
    '/me/ad-deliveries',
    '/settings/ad-preferences',
    '/admin/ad-credit-limit-requests',
    '/admin/ad-rate-cards',
    '/admin/advertiser-accounts',
    '/admin/campaigns',
    '/admin/promotions',
    '/system-admin/advertising',
    '/organizations/*/advertiser',
    '/organizations/*/signage',
    '/teams/*/advertiser',
    '/teams/*/signage',
  ],
  FEATURE_MARKET_ENABLED: ['/market', '/me/market', '/teams/*/market', '/organizations/*/market'],
  FEATURE_WORKFLOW_FORMS_ENABLED: [
    '/organizations/*/forms',
    '/organizations/*/workflows',
    '/teams/*/forms',
    '/teams/*/workflows',
  ],
  FEATURE_FACILITY_ENABLED: [
    '/organizations/*/equipment',
    '/organizations/*/facilities',
    '/organizations/*/parking',
    '/teams/*/equipment',
    '/teams/*/facilities',
    '/teams/*/parking',
  ],
  FEATURE_PROPERTY_REPAIRPLAN_ENABLED: [
    '/property-disclosure',
    '/property-history',
    '/teams/*/repair-plan',
  ],
  FEATURE_FAMILY_CARE_ENABLED: [
    '/families',
    '/me/care-links',
    '/me/guardianship',
    '/teams/*/school-attendance',
    '/my/school-attendance',
  ],
  FEATURE_SKILL_RESUME_ENABLED: ['/my/resume', '/teams/*/skills'],
  FEATURE_RECRUITMENT_ENABLED: [
    '/recruitment-listings',
    '/scopes/*/*/no-show-waivers',
    '/scopes/*/*/no-shows',
    '/scopes/*/*/penalty-settings',
    '/system-admin/recruitment-waivers',
    '/me/recruitment-listings',
    '/me/recruitment-feed',
    '/me/recruitment-cancellation-fees',
    '/me/recruitment-payments',
    '/organizations/*/recruitment-listings',
    '/teams/*/recruitment-listings',
    '/teams/*/recruitment-templates',
    '/teams/*/cancellation-policies',
    '/organizations/*/recruitment-templates',
    '/villages/*/admin/recruit-categories',
    '/villages/*/match-recruits',
  ],
  FEATURE_SUCCESSION_PROXY_ENABLED: [
    '/admin/proxy',
    '/admin/proxy-desk',
    '/my/proxy-requests',
    '/organizations/*/succession',
  ],
  FEATURE_GDPR_DISCLOSURE_ENABLED: ['/system-admin/gdpr'],
  // 通報対応（/admin/reports。旧 /admin/moderation は転送ページ）はゲート対象外（CMP-260924-0011）。
  FEATURE_MODERATION_INCIDENT_ENABLED: [
    '/system-admin/incident-banners',
    '/organizations/*/incidents',
    '/teams/*/incidents',
  ],
  FEATURE_WEBHOOK_SYNC_ENABLED: [
    '/sync',
    '/settings/calendar-sync',
    '/organizations/*/webhooks',
    '/teams/*/webhooks',
  ],
  FEATURE_TRANSLATION_SEARCH_ENABLED: [
    '/organizations/*/translations',
    '/organizations/*/analytics',
    '/teams/*/analytics',
    '/system-admin/analytics',
  ],
  FEATURE_GAMIFICATION_ENABLED: [
    // CMP-260918-0024: ゲーミフィケーションはチーム固有機能に決定。組織ページは削除済み。
    '/organizations/*/supporters',
    '/teams/*/gamification',
    '/teams/*/supporters',
  ],
}

/** 末尾スラッシュを落として比較用に正規化する（`/shift/` と `/shift` を同一視する）。 */
function normalizePath(path: string): string {
  if (path.length > 1 && path.endsWith('/')) {
    return path.replace(/\/+$/, '') || '/'
  }
  return path
}

/**
 * パスをセグメント配列にする（先頭の空要素を落とし、小文字にそろえる）。
 *
 * vue-router は大文字小文字を区別しない（`sensitive: false`）ので `/Pricing` も `/pricing` のページを開く。
 * 照合側が区別すると `/Pricing`・`/teams/x/Shifts` の直打ちで隔離・閉鎖をすり抜けるため、小文字で比べる。
 * 束縛表（{@link GATE_ROUTE_MAP}・閉鎖表）は全て小文字で、動的セグメントは `*` なので slug を小文字にしても
 * 一致の結果は変わらない（slug の値そのものは比べない）。
 */
function segments(path: string): string[] {
  return normalizePath(path)
    .toLowerCase()
    .split('/')
    .filter((s) => s.length > 0)
}

/**
 * プレフィクスがパスを覆うか判定する（セグメント単位）。
 *
 * プレフィクスの `*` は**1セグメントちょうど**にマッチする（動的セグメント用）。
 * 例: `/teams/{slug}/shifts` は `/teams/my-team/shifts` と `/teams/my-team/shifts/1/board` を覆い、
 *     `/teams/my-team/settings` は覆わない。
 *
 * 素の `startsWith` は隣接名を巻き込む（`/shift` が `/shift-budget` を巻き込む）ため使わない。
 * セグメント単位で比較することで境界は自動的に守られる。
 */
export function prefixCovers(prefix: string, path: string): boolean {
  const pre = segments(prefix)
  const target = segments(path)
  if (target.length < pre.length) return false
  for (let i = 0; i < pre.length; i++) {
    const p = pre[i]!
    if (p === '*') continue
    if (p !== target[i]) return false
  }
  return true
}

/**
 * パスに対応する gate_key を返す（対象外なら null）。
 *
 * 複数のプレフィクスに一致した場合は**最長一致**（セグメント数が多い方）を採る。
 */
export function matchGateKey(path: string): string | null {
  let matchedKey: string | null = null
  let matchedDepth = -1

  for (const [gateKey, prefixes] of Object.entries(GATE_ROUTE_MAP)) {
    for (const prefix of prefixes) {
      const depth = segments(prefix).length
      if (depth > matchedDepth && prefixCovers(prefix, path)) {
        matchedKey = gateKey
        matchedDepth = depth
      }
    }
  }

  return matchedKey
}

/** 子ども別学校出欠は家族ケアに加え、学校出欠APIのゲートも必要。 */
export function requiredGateKeys(path: string): string[] {
  const primaryGate = matchGateKey(path)
  if (primaryGate === null) return []
  return prefixCovers('/my/school-attendance', path)
    ? [primaryGate, 'FEATURE_EXTENDED_SCOPE_ENABLED']
    : [primaryGate]
}

/**
 * ガード対象パスのうち<b>静的プレフィクスだけ</b>を SSR 対象外（クライアント描画のみ）にする
 * Nitro の routeRules を組み立てる。
 *
 * SSR 実行時はフラグを取得できない（公開フラグ API は localStorage のトークンに依存し、
 * ①の plugin は `.client` 限定）。`ssr: false` にしたパスについては、
 * フラグが未確定な状態で未公開ページの HTML がサーバーから出力されることを防げる。
 *
 * <h2>守備範囲は全域ではない（過大に読まないこと）</h2>
 * <b>`*`（動的セグメント）を含むプレフィクスは routeRules に出さないため、SSR 抑止が掛からない。</b>
 * 実測の内訳は次のとおりで、<b>およそ半分が抑止の対象外</b>である。
 * <ul>
 *   <li>静的プレフィクス（`ssr: false` を出す） … 48 件</li>
 *   <li>動的プレフィクス（<b>出さない = SSR 抑止なし</b>） … 54 件（`/teams/{slug}/…`・
 *       `/organizations/{slug}/…` 系がまるごと該当）</li>
 * </ul>
 * この 54 経路は <b>routeRules による SSR 抑止も middleware 判定も掛からない</b>
 * （middleware は SSR では `ssr-defer` で一切判定しないため）。
 * 隔離は<b>ハイドレーション後のクライアント側判定だけに依存する</b>。
 *
 * 帰結: <b>フラグを閉じた状態では、未公開機能の「画面の外枠」（見出し・ラベル・空の表）が
 * SSR 出力に露出しうる。</b>該当ページは `middleware: 'auth'` を持ち、データ取得も
 * `onMounted` のクライアント限定なので載るのはデータではなく枠に留まる。
 * seed 済みフラグが全て有効な現時点では実際に漏れるものは無く、
 * <b>この穴が効いてくるのは β公開時にフラグを閉じた後</b>である。
 * 追跡: docs/inventory/feature-inventory.yaml の各対象行の blockers と Issue #2888。
 *
 * <h2>なぜ `/teams/**` まで広げないのか（判断であって、防げているという主張ではない）</h2>
 * Nitro の routeRules は Vue Router の動的セグメント（`[slug]`）を解さないため、
 * `/teams/{slug}/shifts` を表現するには `/teams/**` まで広げるしかない。しかしそれは
 * <b>チーム配下の全ページの SSR を止める</b>ことを意味し、
 * `slug-redirect.global.ts` が SSR 実行時にのみ返せる「本物の HTTP 301」（旧 slug → 新 slug）を
 * 丸ごと壊す。SEO・ブックマークの継承という出荷済みの契約を壊す代償の方が、
 * 枠の露出より大きいと判断した。
 *
 * この非対称性は {@code tests/unit/constants/featureGates.spec.ts} が件数比ごと固定している
 * （静的/動的の内訳が変わったらテストが落ちて気付けるようにするため）。
 */
export function buildGateRouteRules(): Record<string, { ssr: false }> {
  const rules: Record<string, { ssr: false }> = {}
  for (const prefixes of Object.values(GATE_ROUTE_MAP)) {
    for (const prefix of prefixes) {
      if (prefix.includes('*')) continue
      rules[prefix] = { ssr: false }
      rules[`${prefix}/**`] = { ssr: false }
    }
  }
  return rules
}

/**
 * パスが先行リリースの範囲外ルート（閉鎖表 {@link EXTENDED_SCOPE_CLOSED_ROUTES}）に当たるか判定する
 * （先行リリース A4-1。CMP-261201-2347）。
 *
 * 閉鎖表は `docs/features/early_release/scope-out-routes.txt` から生成した定数で、
 * 閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` ひとつで開閉する。{@link GATE_ROUTE_MAP}（機能別キー）には混ぜない。
 * 判定は {@link prefixCovers}（セグメント単位の前置き。`*` は 1 セグメント）。範囲内パターンの真の前置きになる
 * 範囲外パターンは無いことを生成側の番人（test_page_inventory.py）が検査している。
 */
export function matchesExtendedScopeClosure(path: string): boolean {
  return EXTENDED_SCOPE_CLOSED_ROUTES.some((prefix) => prefixCovers(prefix, path))
}

/**
 * Nitro のサーバー middleware（`server/middleware/extended-scope-closure.ts`）が、ページ要求ごとの閉鎖状態を置く
 * `event.context` のキー（先行リリース A4-2）。Vue 側の起動時プラグイン（`plugins/extended-scope-closure.ts`）が SSR でこれを読む。
 */
export const EXTENDED_SCOPE_CLOSURE_CONTEXT_KEY = 'extendedScopeClosure'

/**
 * 閉鎖キーの状態（三値）。`unknown` は未取得で、素通しにも閉鎖にも倒さず取得を促す。
 */
export type ClosureState = 'open' | 'closed' | 'unknown'

/** ガード判定の結果。 */
export type GateDecision =
  | { action: 'pass' }
  | { action: 'ssr-defer' }
  | { action: 'ensure' }
  | { action: 'deny'; gateKey: string }
  | { action: 'ensure-closure' }
  | { action: 'deny-closed' }

/**
 * ガード判定の純関数。
 *
 * ルートが開くのは「閉鎖表に当たるなら閉鎖キーが開」かつ「{@link GATE_ROUTE_MAP} に当たるならその機能別キーが ON」の
 * ときだけ（AND 評価）。閉鎖キーを先に評価する。
 *
 * - どちらにも当たらないパス → `pass`（閉鎖状態・フラグストアに一切触れない = happy-path 非干渉）
 * - **閉鎖表に当たるパスは SSR・未ログインでも判定する**（先行リリース A4-1。閉鎖キーは匿名で読める公開 API から取る）。
 *   - 閉鎖状態が未取得（`unknown`） → `ensure-closure`
 *   - 閉 → `deny-closed`（機能別キーは評価しない。ロールの抜け道なし）
 *   - 開 → 下の機能別キーの判定へ進む（機能別キーに当たらなければ `pass`）
 * - 機能別キーの判定（三値判定: enabled / disabled / unknown）:
 *   - SSR → `ssr-defer`。SSR では判定材料が無いので「通す」も「弾く」もしない。
 *     SSR 出力の抑止は {@link buildGateRouteRules} の `ssr: false` が担うが、
 *     <b>それが掛かるのは静的プレフィクスのみ</b>で、動的セグメントを含む経路は抑止対象外である
 *     （詳細と帰結は {@link buildGateRouteRules} の doc を参照）。
 *   - **未認証 → `pass`**。機能別キーの公開フラグ API は認証必須なので、ここで取得を試みると 401 になり
 *     「取得失敗 = 503 フルページ」に化ける。未ログインでメール内リンク（例 `/contracts/123`）を
 *     開いた利用者が /login へ誘導されず 503 に叩き落とされる事故になるため、判定せず
 *     後段の named `auth` ミドルウェアへ委ねる（ログイン後に同じパスへ戻り、そこで正しく判定される）。
 *     なお、この委譲が穴にならないことは「ガード対象プレフィクス配下に auth:false のページを
 *     置かせない」番人（FeatureGatePageCoverageGuardTest）が担保する。
 *   - 公開フラグ未取得（unknown） → `ensure`。**素通りさせない**（fail-open 禁止）。
 *   - 取得済み → `enabled` の真偽で `pass` / `deny`。
 */
export function decideGate(input: {
  path: string
  closure: ClosureState
  isServer: boolean
  isAuthenticated: boolean
  publicLoaded: boolean
  enabled: (gateKey: string) => boolean
}): GateDecision {
  const closed = matchesExtendedScopeClosure(input.path)
  const gateKeys = requiredGateKeys(input.path)
  if (!closed && gateKeys.length === 0) return { action: 'pass' }
  if (closed) {
    if (input.closure === 'unknown') return { action: 'ensure-closure' }
    if (input.closure === 'closed') return { action: 'deny-closed' }
  }
  if (gateKeys.length === 0) return { action: 'pass' }
  if (input.isServer) return { action: 'ssr-defer' }
  // 未認証は判定せず後段の auth ミドルウェアに委ねる（詳細は上の doc コメント参照）。
  if (!input.isAuthenticated) return { action: 'pass' }
  if (!input.publicLoaded) return { action: 'ensure' }
  const gateKey = gateKeys.find((key) => !input.enabled(key))
  return gateKey === undefined ? { action: 'pass' } : { action: 'deny', gateKey }
}

/**
 * 導線（リンク・タブ・カード・ナビ項目）を出してよいかの純関数（先行リリース A4-2。CMP-261201-2347）。
 *
 * ルートを開いたときに {@link decideGate} が通す（または通しうる）先にだけ導線を出す。見えるものは必ず踏める状態を保ち、
 * 「押すと閉鎖表示・ダッシュボードへ戻される」導線を作らない。
 *
 * - 閉鎖表に当たるパスは、閉鎖キーが開（`open`）のときだけ出す。未取得（`unknown`・取得失敗を含む）と閉は隠す
 *   （マスター御裁可 2026-12-11: 未取得・取得失敗のときは範囲外への導線を隠す = fail-closed）。
 * - {@link GATE_ROUTE_MAP} に当たるパスは、その機能別キーが ON のときだけ出す（未取得は出さない = fail-closed）。
 * - どちらにも当たらないパスは常に出す（閉鎖状態・フラグに依存しない）。
 *
 * 画面からは直接呼ばず、`useRouteAvailability().isRouteAvailable` を通す（判定の入口を 1 つに保つため。
 * 番人 `tests/unit/composables/useRouteAvailability.single-entry.spec.ts`）。
 */
export function isLinkTargetOpen(input: {
  path: string
  closure: ClosureState
  enabled: (gateKey: string) => boolean
}): boolean {
  if (matchesExtendedScopeClosure(input.path) && input.closure !== 'open') return false
  return requiredGateKeys(input.path).every((key) => input.enabled(key))
}
