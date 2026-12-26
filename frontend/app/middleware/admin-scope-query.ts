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
 *   ただしアプリ初期化完了後の同じ画面のままのスコープ変更（from と to のページが同じ）では、エラー画面にせず遷移を
 *   中断して入力中のフォームを残し、再試行を促すトーストを出す（ルートミドルウェアは画面の onBeforeRouteUpdate＝未保存確認
 *   より先に走る。Codex8 P2）。初回表示（Nuxt が app:created で同じ URL へ force の replace をする。isHydrating 中・
 *   from が START_LOCATION）は同じ画面に見えても 503 にする（Codex9 P1）。
 * - クエリは共通パーサー `parseAdminScopeQuery` で読み、配列形式（単要素を含む）は不正として拒否する。8 画面のスコープ解釈も
 *   同じパーサーの結果（または、このミドルウェアが揃えた current）に統一する（Codex9 P2）。
 * - SYSTEM_ADMIN を理由に素通しさせない（docs/security/03_role_authority_model.md §3.6）。スコープ内ロール
 *   （ADMIN / DEPUTY_ADMIN / MEMBER / GUEST / SUPPORTER）以外の role（SYSTEM_ADMIN 表示を含む）は、権限 API も呼ばず
 *   部外者と同じく拒否する（兼任向けの分岐は持たない。`useAdminScopeAccessCheck`。Codex5 P2）。
 * - 必要ロールはルーターと同じ正規化（末尾スラッシュ・英字の大小）で共通定義から引く。共通定義に無いページでクエリが
 *   使われたら、必要ロール不明として拒否する（低い権限へフォールバックしない。Codex3 P2-a）。
 * - 値なし（`?scope`）・空文字のクエリは「指定なし」ではなく不正値として拒否する（Codex3 P2-b）。
 *
 * ## 遷移の競合（Codex3 P1-a / Codex4 P1-a）
 * 所属確認の応答待ちに利用者が別の画面へ移ると、前の遷移はルーターがキャンセルしても、このミドルウェアの非同期処理は
 * 続く。遅れて返った応答で current（と localStorage）を書き換えると、B の URL のまま A の管理 API を操作できてしまう。
 * - 世代管理: Nuxt のルーターが各遷移の先頭（ミドルウェアより前）で呼ぶ `page:loading:start` ごとに世代を進め、
 *   その遷移の世代は遷移の先頭で to ごとに刻む（先頭のグローバルミドルウェア `00.admin-navigation-generation.global.ts`。
 *   このミドルウェアは他のグローバルミドルウェアの await と動的 import を待ってから動くので、自分の実行時点で世代を
 *   読むと後発の遷移の世代を取り違える。Codex6 P2-a。`utils/navigationGeneration.ts`）。応答が返った時点（と、
 *   拒否する時点）で世代が進んでいたら（＝後から別の遷移が始まった）何もせず中断する（反映・トースト・誘導・503 をしない）。
 * - 確定時反映: current の書き換えは、この遷移そのもの（同じ `to`）が失敗なしに確定した afterEach でだけ行う。
 *   キャンセル・中断・別の遷移の確定では反映しない（一度きりで破棄する）。登録の解除は自分の遷移の終わりか、
 *   他の遷移の正常確定でだけ行い、他の遷移のキャンセルでは解除しない（古い遷移のキャンセルが後発の遷移の反映を
 *   止めないため。Codex4 P1-a）。ページの描画（definePageMeta の key が
 *   current の種別＋ID を含む）は確定後なので、ページは揃った current で作られる。
 * - 確定時照合（Codex8 P1）: 所属確認の時点で current がクエリと一致していても afterEach を登録し、確定時に照合する
 *   （通過後〜確定前に useScopeRouteSync 等が別スコープを書き得る）。確定後は画面の表示中、同期 watcher で current を
 *   クエリのスコープに保つ（ページキーが current を含むので、URL と異なるスコープで作り直されて API を呼ばせない）。
 *
 * これは UX（誤操作の早期遮断）のための表示制御で、認可の最終判断は BE が各 API で行う。
 * 対象ページは `definePageMeta({ middleware: ['auth', 'admin-scope-query'] })` を指定する
 * （番人: tests/unit/middleware/admin-scope-query.spec.ts）。
 */
import { findAdminPageRequiredRole, parseAdminScopeQuery } from '~/composables/useScopeAdminMenuItems'
import { useAdminScopeAccessCheck, type AdminScopeAccess } from '~/composables/useAdminScopeGuard'
import { navigationSupersededChecker } from '~/utils/navigationGeneration'
import { START_LOCATION, type RouteLocationNormalized } from 'vue-router'

