<script setup lang="ts">
/**
 * チーム詳細「永続シェル」親レイアウトルート。
 *
 * # 役割（永続シェル方式 / SPA・村 pages/villages/[id].vue を範とする）
 *  Nuxt 3 では `pages/teams/[slug].vue` を置くと `pages/teams/[slug]/*.vue` の親になる。
 *  本ファイルはチーム詳細の「常駐シェル」として以下を 1 度だけ解決し、子タブへ provide する:
 *    - チームデータ（TODO一覧の初回はclient setup、他はonMounted取得・slug redirectフォールバック）
 *    - 権限（useRoleAccess）・ウィジェット可視性（useDashboardWidgetVisibility）
 *    - 予約モジュール有効フラグ・サポーターフォロー状態
 *    - TeamPageHeader の常駐描画 + follow/leave アクションの親集約
 *    - 管理者レンズ（adminLens）と、管理ルート滞在時のレンズ OFF リダイレクト
 *
 *  `<NuxtPage/>`（ScopePageShell の default slot 経由）でタブ本体だけを差し替えるため、
 *  タブ遷移時にヘッダ・タブ・サイドバーは再マウントされず、白画面ローディングが出ない。
 *
 * # 注意
 *  - `key: route => route.fullPath` は付けない（付けると子遷移で親が再マウントし崩壊）。
 *  - pageTransition(out-in) 対応でルート直下は単一 <div>。
 */
import type { FetchError } from 'ofetch'
import type { ViewerRole } from '~/types/dashboard'
import type { ScopeTab } from '~/types/scopeShell'
import type { TeamResponse } from '~/types/team'
import TeamSidebar from '~/components/TeamSidebar.vue'
import { provideTeamShellContext } from '~/composables/useTeamShellContext'
import { TEAM_ADMIN_SEGMENT_POLICY, useAdminSegmentGuard } from '~/composables/useAdminSegmentGuard'
import {
  canManageOrgAffiliation as resolveCanManageOrgAffiliation,
  canManagePermissionGroups as resolveCanManagePermissionGroups,
  canViewPermissionGroups as resolveCanViewPermissionGroups,
  shouldLeaveGuardedTeamTab,
} from '~/utils/teamAffiliationAccess'
import { resolveSlugRedirectPath } from '~/utils/slugRedirect'
import { isScopeNotFound } from '~/utils/loadError'
import { useDetailReloadLock } from '~/utils/detailReloadLock'
import { isFocusLost } from '~/utils/focusHandover'
import { isClientRuntime } from '~/utils/isClientRuntime'

definePageMeta({
  // 親シェルには middleware を付けない。付けると子ルート全体に継承され、
  // 認証不要の公開ページ（例 organizations/[slug]/teams/search=公開店舗検索,
  // recruitment-listings/new 等）まで認証必須化してしまう（F15.4 退行の根治）。
  // 認証は各シェル子ページ（index/info/... やウィジェット遷移先）が個別に持つ。
  layout: 'default',
})

const route = useRoute()
const { t } = useI18n()
const teamApi = useTeamApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { templateLabel, visibilityLabel } = useScopeLabels()
// 子ページの主 API が 403/404 だったとき本文を共通「見つかりません」に置き換える（CMP-261125-1108）
const {
  notFound: childMarkedNotFound,
  reset: resetChildNotFound,
  clear: clearChildNotFound,
  resetUnlessHydrating: resetChildNotFoundOnSetup,
  releaseOnUnmount: releaseChildNotFound,
  isRouteDenied,
} = useScopeNotFound()
/**
 * 子ページ部分を ScopeNotFound に置き換えるか。子ページの主 API の 403/404（markIfDenied）か、
 * ルートミドルウェア（org-role-guard 等）が描画前にこのパスを拒否したとき。後者では子ページを描画しない
 * （管理 API を呼ばせず、トーストも出させない）。
 */
const childNotFound = computed(() => childMarkedNotFound.value || isRouteDenied(route.path))
// マウント時にも下ろす（前回シェルを離れた後に届いた古い 403 を持ち越さない。hydration 中は SSR の状態を引き継ぐ）
resetChildNotFoundOnSetup()
/** シェル自身の詳細取得が 403/404 だった（slug 変更・取得成功・再試行で解除）。CMP-261125-1108 の裁定どおり 403 も 404 も同じ「見つかりません」。 */
const shellDenied = ref(false)
const showScopeNotFound = computed(() => childNotFound.value || shellDenied.value)

const teamSlug = computed(() => String(route.params.slug))

const {
  roleName,
  roleResolved,
  roleLoadFailed,
  roleLoadError,
  permissions,
  loading: roleLoading,
  loadPermissions,
  isAdmin,
  isScopeAdmin,
  canGrantAdminOnlyPermissions,
  isAdminOrDeputy,
  canManageScope,
  canManageRecruitments,
  can,
} = useRoleAccess('team', teamSlug)

/**
 * ブログへ直接書けるスコープ管理者か（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN。ブログ一覧の canWriteBlog と同じ判定）。
 * お知らせ配信の BLOG_POST チャネルはこの人にだけ出す（それ以外は BE の書込の門で 403。CMP-261207-0832）。
 */
const canPostBlog = computed(() => canManageScope.value && (isScopeAdmin.value || can('MANAGE_CONTENT')))

/**
 * 募集（札）の作成入口を出すか（BE の募集管理の門と同じ値 canManageRecruitments。在籍中の ADMIN か MANAGE_RECRUITMENTS を持つ
 * 在籍中の DEPUTY_ADMIN。取得中・取得失敗は出さない。CMP-261005-2105 → CMP-261217-1436）。
 */
const canCreateListing = canManageRecruitments

const {
  settings: widgetVisibilitySettings,
  fetch: fetchWidgetVisibility,
} = useDashboardWidgetVisibility('team', teamSlug)

const reservationEnabled = ref(false)
const memberIntroductionEnabled = ref(false)

/** サイドバーと同じモジュール有効条件を、上部の紹介導線にも適用する。 */
async function fetchModuleAvailability() {
  try {
    const { getTeamModules } = useModuleApi()
    const res = await getTeamModules(teamSlug.value)
    reservationEnabled.value = res.data.some(m => m.moduleSlug === 'reservation' && m.isEnabled)
    memberIntroductionEnabled.value = res.data.some(m => m.moduleSlug === 'member_intro' && m.isEnabled)
  }
  catch {
    // 取得失敗はモジュール未有効と同義（false フォールバック）
    reservationEnabled.value = false
    memberIntroductionEnabled.value = false
  }
}

// =============================================================================
// サポーターフォロー（CMP-261001-0835: 共通 composable に一本化。
// 詳細は useFollowSelfStatus.ts のコメントを参照。
// 旧実装は `if (roleName.value) return` で SUPPORTER ロール自身の状態を
// 一度も取得しない fail-open、取得失敗を NONE に潰す fail-open を抱えていた）。
// =============================================================================
const {
  followStatus,
  followLoading,
  followPermissionSyncError,
  followPermissionReloading,
  showCancelSupporterConfirm,
  fetchFollowStatus,
  applySupporter,
  cancelSupporter,
  retryFollowStatus,
  retryFollowPermissionSync,
} = useScopeFollowWiring({
  scopeSlug: teamSlug,
  api: {
    follow: teamApi.followTeam,
    unfollow: teamApi.unfollowTeam,
    getStatus: teamApi.getFollowStatus,
  },
  roleAccess: { roleName, roleLoadFailed, loadPermissions },
  refreshDetail: fetchTeam,
  // フォロー（サポーター）は先行リリースの範囲外機能。閉鎖中はフォロー API を呼ばない（陣 A4-2 T5・CMP-261201-2347）。
  extendedScopeOpen: useExtendedScopeOpen(),
})

// =============================================================================
// MEMBER 参加申請（柱③-A・CMP-260901-1538）
// =============================================================================
/**
 * PUBLIC & ACTIVE チームへの MEMBER 参加申請。申請者本人は PENDING 中に取り消せる（CMP-260909-1033）。
 *
 * 自分の申請状態の取得・送信は `useJoinRequestSelfStatus` に一本化している
 * （Codex 検分 CMP-260901-1538 第1巡 P1-1: 取得失敗を NONE に潰す fail-open を是正）。
 */
const {
  joinRequestStatus,
  joinRequestLoading,
  withdrawLoading: joinRequestWithdrawLoading,
  fetchJoinRequestStatus: fetchJoinRequestStatusRaw,
  applyJoinRequest: applyJoinRequestRaw,
  withdrawPendingJoinRequest,
} = useJoinRequestSelfStatus('team')

async function fetchJoinRequestStatus() {
  if (roleName.value) return
  if (team.value?.visibility?.visibility !== 'PUBLIC') return
  if (!team.value?.numericId) return
  await fetchJoinRequestStatusRaw(team.value.numericId)
}

async function applyJoinRequest() {
  if (!team.value?.numericId) return
  await applyJoinRequestRaw(team.value.numericId)
}

async function withdrawJoinRequest() {
  if (!team.value?.numericId) return
  await withdrawPendingJoinRequest(team.value.numericId)
}

// =============================================================================
// チームデータ + slug redirect
// =============================================================================
const team = ref<TeamResponse | null>(null)
const loading = ref(false)
/**
 * シェル内遷移時の再判定中か（AC-0159-98）。teamLoaded=true の古いタブでも、遷移のたびにチーム詳細を
 * 再取得して可否を判定し、終わるまで子ページを描かない（子の API が非公開化後の旧権限で動くのを防ぐ）。
 */
const revalidating = ref(false)
let revalidateSeq = 0
/** ok=成功 / denied=403・404 で閉じた / failed=5xx・通信失敗 / stale=後発の要求・slug 変更に追い越された */
type TeamFetchResult = 'ok' | 'denied' | 'failed' | 'stale'
const showLeaveConfirm = ref(false)

// 管理者レンズ（true=管理者ビュー, false=メンバービュー）。管理者は既定で管理者ビュー。
const adminLens = ref(true)

const effectiveViewerRole = computed<ViewerRole>(() =>
  !adminLens.value && isAdminOrDeputy.value ? 'MEMBER' : ((roleName.value as ViewerRole | null) ?? 'PUBLIC'),
)

// GUEST/未所属は TeamSidebar が項目を表示しないため、Drawer の起動アイコン自体を出さない。
// SUPPORTER には安否確認だけのメニューを出す（CMP-261226-0029）。
const showSidebar = computed(() => canOpenScopeSidebar(roleName.value))

const displayName = computed(
  () => team.value?.basicInfo?.nickname1 || team.value?.basicInfo?.name || '',
)

/**
 * チーム詳細の取得（CMP-261004-1942/1943）。
 *
 * - 静かな再取得: 既に team が取得済み（null でない）なら `loading` を立てない。
 *   応援・解除後の人数取り直しで全画面スピナーを出し、ヘッダ・確認ダイアログを
 *   一瞬消さないため（AC-1）。
 * - 世代ガード: 「最後に発行した要求」かつ「slug が要求時と同じ」応答だけを反映する（AC-5）。
 *   slug 一致だけでは、同一スコープの取り直しが逆順に返ると古い人数で上書きされ、A→B→A でも
 *   古い A の応答が新しい A を上書きする。403 で閉じた詳細を、それより前の要求の遅延 200 が
 *   再表示することも防ぐ（連番は useRoleAccess・useOrgDetail と同じ作法）。
 * - AC-11: 取得失敗が 403（権限喪失）のときは team を null にして保護された詳細表示を閉じる。
 */
let fetchTeamSeq = 0
/**
 * 保存・409 の後の編集禁止の状態を、タブの往復で作り直される設定欄ではなくシェルが持つ（CMP-261010-1127 検分 高①）。
 * 同一スコープでは維持し、最新の取得が ok になったとき（後発の取得の成功も含む）か、スコープが変わったときだけ解除する。
 */