/** ルートの画面（一致レコードのパス。無ければルーターと同じ規則＝英字の大小・末尾スラッシュを無視して正規化した path）。 */
function pageOf(route: RouteLocationNormalized): string {
  const matched = route.matched?.at(-1)?.path
  if (matched) return matched
  return (route.path.replace(/\/+$/, '') || '/').toLowerCase()
}

export default defineNuxtRouteMiddleware(async (to, from) => {
  // 所属一覧の取得は client の認証トークン（localStorage）に依存し、current の永続化もクライアントだけの関心事。
  // SSR では判定材料が無いので素通りし、client で確定させる（admin-console / auth と同じ作法）。
  if (import.meta.server) return

  const requested = parseAdminScopeQuery(to.query)
  if (requested === null) return

  const nuxtApp = useNuxtApp()
  const t = (key: string): string => nuxtApp.$i18n.t(key)
  /**
   * アプリ初期化中の遷移（初回表示）か。await より前に読む（応答待ちの間に初期化が終わっても初回表示として扱う）。
   * Nuxt 3.21 の router プラグインは、ルーター準備後に app:created で現在ルートへ `force: true` の replace を行う。
   * client のミドルウェアはこの replace で初めて走り（SSR hydration では準備時の初回遷移の後に beforeEach を登録するため
   * ここだけ）、from は初期ルート＝同じ画面になる。このとき nuxtApp.isHydrating は true（client では初期値 true で、
   * ページの Suspense 解決＝app:suspense:resolve で false になる。SPA 初期化でも同じ）。ルーター自体の初回遷移
   * （from が START_LOCATION）も初回表示として扱う。初回表示には保護すべき入力が無く、ここで中断（false）すると
   * SPA 初期化では Nuxt が 404 に、hydration では対象スコープ未確定のまま既存ルートが残るので、503 にする（Codex9 P1）。
   */
  const initialNavigation = nuxtApp.isHydrating || from === START_LOCATION
  /**
   * この遷移の後に別の遷移が始まったか（＝この遷移はもう表示されない）。世代は遷移の先頭（先頭のグローバル
   * ミドルウェア）で to ごとに刻んだものを使う。このミドルウェアは動的 import 待ちの後に動くので、ここで世代を
   * 読むと後発の遷移の世代を取り違える（Codex6 P2-a）。
   */
  const superseded = navigationSupersededChecker(nuxtApp, to)

  function showErrorToast(summaryKey: string, detailKey: string) {
    const toast = nuxtApp.$toast as
      | { add: (opts: Record<string, unknown>) => void }
      | undefined
    toast?.add({ severity: 'error', summary: t(summaryKey), detail: t(detailKey), life: 5000 })
  }

  function deny() {
    showErrorToast('adminConsole.middleware.accessDeniedTitle', 'adminConsole.middleware.accessDeniedBody')
    return navigateTo('/dashboard')
  }

  // 拒否（トースト・誘導）も、後から別の遷移が始まっていたら行わない（古い遷移の結果は破棄する。Codex6 P2-a）。
  if (requested === 'invalid') return superseded() ? false : deny()

  const { scopeType, numericScopeId } = requested
  // 必要ロールは管理メニューの共通定義から引く（メンバー権限は ADMIN、他は DEPUTY_ADMIN 以上）。
  // ルートの一致レコード（正規のパス）を優先し、無ければ to.path をルーターと同じ規則で正規化して引く。
  // 共通定義に無いページで使われたら必要ロールが分からないので拒否する（低い権限へフォールバックしない）。
  const pagePath = to.matched?.at(-1)?.path ?? to.path
  const requiredRole = findAdminPageRequiredRole(scopeType, pagePath)
  if (!requiredRole) return superseded() ? false : deny()
  const minRole = requiredRole === 'ADMIN' ? 'ADMIN' : 'DEPUTY_ADMIN'

  // 所属とロールの確認（スコープ内ロール以外は拒否）。
  const { checkAdminScopeAccess } = useAdminScopeAccessCheck()
  let access: AdminScopeAccess
  try {
    access = await checkAdminScopeAccess(scopeType, String(numericScopeId), minRole)
  }
  catch (error) {
    // 後から別の遷移が始まっていたら、この遷移の結果はもう表示されない。エラー画面も出さずに中断する。
    if (superseded()) return false
    // 取得失敗は「権限なし」と断定しない。ページ（管理 API）へも進ませない（握りつぶさず 503 で伝える）。
    console.error('[admin-scope-query] 所属一覧の取得に失敗しました', error)
    // アプリ初期化完了後の同じ画面のままのスコープ変更（表示中の画面がある）なら、エラー画面に切り替えず遷移を
    // 中断する（Codex8 P2）。ルートミドルウェアは画面の onBeforeRouteUpdate（未保存確認）より先に走るので、ここで
    // fatal にすると入力中のフォームが確認なしに失われる。中断すれば URL・current・画面（入力）はそのままで、
    // 同じリンクで再試行できる。初回表示（直打ち・新しいタブ・再読み込み）は対象外（Codex9 P1）。
    if (!initialNavigation && pageOf(from) === pageOf(to)) {
      showErrorToast('adminConsole.middleware.scopeSwitchFailedTitle', 'adminConsole.middleware.scopeSwitchFailedBody')
      return false
    }
    // 初回表示（直打ち・新しいタブ）・別の画面からの遷移では表示中の入力が無いので、従来どおり 503 のエラー画面で伝える。
    throw createError({
      statusCode: 503,
      statusMessage: t('adminConsole.error.fetchFailedTitle'),
      data: { body: t('adminConsole.error.fetchFailedBody') },
      fatal: true,
    })
  }

  // 応答待ちの間に別の遷移が始まっていたら、古い応答では反映も拒否（トースト・誘導）もしない。
  if (superseded()) return false

  if (!access.allowed) return deny()

  const scopeStore = useScopeStore()
  const fallbackName = access.slug ?? ''
  const matchesQuery = () => scopeStore.current.type === scopeType && scopeStore.current.id === String(numericScopeId)
  function applyScope() {
    if (scopeType === 'team') {
      const team = useTeamStore().myTeams.find(item => item.id === numericScopeId)
      scopeStore.setTeamScope(numericScopeId, team ? team.nickname1 || team.name : fallbackName)
    }
    else {
      const organization = useOrganizationStore().myOrganizations.find(item => item.id === numericScopeId)
      scopeStore.setOrganizationScope(numericScopeId, organization ? organization.nickname1 || organization.name : fallbackName)
    }
  }
  /**
   * 確定した画面（to）が表示されている間、current をクエリのスコープに保つ（Codex8 P1）。
   * current を書く他系統（`useScopeRouteSync`・`useAlignedScopeNumericId`）は書き込み直前に表示中のルートが
   * チーム／組織のページかを照合するので、/admin/* の表示中には書かない設計だが、照合の漏れや新しい書き手が
   * 足されても、画面が URL と異なるスコープで作り直されて管理 API を呼ぶことがないよう、ここで一か所で守る。
   * 同期 watcher で書き換えの直後（ページキーの再評価・描画より前）に戻す。画面が切り替われば（currentRoute が
   * to でなくなれば）監視を外し、以後の current の変更には関わらない。
   */
  function keepScopeWhileDisplayed() {
    const router = nuxtApp.$router
    if (router.currentRoute.value !== to) return
    const stopWatch = watch(
      [() => scopeStore.current, () => router.currentRoute.value],
      () => {
        if (router.currentRoute.value !== to) {
          stopWatch()
          return
        }
        if (!matchesQuery()) applyScope()
      },
      { flush: 'sync' },
    )
  }
  // 照合と反映はこの遷移が失敗なしに確定したときだけ（一度きり）。所属確認の時点で current がクエリと一致していても
  // 登録する: ミドルウェア通過後〜確定前に他系統（`useScopeRouteSync` 等）が別スコープを書き得るため、確定時に
  // 照合し、異なれば揃える（Codex8 P1）。登録の解除は、この登録の持ち主（この遷移）に関わる終わり方でだけ行う
  // （Codex4 P1-a）。afterEach は全登録者に配られるので、他の遷移の終わりで無条件に解除すると、
  // 古い遷移 A のキャンセルが後発の遷移 B の登録まで消し、B が確定しても反映されなくなる。
  // - 自分の遷移の終わり（確定・キャンセル・中断）: 解除する。確定で、後から別の遷移が始まっていなければ照合・反映する。
  // - 他の遷移が失敗なしに確定: 自分の遷移はもう表示されないので、反映せずに解除する。
  // - 他の遷移の失敗（キャンセル等）: 自分には関係ないので何もしない（登録を残す）。
  const stop = nuxtApp.$router.afterEach((finishedTo, _from, failure) => {
    if (finishedTo !== to) {
      if (!failure) stop()
      return
    }
    stop()
    if (failure || superseded()) return
    if (!matchesQuery()) applyScope()
    keepScopeWhileDisplayed()
  })
})