const reloadLock = useDetailReloadLock(() => fetchTeam())
/** 取得の結果を編集禁止の状態へ知らせる（stale は後発に追い越されたので知らせない。後発の成功でも解除される）。 */
function noteFetch(result: TeamFetchResult): TeamFetchResult {
  if (result !== 'stale') reloadLock.noteFetchResult(result)
  return result
}

async function fetchTeam(): Promise<TeamFetchResult> {
  const seq = ++fetchTeamSeq
  const requestedSlug = teamSlug.value
  const isCurrent = () => seq === fetchTeamSeq && teamSlug.value === requestedSlug
  const quiet = team.value !== null
  if (!quiet) loading.value = true
  try {
    const result = await teamApi.getTeam(requestedSlug)
    if (!isCurrent()) return 'stale'
    team.value = result.data
    shellDenied.value = false
    return noteFetch('ok')
  }
  catch (error) {
    if (!isCurrent()) return 'stale'
    // 404 のときは「旧 slug → 新 slug の 301 移動」かもしれないので解決を試みる（村方式・BE #1542）。
    // 解決は非同期（await）のため、待機中に後発の要求が成功している／別スコープへ
    // 移動している可能性がある。解決後は isCurrent() を再確認し、古い 404 由来の
    // 通知・遷移が後発の結果を踏みつけないようにする（検分修繕2・CMP-261004-1942）。
    if ((error as FetchError)?.response?.status === 404) {
      const redirected = await tryRedirectMovedSlug(isCurrent)
      if (!isCurrent()) return 'stale'
      if (redirected) return 'stale'
    }
    // 403/404 は共通の「見つかりません」表示（権限・存在の別を示さない）。トーストは出さない（CMP-261125-1108）。
    // それ以外（5xx・通信失敗）は従来どおり再試行表示とトースト。
    if (isScopeNotFound(error)) {
      team.value = null
      shellDenied.value = true
      return noteFetch('denied')
    }
    handleApiError(error, 'チーム詳細取得')
    return noteFetch('failed')
  }
  finally {
    // 後発の要求が無いときだけ解く（後発がある場合はその要求の完了で解く）
    if (seq === fetchTeamSeq) loading.value = false
  }
}

/**
 * 現 slug が旧 slug（MOVED）なら新 slug の同一パスへ 301 遷移する。
 * 遷移した場合は true を返す（呼び出し元はそれ以上のエラー表示を行わない）。
 *
 * `isCurrent` が渡された場合、解決待ち（await）の間に後発の要求が成功済み／
 * 別スコープへ移動済みなら、古い 404 由来の遷移を行わない（検分修繕2・CMP-261004-1942）。
 */
async function tryRedirectMovedSlug(isCurrent?: () => boolean): Promise<boolean> {
  const { resolveSlug } = useSlugRedirect()
  const target = await resolveSlugRedirectPath(useRoute().path, resolveSlug)
  if (!target) return false
  if (isCurrent && !isCurrent()) return false
  await navigateTo(
    { path: target, query: useRoute().query, hash: useRoute().hash },
    { redirectCode: 301, replace: true },
  )
  return true
}

async function leaveTeam() {
  try {
    await teamApi.leaveTeam(teamSlug.value)
    notification.success(t('teamShell.action.left'))
    navigateTo('/dashboard')
  }
  catch (error) {
    handleApiError(error, 'チーム退出')
  }
  finally {
    showLeaveConfirm.value = false
  }
}

/** 状態同期用の再取得（follow/leave 後など）。 */
async function refresh() {
  await Promise.all([fetchTeam(), loadPermissions()])
  await fetchFollowStatus()
  await fetchJoinRequestStatus()
}

/**
 * 詳細だけを取り直し、結果（ok/denied/failed/stale）を返す（CMP-261010-1127 AC-27）。
 * 設定の保存後・409 の後に、結果で「表示の更新に失敗」を出して編集を止めるために使う（refresh は結果を捨てる）。
 */
function reloadDetail(): Promise<TeamFetchResult> {
  return fetchTeam()
}

// =============================================================================
// アクティブタブ導出（ルート末尾セグメント → タブ key）
// =============================================================================
/** ルート末尾セグメント（kebab）→ タブ key。未知（slug 自身・schedule 等）は dashboard。 */
const SEGMENT_TO_TAB: Record<string, string> = {
  info: 'info',
  members: 'members',
  'member-profiles': 'members',
  affiliations: 'affiliations',
  'permission-groups': 'permission-groups',
  invites: 'invites',
  supporters: 'supporters',
  'join-requests': 'join-requests',
  modules: 'modules',
  reservations: 'reservations',
  nav: 'nav',
}

/**
 * 永続シェル（ヘッダ＋タブ）で包む対象セグメント。
 *
 * `pages/teams/[slug].vue` は teams/[slug] 配下の全ページ（schedule / chat / budget …
 * 約 100 ページ・多くは layout:'team' の独立ページ）の親ルート record になる。
 * そのため無条件にシェルを描画すると、全ページにチームヘッダ＋タブが被さり大規模退行する。
 *
 * シェル化対象は以下の 2 系統に限定する:
 *  1. 8 タブのルート（info / members / invites / supporters / modules / reservations / nav
 *     ＋ダッシュボード=slug 自身）
 *  2. ダッシュボードのウィジェット遷移先（ScopeDashboard.vue の team向け scopeLinks が正本）。
 *     schedule / todos / timeline / bulletin / blog / chat / member-profiles / activities /
 *     gallery / circulation / surveys / member-info / tournaments / match-analytics / projects
 *
 * これ以外の子ルート（settings 配下 / admin console / 深いネスト等）は bare <NuxtPage/> の
 * ままにして各ページの layout:'team' の見た目を変えない。
 */
const SHELL_SEGMENTS = new Set([
  'corkboards',
  // --- 8 タブ ---
  'info',
  'members',
  'invites',
  'supporters',
  'join-requests',
  'modules',
  'affiliations',
  'permission-groups',
  'reservations',
  'nav',
  'guide',
  // --- ウィジェット遷移先（ScopeDashboard.vue scopeLinks 正本・15 セグメント） ---
  'schedule',
  'todos',
  'timeline',
  'bulletin',
  'blog',
  'chat',
  'member-profiles',
  'activities',
  'gallery',
  'circulation',
  'surveys',
  'member-info',
  'tournaments',
  'match-analytics',
  'projects',
])

/**
 * パス全体のセグメント配列（先頭 '' は除去済み。例 ['teams', '{slug}', 'schedule', '123']）。
 */
const pathSegments = computed<string[]>(() =>
  route.path.replace(/\/+$/, '').split('/').filter(Boolean),
)

/**
 * SHELL_SEGMENTS に一致する最初のセグメント（無ければ null）。
 *
 * # slug 衝突・深ネストの根治
 *  照合対象は index 2 以降（= 'teams' と '{slug}' を除いた残り）に限定する。
 *  こうしないと slug 自身がタブ名（info/members/schedule 等）と一致した場合に
 *  slug セグメントがヒットして activeTab が誤る。slice(2) で slug を照合から外す。
 */
const matchedShellSegment = computed<string | null>(() => {
  // 管理コンソールは独立ページ。末尾に予約などのタブ名があってもshellで包まない。
  if (pathSegments.value[2] === 'admin') return null
  for (const seg of pathSegments.value.slice(2)) {
    if (SHELL_SEGMENTS.has(seg)) return seg
  }
  return null
})

/** ちょうど `/teams/{slug}`（タブ未指定・ダッシュボード）か。 */
const isDashboardRoute = computed<boolean>(() =>
  pathSegments.value.length === 2 && pathSegments.value[1] === teamSlug.value,
)

const isShellRoute = computed<boolean>(() =>
  isDashboardRoute.value || matchedShellSegment.value !== null,
)

const activeTab = computed<string>(() => {
  const seg = matchedShellSegment.value
  if (!seg) return 'dashboard'
  // SEGMENT_TO_TAB 未登録のウィジェット遷移先（schedule 等）は dashboard をハイライト（AC-2）。
  return SEGMENT_TO_TAB[seg] ?? 'dashboard'
})

// =============================================================================
// シェルデータのロード（シェル対象ルートに居るときだけ）
// =============================================================================
/** シェル描画に必要なデータを一括ロード（重複ロード防止に teamLoaded で番人）。 */
const teamLoaded = ref(false)
// 15 秒 watchdog: team / 権限が settle しない場合にスピナーの下へ「時間がかかっています」＋再試行を
// 追加表示する（読み込み自体は継続）。無限スピナーで固着させないための番人。
const shellSlowLoading = ref(false)
const SHELL_WATCHDOG_MS = 15_000
let shellWatchdogTimer: ReturnType<typeof setTimeout> | null = null
let shellLoadSeq = 0
let shellDisposed = false

onScopeDispose(() => {
  shellDisposed = true
  ++shellLoadSeq
  ++fetchTeamSeq
  ++revalidateSeq
  clearShellWatchdog()
})

function clearShellWatchdog() {
  if (shellWatchdogTimer !== null) {
    clearTimeout(shellWatchdogTimer)
    shellWatchdogTimer = null
  }
}

async function loadShellData() {
  if (shellDisposed || teamLoaded.value) return
  const seq = ++shellLoadSeq
  const requestedSlug = teamSlug.value
  const isCurrent = () => !shellDisposed && seq === shellLoadSeq && requestedSlug === teamSlug.value
  teamLoaded.value = true
  shellSlowLoading.value = false
  clearShellWatchdog()
  shellWatchdogTimer = setTimeout(() => {
    if (isCurrent() && (loading.value || roleLoading.value)) shellSlowLoading.value = true
  }, SHELL_WATCHDOG_MS)
  try {
    await Promise.all([fetchTeam(), loadPermissions()])
    // 詳細が 403/404（非所属・権限なし・不存在）なら本文は ScopeNotFound で、補助取得の結果は使わない
    // （組織シェルと同じ。拒否された相手の補助 API を叩いてトースト・エラー報告を出さない）
    if (!isCurrent() || shellDenied.value) return
    await fetchFollowStatus()
    if (!isCurrent()) return
    await fetchJoinRequestStatus()
    if (!isCurrent()) return
    // ウィジェット可視性設定とモジュール有効フラグを並列取得。
    // 非メンバー・サポーターは 403/401 が想定内（装飾的な visible:false のみ失われ、ロールゲートは
    // defaultMinRole で生存）なので静かにフォールバック。それ以外の実エラーはログで表面化する。
    fetchWidgetVisibility().catch((e) => {
      const status = (e as { statusCode?: number; response?: { status?: number }; status?: number })
        ?.statusCode ?? (e as { response?: { status?: number } })?.response?.status
        ?? (e as { status?: number })?.status
      if (status !== 403 && status !== 401) {
        console.warn('[shell] ウィジェット可視性の取得に失敗（既定表示にフォールバック）', e)
      }
    })
    fetchModuleAvailability()
  }
  finally {
    // 古い初回の終了で、後発の再試行が設置したwatchdogを消さない。
    if (seq === shellLoadSeq) {
      shellSlowLoading.value = false
      clearShellWatchdog()
    }
  }
}

/**
 * シェルデータ取得の再試行（team=null のエラー面 / watchdog から呼ぶ）。
 * teamLoaded を戻して番人を解除してから再ロードする。
 */
function retryShellData(): Promise<void> {
  shellDenied.value = false
  teamLoaded.value = false
  team.value = null
  return loadShellData()
}

const shellHeader = ref<{ focusHeading: () => void } | null>(null)

/**
 * サポーターの承認後: シェルを読み直す。入口部品は取り外されるので、
 * 描いた後にヘッダの見出しへフォーカスを引き継ぐ（CMP-261010-1128。利用者が移した先は奪わない）。
 */
async function reloadShellAfterApproval() {
  const slug = teamSlug.value
  await retryShellData()
  await nextTick()
  if (teamSlug.value === slug && isFocusLost()) shellHeader.value?.focusHeading?.()
}

onBeforeUnmount(() => {
  // 無条件の reset にしない。スコープ切替・ブラウザバックでは新しいシェルと子ページの setup が
  // 本インスタンスの破棄より先に走るため、reset すると新しい子ページの 403 を捨ててしまう（AC-8）
  releaseChildNotFound()
})

// シェル対象ルート（8 タブ）に居るときだけデータをロードする。
// 非シェルルート（schedule / chat 等 約 100 ページ）ではロードしない＝従来と同じ挙動。
onMounted(() => {
  if (isShellRoute.value) void loadShellData()
})

// 非シェル → シェルへの client 遷移（例: schedule から dashboard タブへ）で初回ロードする。
watch(isShellRoute, (shell) => {
  if (shell) void loadShellData()
})

// ルート（タブ・子ページ・slug・クエリ）が変わったら子ページ由来の「見つかりません」を解除する。
// 子の setup/取得は親の再描画後に走るため、遷移先で再び 403/404 なら改めて立つ。
// クエリ変更・ブラウザバックも含めて fullPath で見る。同期 flush にして、遷移先の子ページの setup
// （世代の捕捉）より必ず先に世代を進める。
// - パスが変わった: 別ページ・別スコープ。世代を進めて下ろす（古い画面の遅延 403 を捨てる）
// - クエリだけ変わった: 同一ページ（子は再マウントされず取り直す）。世代は進めず下ろすだけにし、
//   取り直しの 403 を現世代のまま立てられるようにする（同一ページ・同一スコープなので誤置換にならない）
let lastNotFoundPath = route.path
watch(() => route.fullPath, () => {
  if (route.path !== lastNotFoundPath) {
    lastNotFoundPath = route.path
    resetChildNotFound()
  }
  else {
    clearChildNotFound()
  }
}, { flush: 'sync' })

// 永続シェルを維持したまま別チームへ遷移した場合（同一親ルート record）に再取得する。
// useRoleAccess / useDashboardWidgetVisibility は内部で teamSlug を watch して再取得するが、
// team 本体・follow・予約フラグは本ページ側で明示的に再ロードする必要がある。
watch(teamSlug, () => {
  reloadLock.reset()
  shellDenied.value = false
  teamLoaded.value = false
  team.value = null
  ++revalidateSeq
  revalidating.value = false
  // followStatus の初期化は useScopeFollowWiring が slug 変更時に同期的に行う。
  joinRequestStatus.value = 'UNKNOWN'
  reservationEnabled.value = false
  memberIntroductionEnabled.value = false
  if (isShellRoute.value) void loadShellData()
})

/**
 * 同一チームのシェル内遷移でチーム詳細を再判定する（AC-0159-98）。
 * teamLoaded=true のまま古いタブから遷移しても、非公開化などで権限を失っていれば 403 になり「見つかりません」表示へ切り替わる。
 * 再判定が終わるまで <NuxtPage/> は描かない。別 slug への遷移は上の teamSlug watch が担当（二重取得しない）。
 */
watch(() => route.path, async (next, prev) => {
  if (!teamLoaded.value || !isShellRoute.value) return
  const slugOf = (p: string) => p.split('/').filter(Boolean)[1]
  if (slugOf(next) !== slugOf(prev)) return
  const mySeq = ++revalidateSeq
  revalidating.value = true
  const result = await fetchTeam()
  // 後発の再判定があれば、そちらだけがゲートを解除できる（連続遷移で未確定のまま子を描かない）
  if (mySeq !== revalidateSeq) return
  // 再判定の通信失敗（5xx 等）は、閲覧可否を確認できていないので古い team で本文を出さず、再試行表示へ倒す
  if (result === 'failed') team.value = null
  revalidating.value = false
})

/**
 * チームの加盟操作者か（F01.2.1 8-D）。ADMIN 割当（scopeAdmin。SYSTEM_ADMIN 単独は不可）か、
 * MANAGE_ORG_AFFILIATION を付与された者で、管理者レンズ ON のとき。
 */
const canManageOrgAffiliation = computed(() => resolveCanManageOrgAffiliation({
  adminLens: adminLens.value,
  isScopeAdmin: isScopeAdmin.value,
  permissions: permissions.value,
}))

/** 権限グループの操作・メンバー一覧の割当を出してよいか（チーム ADMIN 割当・管理者レンズ ON。SYSTEM_ADMIN のみは不可）。 */
const canManagePermissionGroups = computed(() => resolveCanManagePermissionGroups({
  adminLens: adminLens.value,
  isScopeAdmin: isScopeAdmin.value,
}))

/** 権限グループの画面（一覧）を出してよいか（CMP-261211-1354。ADMIN・DEPUTY_ADMIN。副管理者は読み取り専用）。 */
const canViewPermissionGroups = computed(() => resolveCanViewPermissionGroups({
  adminLens: adminLens.value,
  isScopeAdminOrDeputy: canManageScope.value,
}))

/**
 * 管理者レンズ OFF、または管理権限が無い状態で管理ルート（招待/サポーター/参加申請/機能設定）に居る場合は
 * ダッシュボード（/teams/{slug}）へ戻す（旧 index.vue の activeTab リセット相当）。
 * フルロードの URL 直打ちでも効くよう、シェルと権限の読み込み完了（ready）になった時点で一度判定し、
 * 以後はレンズ・権限・タブの変化で再判定する（CMP-260910-1056）。ready 前は判定しない
 * （roleName 未確定で isAdminOrDeputy=false に見えるため、正当な管理者を追い返さない）。
 */
useAdminSegmentGuard({
  tab: () => activeTab.value,
  ready: () => teamLoaded.value && roleResolved.value && !roleLoading.value,
  adminLens: () => adminLens.value,
  isAdmin: () => isAdmin.value,
  isAdminOrDeputy: () => isAdminOrDeputy.value,
  canManageScope: () => canManageScope.value,
  // ルートミドルウェアが拒否済み（ScopeNotFound 表示中）なら差し戻さず表示を保つ（レンズ OFF は従来どおり差し戻す）
  routeDenied: () => isRouteDenied(route.path),
  policy: TEAM_ADMIN_SEGMENT_POLICY,
  // 差し戻し元の管理ルートを履歴に残さない（戻るで再び差し戻されるループを作らない）
  leave: () => void navigateTo(`/teams/${teamSlug.value}`, { replace: true }),
})

/**
 * 「所属組織」「権限グループ」タブ（F01.2.1 8-D）の滞在ガード。
 * 権限の取得が終わってから、レンズ OFF・権限なし・権限剥奪（AC-P05）のときダッシュボードへ戻す。
 * 取得前は戻さない（管理者を取得前に誤って追い返さない）。権限が無いまま子ページが管理 API を呼ばないよう、
 * 子ページ側も canManage* が false の間は描画しない。
 */
watch(
  [adminLens, canManageOrgAffiliation, canViewPermissionGroups, roleLoading, teamLoaded, () => route.path],
  () => {
    if (shouldLeaveGuardedTeamTab({
      tab: activeTab.value,
      ready: teamLoaded.value && !roleLoading.value,
      canAffiliate: canManageOrgAffiliation.value,
      canGroups: canViewPermissionGroups.value,
    })) {
      navigateTo(`/teams/${teamSlug.value}`)
    }
  },
)

// =============================================================================
// タブ定義（権限出し分けは visible に移植）
// =============================================================================
/**
 * 機能の表示設定（feature-display-policies）は、シェルの判定（チーム詳細の取得）が終わって閲覧できると決まってから取得する
 * （CMP-261124-0159 PR-E2EFIX・AC-0159-98: 拒否のとき子の API は 0 本）。判定前・拒否（team=null）の間は実ロールを渡さない
 * （渡すと SUPPORTER 等の実ロールだけで取得が走り、拒否されるチームに要求を撃つ）。
 */
const featureVisibility = useScopeFeatureVisibility(
  'team',
  teamSlug,
  () => (team.value !== null ? roleName.value : null),
  () => !adminLens.value,
)

/**
 * member_intro が有効な場合だけ紹介導線を出す（運営ロールの管理者レンズでモジュール状態を問わない分岐は戦役 Z-A PR5 で撤去）。
 */
const canViewMemberProfiles = computed(() =>
  featureVisibility.isVisible('member-profiles')
  && memberIntroductionEnabled.value,
)
const canViewMembers = computed(() => featureVisibility.isVisible('members'))

/**
 * 子ページ（NuxtPage）を描かずに、シェルが最終的な表示を出しているか（テンプレートの分岐と同じ条件）。
 * 非シェルルートは子の拒否（ScopeNotFound）のとき。シェルルートは読み込みを終えて、詳細の拒否・取得失敗（team=null）
 * または子の拒否のとき。このとき遷移の読み込み表示をシェルが終える（CMP-261124-0159 PR-E2EFIX）。
 */
const childPageSkipped = computed(() => {
  if (!isShellRoute.value) return childNotFound.value
  // シェルの読み込みを始める前（setup 直後）と読み込み中は、まだ判定していない
  if (!teamLoaded.value || loading.value || roleLoading.value) return false
  return team.value === null || childNotFound.value
})
useSettleNavigationWithoutChildPage(() => childPageSkipped.value)
const memberTabs = computed<ScopeTab[]>(() => {
  const base = `/teams/${teamSlug.value}`
  return [
    {
      key: 'members',
      to: `${base}/members`,
      icon: 'pi pi-users',
      labelKey: 'teamShell.tab.members',
      visible: canViewMembers.value,
    },
    {
      key: 'member-profiles',
      to: `${base}/member-profiles`,
      icon: 'pi pi-id-card',
      labelKey: 'teamSidebar.item.member_profiles',
      visible: canViewMemberProfiles.value,
    },
  ]
})
const hasMemberTab = computed(() => memberTabs.value.some(tab => tab.visible !== false))
const memberTabActive = computed(() =>
  matchedShellSegment.value === 'member-profiles' ? 'member-profiles' : 'members',
)

const { filterAvailable } = useRouteAvailability()
const tabs = computed<ScopeTab[]>(() => {
  const base = `/teams/${teamSlug.value}`
  // 範囲外（閉鎖中の supporters・reservations など）への導線は共通部品で絞る（陣 A4-2・CMP-261201-2347）。
  // ScopePageShell も同じ判定で絞るが、タブ表の側でも通して静的番人（scope_in_closed_links.py）の型にそろえる。
  return filterAvailable([
    {
      key: 'dashboard',
      to: base,
      icon: 'pi pi-th-large',
      labelKey: 'teamShell.tab.dashboard',
    },
    {
      key: 'info',
      to: `${base}/info`,
      icon: 'pi pi-info-circle',
      labelKey: 'teamShell.tab.info',
      visible: featureVisibility.isVisible('info'),
    },
    {
      key: 'members',
      to: memberTabs.value.find(tab => tab.visible !== false)?.to ?? `${base}/members`,
      icon: 'pi pi-users',
      labelKey: 'teamShell.tab.members',
      visible: hasMemberTab.value,
    },
    {
      key: 'invites',
      to: `${base}/invites`,
      icon: 'pi pi-envelope',
      labelKey: 'teamShell.tab.invites',
      visible: isAdminOrDeputy.value && adminLens.value,
    },
    {
      key: 'supporters',
      to: `${base}/supporters`,
      icon: 'pi pi-heart',
      labelKey: 'teamShell.tab.supporters',
      // CMP-261010-1127 C1'': supporterEnabled は条件にしない（OFF でも既存の PENDING・サポーターを管理できる）。
      // 開放中（filterAvailable）・設定権限（ADMIN/DEPUTY_ADMIN。SYSTEM_ADMIN 単独は不可）・管理者レンズのとき。
      visible: canManageScope.value && adminLens.value,
    },
    {
      key: 'join-requests',
      to: `${base}/join-requests`,
      icon: 'pi pi-user-plus',
      labelKey: 'teamShell.tab.joinRequests',
      visible: isAdminOrDeputy.value && adminLens.value,
    },
    {
      key: 'modules',
      to: `${base}/modules`,
      icon: 'pi pi-sliders-h',
      labelKey: 'teamShell.tab.modules',
      visible: isAdmin.value && adminLens.value,
    },
    {
      key: 'affiliations',
      to: `${base}/affiliations`,
      icon: 'pi pi-sitemap',
      labelKey: 'teamShell.tab.affiliations',
      visible: canManageOrgAffiliation.value,
    },
    {
      key: 'permission-groups',
      to: `${base}/permission-groups`,
      icon: 'pi pi-shield',
      labelKey: 'teamShell.tab.permissionGroups',
      visible: canViewPermissionGroups.value,
    },
    {
      key: 'reservations',
      to: `${base}/reservations`,
      icon: 'pi pi-calendar-clock',
      labelKey: 'reservation.tab.team_page',
      visible: (!!roleName.value && reservationEnabled.value) && featureVisibility.isVisible('reservations'),
    },
    {
      key: 'nav',
      to: `${base}/nav`,
      icon: 'pi pi-compass',
      labelKey: 'nav.tab',
      visible: (!!roleName.value) && featureVisibility.isVisible('nav'),
    },
  ], tab => tab.to)
})

// =============================================================================
// 子タブへ provide（TeamDetailInfo の双方向 emit 用ミューテータも含む）
// =============================================================================
/**
 * 親 team ref を子から部分更新するミューテータ群。
 * TeamPageHeader の icon/banner 更新・TeamDetailInfo の mapEmbed/regionCodes 更新を
 * ここへ集約し、子タブ（info.vue）とヘッダの双方から同じ関数を使う。
 */
const teamMutators = {
  updateTeamIcon: (url: string | null) => { if (team.value?.metadata) team.value.metadata.iconUrl = url },
  updateTeamBanner: (url: string | null) => { if (team.value?.metadata) team.value.metadata.bannerUrl = url },
  updateTeamMapEmbed: (url: string | null) => { if (team.value?.metadata) team.value.metadata.mapEmbedUrl = url },
  updateTeamRegionCodes: (pc: string | null, cc: string | null) => {
    if (team.value?.location) {
      team.value.location.prefectureCode = pc
      team.value.location.cityCode = cc
    }
  },
  updateTeamTimezone: (timezone: string) => {
    if (team.value) team.value.timezone = timezone
  },
  replaceTeam: (next: TeamResponse) => { team.value = next },
}

provideTeamShellContext({
  team: computed(() => team.value),
  displayName,
  roleName,
  roleResolved,
  roleLoadFailed,
  isAdmin,
  isAdminOrDeputy,
  canManageScope,
  canManageOrgAffiliation,
  canViewPermissionGroups,
  canManagePermissionGroups,
  canGrantAdminOnlyPermissions,
  permissionsLoading: computed(() => roleLoading.value),
  effectiveViewerRole,
  adminLens,
  widgetVisibilitySettings,
  reservationEnabled,
  templateLabel,
  visibilityLabel,
  refresh,
  reloadDetail,
  reloadLock,
  mutators: teamMutators,
})

// 認証済みTODO一覧の初回だけ、親の描画・mounted補助取得より先に閲覧ゲートを開始する。
// 認証/同意待ち/ルート拒否の判定は省かず、SSRと他ページは従来のmountedを維持する。
if (isClientRuntime() && pathSegments.value.length === 3 && pathSegments.value[2] === 'todos') {
  const auth = useAuthStore()
  if (auth.isAuthenticated && !auth.isPendingParentalConsent && !isRouteDenied(route.path)) {
    void loadShellData()
  }
}
</script>

<template>
  <div>
    <!--
      非シェルルート（schedule / chat / budget 等 約 100 ページ）は永続シェルで包まず
      bare <NuxtPage/> を描画する。各ページの layout:'team' の見た目を一切変えない。
      （pageTransition out-in 対応でルートは単一 <div>。）
    -->
    <ScopeNotFound v-if="!isShellRoute && childNotFound" />
    <NuxtPage v-else-if="!isShellRoute" />

    <!-- シェル対象ルート（8 タブ）: 永続シェルで包む -->
    <template v-else>
      <!-- サポーター登録後の権限の取り直しは裏で行い、本文を読み込み表示へ戻さない（開いているタブのページは残る。CMP-261226-0029 A-13） -->
      <div v-if="loading || (roleLoading && !followPermissionReloading)">
        <div class="flex justify-center px-6 py-12">
          <LoadingBounce />
        </div>
        <!-- 15s watchdog: settle しない場合のみ表示（正常時は描画に一切影響しない） -->
        <div v-if="shellSlowLoading" class="flex flex-col items-center gap-3 pb-8 text-center">
          <p class="text-sm text-surface-500">{{ t('common.scopeShell.slow_loading') }}</p>
          <Button
            :label="t('common.scopeShell.retry')"
            icon="pi pi-refresh"
            size="small"
            outlined
            @click="retryShellData"
          />
        </div>
      </div>

      <ScopePageShell
        v-else-if="team"
        :tabs="tabs"
        :active-tab="activeTab"
        :member-tabs="activeTab === 'members' ? memberTabs : []"
        :member-tab-active="memberTabActive"
        member-navigation-label-key="teamShell.tab.members"
        :sidebar="TeamSidebar"
        :sidebar-props="{ teamId: teamSlug, roleName, teamTemplate: team?.location?.template, teamNumericId: team?.numericId, memberLensActive: !adminLens && isAdminOrDeputy }"
        :show-sidebar="showSidebar"
        :show-lens="isAdminOrDeputy"
        :lens="adminLens"
        @update:lens="adminLens = $event"
      >
        <template #header>
          <TeamPageHeader
            ref="shellHeader"
            :team="team"
            :display-name="displayName"
            :role-name="roleName"
            :is-admin="isAdmin"
            :is-admin-or-deputy="isAdminOrDeputy"
            :can-post-blog="canPostBlog"
            :can-create-listing="canCreateListing"
            :follow-status="followStatus"
            :follow-loading="followLoading"
            :follow-permission-sync-error="followPermissionSyncError"
            :join-request-status="joinRequestStatus"
            :join-request-loading="joinRequestLoading"
            :join-request-withdraw-loading="joinRequestWithdrawLoading"
            :template-label="templateLabel"
            @back="navigateTo('/dashboard')"
            @apply-supporter="applySupporter"
            @cancel-supporter="cancelSupporter"
            @retry-follow-status="retryFollowStatus"
            @retry-follow-permission-sync="retryFollowPermissionSync"
            @apply-join-request="applyJoinRequest"
            @retry-join-request-status="fetchJoinRequestStatus"
            @withdraw-join-request="withdrawJoinRequest"
            @show-cancel-confirm="showCancelSupporterConfirm = true"
            @show-leave-confirm="showLeaveConfirm = true"
            @icon-updated="teamMutators.updateTeamIcon"
            @banner-updated="teamMutators.updateTeamBanner"
          />
        </template>

        <!-- メニューの判定に使う権限の取得失敗。「つながり」タブと、登録・解除直後のヘッダー（followPermissionSyncError）は同じ失敗を自分で出すので重ねない -->
        <template #notice>
          <ScopeMenuLoadError v-if="activeTab !== 'nav' && !followPermissionSyncError" :failed="roleLoadFailed" :error="roleLoadError" @retry="retryShellData" />
        </template>

        <!-- タブ本体（子）— 永続シェル下で差し替え -->
        <!-- 子ページの 403/404 は ScopeNotFound だけを出す（機能可視性のエラー表示と二重に出さない） -->
        <ScopeNotFound v-if="childNotFound" />
        <template v-else>
          <DashboardErrorState v-if="featureVisibility.error.value" :error="featureVisibility.error.value" @retry="featureVisibility.refresh(true)" />
          <!-- 再判定（AC-0159-98）が終わるまで子ページを描かない -->
          <div v-if="revalidating" class="flex justify-center px-6 py-12">
            <LoadingBounce />
          </div>
          <NuxtPage v-else />
        </template>
      </ScopePageShell>

      <!--
        詳細の 403/404（非所属・権限なし・不存在）: サポーターの入口カード・取消カード・「見つかりません」を
        部品が出し分ける（CMP-261010-1128）。承認されたらシェルの読み込みをやり直す。
      -->
      <ScopeDeniedEntry
        v-else-if="shellDenied"
        scope-type="TEAM"
        :slug="teamSlug"
        @approved="reloadShellAfterApproval"
      />

      <ScopeNotFound v-else-if="showScopeNotFound" />

      <!--
        取得失敗フォールバック（loading 完了かつ team=null: 5xx・通信失敗等）。
        村金型 villages/[id].vue に倣い、白画面ではなくエラー文言＋戻り導線を出す。
      -->
      <div v-else class="mx-auto max-w-2xl p-6 text-center">
        <i class="pi pi-exclamation-triangle text-4xl text-surface-400" aria-hidden="true" />
        <p class="mt-4 text-lg font-medium text-surface-700 dark:text-surface-200">
          {{ t('common.scopeShell.load_error_title') }}
        </p>
        <p class="mt-1 text-sm text-surface-500">
          {{ t('common.scopeShell.load_error_body') }}
        </p>
        <div class="mt-4 flex flex-col items-center gap-3">
          <Button
            :label="t('common.scopeShell.retry')"
            icon="pi pi-refresh"
            class="min-h-11 min-w-11"
            @click="retryShellData"
          />
          <NuxtLink to="/dashboard" class="inline-flex min-h-11 items-center text-primary-600 hover:underline">
            <i class="pi pi-arrow-left mr-1" />
            {{ t('common.scopeShell.back_to_dashboard') }}
          </NuxtLink>
        </div>
      </div>

      <!-- サポーター解除 / チーム退出の確認ダイアログ（親集約） -->
      <Dialog
        v-model:visible="showCancelSupporterConfirm"
        :header="t('common.scopeShell.supporter_cancel_confirm_title')"
        :style="{ width: '400px' }"
        modal
      >
        <p>{{ t('common.scopeShell.supporter_cancel_confirm_body', { name: displayName }) }}</p>
        <template #footer>
          <Button :label="t('button.cancel')" text @click="showCancelSupporterConfirm = false" />
          <Button
            :label="t('common.scopeShell.supporter_cancel_action')"
            severity="danger"
            :loading="followLoading"
            @click="cancelSupporter"
          />
        </template>
      </Dialog>

      <Dialog
        v-model:visible="showLeaveConfirm"
        :header="t('teamShell.action.leave_confirm_title')"
        :style="{ width: '400px' }"
        modal
      >
        <p>{{ t('teamShell.action.leave_confirm_body') }}</p>
        <template #footer>
          <Button :label="t('button.cancel')" text @click="showLeaveConfirm = false" />
          <Button :label="t('common.scopeShell.leave_action')" severity="danger" @click="leaveTeam" />
        </template>
      </Dialog>
    </template>
    <MemberPermissionSetupDialog
      v-if="isShellRoute && team?.numericId && roleName === 'ADMIN'"
      scope-type="TEAM"
      :scope-id="team.numericId"
      :slug="teamSlug"
      :role-name="roleName"
    />
  </div>
</template>
