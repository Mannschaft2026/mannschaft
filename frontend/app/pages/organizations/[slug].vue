<script setup lang="ts">
/**
 * 組織詳細「永続シェル」親レイアウトルート。
 *
 * # 役割（永続シェル方式 / SPA・チーム pages/teams/[slug].vue を範とする）
 *  Nuxt 3 では `pages/organizations/[slug].vue` を置くと `pages/organizations/[slug]/*.vue`
 *  の親になる。本ファイルは組織詳細の「常駐シェル」として以下を 1 度だけ解決し、
 *  子タブへ provide する:
 *    - 組織データ・所属チーム・階層（祖先/子）・権限グループ（onMounted 取得・slug redirect）
 *    - 権限（useRoleAccess）・ウィジェット可視性（useDashboardWidgetVisibility）
 *    - OrgPageHeader の常駐描画 + follow/leave アクションの親集約
 *    - 管理者レンズ（adminLens）と、管理ルート滞在時のレンズ OFF リダイレクト
 *
 *  共通シェル ScopePageShell.vue（チームと共用）の default slot に <NuxtPage/> を渡し、
 *  タブ本体だけを差し替える。タブ遷移時にヘッダ・タブ・サイドバーは再マウントされない。
 *
 * # 注意
 *  - `key: route => route.fullPath` は付けない（付けると子遷移で親が再マウントし崩壊）。
 *  - pageTransition(out-in) 対応でルート直下は単一 <div>。
 */
import type { ViewerRole } from '~/types/dashboard'
import type { MemberSubtabMinRole } from '~/composables/useOrganizationApi'
import type { ScopeTab } from '~/types/scopeShell'
import OrganizationSidebar from '~/components/OrganizationSidebar.vue'
import { provideOrgShellContext } from '~/composables/useOrgShellContext'
import { ORG_ADMIN_SEGMENT_POLICY, useAdminSegmentGuard } from '~/composables/useAdminSegmentGuard'
import { resolveSlugRedirectPath } from '~/utils/slugRedirect'
import { canViewPermissionGroups as resolveCanViewPermissionGroups } from '~/utils/teamAffiliationAccess'
import { useDetailReloadLock } from '~/utils/detailReloadLock'
import { focusPageHeadingWhenReady, isFocusLost } from '~/utils/focusHandover'

definePageMeta({
  // 親シェルには middleware を付けない。付けると子ルート全体に継承され、
  // 認証不要の公開ページ（例 organizations/[slug]/teams/search=公開店舗検索,
  // recruitment-listings/new 等）まで認証必須化してしまう（F15.4 退行の根治）。
  // 認証は各シェル子ページ（index/info/... やウィジェット遷移先）が個別に持つ。
  layout: 'default',
})

const route = useRoute()
const { t } = useI18n()
const orgSlug = computed(() => String(route.params.slug))

const {
  roleName,
  roleResolved,
  roleLoadFailed,
  roleLoadError,
  loading: roleLoading,
  loadPermissions,
  isAdmin,
  isScopeAdmin,
  canGrantAdminOnlyPermissionsConfirmed: canGrantAdminOnlyPermissions,
  isAdminOrDeputy,
  canManageScope,
  canManageRecruitments,
  can,
} = useRoleAccess('organization', orgSlug)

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
} = useDashboardWidgetVisibility('organization', orgSlug)

const memberIntroductionEnabled = ref(false)
const memberSubtabMinRoles = ref<Record<'member_list' | 'member_profiles', MemberSubtabMinRole> | null>(null)
const memberSubtabsLoading = ref(false)
let memberSubtabRequest = 0

/** サイドバーと同じ member_intro の有効条件を、上部の紹介導線にも適用する。 */
async function fetchMemberIntroductionEnabled() {
  const requestedSlug = orgSlug.value
  try {
    const { getOrganizationModules } = useOrganizationModuleApi()
    const modules = await getOrganizationModules(orgSlug.value)
    if (orgSlug.value !== requestedSlug) return
    memberIntroductionEnabled.value = modules.some(module => module.moduleSlug === 'member_intro' && module.isEnabled)
  }
  catch {
    if (orgSlug.value !== requestedSlug) return
    memberIntroductionEnabled.value = false
  }
}

/** Phase 1 の組織サブタブ個別 minRole を正本として取得する。失敗時は導線を安全側に閉じる。 */
async function fetchMemberSubtabVisibility() {
  const request = ++memberSubtabRequest
  const requestedSlug = orgSlug.value
  memberSubtabsLoading.value = true
  try {
    const response = await organizationApi.getMemberSubtabVisibility(requestedSlug)
    if (request !== memberSubtabRequest || orgSlug.value !== requestedSlug) return
    const settings: Partial<Record<'member_list' | 'member_profiles', MemberSubtabMinRole>> = {}
    for (const subtab of response.data.subtabs ?? []) {
      if ((subtab.subtabKey === 'member_list' || subtab.subtabKey === 'member_profiles') && subtab.minRole) {
        settings[subtab.subtabKey] = subtab.minRole
      }
    }
    memberSubtabMinRoles.value = {
      member_list: settings.member_list ?? 'MEMBER',
      member_profiles: settings.member_profiles ?? 'MEMBER',
    }
  }
  catch {
    if (request !== memberSubtabRequest || orgSlug.value !== requestedSlug) return
    memberSubtabMinRoles.value = null
  }
  finally {
    if (request === memberSubtabRequest) memberSubtabsLoading.value = false
  }
}

const {
  org,
  orgTeams,
  orgTeamsError,
  orgTeamsLoading,
  loading,
  detailDenied,
  joinRequestStatus,
  joinRequestLoading,
  joinRequestWithdrawLoading,
  showLeaveConfirm,
  fetchOrg: fetchOrgRaw,
  fetchOrgTeams,
  fetchJoinRequestStatus,
  applyJoinRequest,
  withdrawJoinRequest,
  leaveOrganization,
} = useOrgDetail(orgSlug)

/**
 * 保存・409 の後の編集禁止の状態を、タブの往復で作り直される設定欄ではなくシェルが持つ（CMP-261010-1127 検分 高①）。
 * 同一スコープでは維持し、最新の取得が ok になったとき（後発の取得の成功も含む）か、スコープが変わったときだけ解除する。
 */
const reloadLock = useDetailReloadLock(() => fetchOrg())

/** 詳細の取得。結果を編集禁止の状態へ知らせる（stale は後発に追い越されたので知らせない）。 */
async function fetchOrg() {
  const result = await fetchOrgRaw()
  if (result !== 'stale') reloadLock.noteFetchResult(result)
  return result
}

// 子ページの主 API が 403/404 だったとき、または組織詳細自体が 403/404 だったとき、
// 本文を共通「見つかりません」に置き換える（CMP-261125-1108。シェルのタブ・戻る導線は残す）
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
const showScopeNotFound = computed(() => childNotFound.value || detailDenied.value)

// フォロー（サポーター）結線（CMP-261001-0835）。ラッパー群は useScopeFollowWiring に集約し、
// 単体テストで検証する（SUPPORTER でも状態取得・解除後の権限再取得・権限のみの再試行）。
const organizationApi = useOrganizationApi()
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
  scopeSlug: orgSlug,
  api: {
    follow: organizationApi.followOrganization,
    unfollow: organizationApi.unfollowOrganization,
    getStatus: organizationApi.getFollowStatus,
  },
  roleAccess: { roleName, roleLoadFailed, loadPermissions },
  refreshDetail: fetchOrg,
  // フォロー（サポーター）は先行リリースの範囲外機能。閉鎖中はフォロー API を呼ばない（陣 A4-2 T5・CMP-261201-2347）。
  extendedScopeOpen: useExtendedScopeOpen(),
})

const {
  ancestors,
  children,
  loading: hierarchyLoading,
  childrenHasNext,
  fetchAncestors,
  fetchChildren,
} = useOrgHierarchy(orgSlug)

// 管理者レンズ（true=管理者ビュー, false=メンバービュー）。管理者は既定で管理者ビュー。
const adminLens = ref(true)

const effectiveViewerRole = computed<ViewerRole>(() =>
  !adminLens.value && isAdminOrDeputy.value ? 'MEMBER' : ((roleName.value as ViewerRole | null) ?? 'PUBLIC'),
)

// GUEST/未所属は OrganizationSidebar が項目を表示しないため、Drawer の起動アイコン自体を出さない。
// SUPPORTER には安否確認だけのメニューを出す（CMP-261226-0029）。
const showSidebar = computed(() => canOpenScopeSidebar(roleName.value))

const displayName = computed(
  () => org.value?.basicInfo?.nickname1 || org.value?.basicInfo?.name || '',
)

/** 下位組織タブを表示するか（子 0 件かつ非 ADMIN なら隠す）。 */
const showChildrenTab = computed(() => isAdmin.value || children.value.length > 0)

/**
 * 組織内チーム検索ページへの導線を表示するか。
 * - 組織が PUBLIC のときは未ログイン者を含め誰でも表示
 * - それ以外は組織メンバー（roleName が付与されている）にのみ表示
 */
const showTeamSearchLink = computed(() => {
  if (!org.value) return false
  if (org.value.visibility?.visibility === 'PUBLIC') return true
  return Boolean(roleName.value)
})

/**
 * 組織取得が 404（org 未取得）のとき、旧 slug → 新 slug の MOVED かを解決し 301 遷移する
 * （村方式・BE #1542）。遷移した場合は true を返す。
 *
 * `isCurrent` が渡された場合、解決待ち（await）の間に後発の要求が成功済み／
 * 別スコープへ移動済みなら、古い 404 由来の遷移を行わない（検分修繕3・CMP-261004-1942）。
 */
async function tryRedirectMovedSlug(isCurrent?: () => boolean): Promise<boolean> {
  const { resolveSlug } = useSlugRedirect()
  const target = await resolveSlugRedirectPath(route.path, resolveSlug)
  if (!target) return false
  if (isCurrent && !isCurrent()) return false
  await navigateTo(
    { path: target, query: route.query, hash: route.hash },
    { redirectCode: 301, replace: true },
  )
  return true
}

/** 状態同期用の再取得（follow/leave 後など）。 */
async function refresh() {
  await Promise.all([fetchOrg(), loadPermissions()])
  await fetchFollowStatus()
  await fetchJoinRequestStatus(roleName)
}

/**
 * 詳細だけを取り直し、結果（ok/denied/failed/stale）を返す（CMP-261010-1127 AC-27）。
 * 設定の保存後・409 の後に、結果で「表示の更新に失敗」を出して編集を止めるために使う（refresh は結果を捨てる）。
 */
function reloadDetail() {
  return fetchOrg()
}

/** 参加申請状態の再取得（ヘッダのエラー表示からの再試行導線）。 */
async function retryJoinRequestStatus() {
  await fetchJoinRequestStatus(roleName)
}

// =============================================================================
// アクティブタブ導出（ルートセグメント → タブ key）
// =============================================================================
/** ルートセグメント → タブ key。未登録（slug 自身・schedule 等）は dashboard。 */
const SEGMENT_TO_TAB: Record<string, string> = {
  info: 'info',
  members: 'members',
  'member-profiles': 'members',
  'member-teams': 'member-teams',
  children: 'children',
  invites: 'invites',
  'permission-groups': 'permission-groups',
  supporters: 'supporters',
  'join-requests': 'join-requests',
  modules: 'modules',
}

/**
 * 永続シェル（ヘッダ＋タブ）で包む対象セグメント。
 *
 * `pages/organizations/[slug].vue` は organizations/[slug] 配下の全ページ（schedule /
 * chat / budget … 多くは layout:'organization' の独立ページ）の親ルート record になる。
 * そのため無条件にシェルを描画すると全ページにヘッダ＋タブが被さり大規模退行する。
 *
 * シェル化対象は以下の 2 系統に限定する（チーム [slug].vue と同型）:
 *  1. 8 タブのルート（info / members / member-teams / children / invites /
 *     permission-groups / supporters / modules ＋ダッシュボード=slug 自身）
 *  2. ダッシュボードのウィジェット遷移先（ScopeDashboard.vue の scopeLinks が正本のうち、
 *     組織に実在する 13 セグメント。member-info / match-analytics は組織に無いため対象外）。
 */
const SHELL_SEGMENTS = new Set([
  'corkboards',
  // --- 8 タブ ---
  'info',
  'members',
  'member-teams',
  'children',
  'invites',
  'permission-groups',
  'supporters',
  'join-requests',
  'modules',
  'guide',
  // --- ウィジェット遷移先（ScopeDashboard.vue scopeLinks 正本・組織に実在する 13 セグメント） ---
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
  'tournaments',
  'projects',
])

/**
 * パス全体のセグメント配列（先頭 '' は除去済み。例 ['organizations', '{slug}', 'schedule', '123']）。
 */
const pathSegments = computed<string[]>(() =>
  route.path.replace(/\/+$/, '').split('/').filter(Boolean),
)

/**
 * SHELL_SEGMENTS に一致する最初のセグメント（無ければ null）。
 *
 * # slug 衝突・深ネストの根治
 *  照合対象は index 2 以降（= 'organizations' と '{slug}' を除いた残り）に限定する。
 *  slug 自身がタブ名（info/members/schedule 等）と一致した場合に slug セグメントが
 *  ヒットして activeTab が誤るのを防ぐ（slice(2) で slug を照合から外す）。
 */
const matchedShellSegment = computed<string | null>(() => {
  for (const seg of pathSegments.value.slice(2)) {
    if (SHELL_SEGMENTS.has(seg)) return seg
  }
  return null
})

/** ちょうど `/organizations/{slug}`（タブ未指定・ダッシュボード）か。 */
const isDashboardRoute = computed<boolean>(() =>
  pathSegments.value.length === 2 && pathSegments.value[1] === orgSlug.value,
)

const isShellRoute = computed<boolean>(() =>
  isDashboardRoute.value || matchedShellSegment.value !== null,
)

const activeTab = computed<string>(() => {
  const seg = matchedShellSegment.value
  if (!seg) return 'dashboard'
  // SEGMENT_TO_TAB 未登録のウィジェット遷移先（schedule 等）は dashboard をハイライト。
  return SEGMENT_TO_TAB[seg] ?? 'dashboard'
})

// =============================================================================
// シェルデータのロード（シェル対象ルートに居るときだけ）
// =============================================================================
/**
 * シェル描画に必要なデータを一括ロード（重複ロード防止に orgLoaded で番人）。
 *
 * 世代ガード: slug 解決（tryRedirectMovedSlug）は await を挟むため、待機中に別組織へ
 * 移動している（orgSlug が変わり watch(orgSlug) が走っている）可能性がある。解決後は
 * isCurrent() を再確認し、古い 404 由来の遷移が後発のロードを踏みつけないようにする
 * （検分修繕3・CMP-261004-1942。teams/[slug].vue と同型）。
 *
 * 要求連番ガード（検分修繕4・CMP-261004-1942）: slug 一致だけでは、A→B→A のように
 * slug が元に戻る遷移を跨ぐと、古い呼び出し（A の 404 解決待ち）が「後発の呼び出し
 * （2回目の A の loadShellData）」を踏みつけてしまう（slug 一致だが呼び出しは別世代）。
 * fetchOrg・fetchTeam 等の内部 seq と同じ作法で loadShellData 自身にも呼び出し連番を持たせ、
 * isCurrent を「この呼び出しが最新の loadShellData 呼び出しである」かつ「slug 一致」とする。
 */
const orgLoaded = ref(false)
let loadShellDataSeq = 0
async function loadShellData() {
  if (orgLoaded.value) return
  orgLoaded.value = true
  const seq = ++loadShellDataSeq
  const requestedSlug = orgSlug.value
  const isCurrent = () => seq === loadShellDataSeq && orgSlug.value === requestedSlug
  await Promise.all([fetchOrg(), loadPermissions()])
  if (!isCurrent()) return
  // 組織が取得できなかった（404 等）場合は MOVED slug の可能性を解決し 301 遷移を試みる。
  if (!org.value) {
    const redirected = await tryRedirectMovedSlug(isCurrent)
    if (!isCurrent()) return
    if (redirected) return
  }
  // 詳細が 403/404（非所属・権限なし・不存在）なら本文は ScopeNotFound で、補助取得の結果は使わない。
  // 呼ぶと 403 が handleApiError に流れ、トーストとエラー報告が出る（実機 NG・AC-5）ので呼ばない
  if (detailDenied.value) return
  await Promise.all([
    fetchOrgTeams(),
    fetchFollowStatus(),
    fetchJoinRequestStatus(roleName),
    fetchAncestors(),
    fetchChildren(true),
  ])
  // ウィジェット可視性設定を取得。非メンバー・サポーターは 403/401 が想定内（装飾的な
  // visible:false のみ失われ、ロールゲートは defaultMinRole で生存）なので静かにフォールバック。
  // それ以外の実エラーは既定表示に落ちる旨をログで表面化する（症状を隠さない）。
  fetchWidgetVisibility().catch((e) => {
    const status = (e as { statusCode?: number; response?: { status?: number }; status?: number })
      ?.statusCode ?? (e as { response?: { status?: number } })?.response?.status
      ?? (e as { status?: number })?.status
    if (status !== 403 && status !== 401) {
      console.warn('[shell] ウィジェット可視性の取得に失敗（既定表示にフォールバック）', e)
    }
  })
    void fetchMemberIntroductionEnabled()
    await fetchMemberSubtabVisibility()
}

/**
 * サポーターの承認後（非シェル）: 子の拒否を下ろし、対象ルートの閲覧資格を判定し直す（CMP-261010-1128 AC-1128-33）。
 * ミドルウェア（org-role-guard 等）の拒否は reset では消えないので、同じルートへ強制遷移して判定させる
 * （無条件には解除しない）。資格が無ければ拒否のまま、入口判定の部品が詳細を取り直して「見つかりません」になる。
 */
async function reevaluateChildAfterApproval() {
  const handover = cancelChildFocusHandover()
  resetChildNotFound()
  if (isRouteDenied(route.path)) {
    await navigateTo({ path: route.path, query: route.query, hash: route.hash, force: true }, { replace: true })
  }
  await nextTick()
  // 拒否が続くなら入口部品が残る（フォーカスはその部品が扱う）。子ページが出たら本文の見出しへ引き継ぐ
  if (handover !== childFocusHandoverSeq || childNotFound.value) return
  stopChildFocusHandover = focusPageHeadingWhenReady()
}

let childFocusHandoverSeq = 0
let stopChildFocusHandover: (() => void) | undefined
/** 子ページへのフォーカスの引き継ぎをやめる（次の承認・遷移・破棄）。戻り値は新しい世代。 */
function cancelChildFocusHandover(): number {
  stopChildFocusHandover?.()
  stopChildFocusHandover = undefined
  return ++childFocusHandoverSeq
}

/** シェルの読み込みを最初からやり直す（サポーターの承認後・権限の取得失敗の再試行）。 */
function retryShellData(): Promise<void> {
  detailDenied.value = false
  orgLoaded.value = false
  org.value = null
  return loadShellData()
}

const shellHeader = ref<{ focusHeading: () => void } | null>(null)

/**
 * サポーターの承認後: 拒否で読み込みを打ち切ったシェルを最初からやり直す（CMP-261010-1128 AC-1128-33）。
 * 入口部品は取り外されるので、描いた後にヘッダの見出しへフォーカスを引き継ぐ（利用者が移した先は奪わない）。
 */
async function reloadShellAfterApproval() {
  const slug = orgSlug.value
  await retryShellData()
  await nextTick()
  if (orgSlug.value === slug && isFocusLost()) shellHeader.value?.focusHeading?.()
}

// 破棄されたインスタンスの解決待ち応答を失効させる。
onBeforeUnmount(() => {
  ++loadShellDataSeq
  cancelChildFocusHandover()
  // 無条件の reset にしない。スコープ切替・ブラウザバックでは新しいシェルと子ページの setup が
  // 本インスタンスの破棄より先に走るため、reset すると新しい子ページの 403 を捨ててしまう（AC-8）
  releaseChildNotFound()
})

// シェル対象ルートに居るときだけデータをロードする。
// 非シェルルート（budget / analytics 等）ではロードしない＝従来と同じ挙動。
onMounted(() => {
  if (isShellRoute.value) void loadShellData()
})

// 非シェル → シェルへの client 遷移で初回ロードする。
watch(isShellRoute, (shell) => {
  if (shell) void loadShellData()
})

// ルート（タブ・子ページ・slug・クエリ）が変わったら子ページ由来の「見つかりません」を解除する。
// クエリ変更・ブラウザバックも含めて fullPath で見る。同期 flush にして、遷移先の子ページの setup
// （世代の捕捉）より必ず先に世代を進める。
// - パスが変わった: 別ページ・別スコープ。世代を進めて下ろす（古い画面の遅延 403 を捨てる）
// - クエリだけ変わった: 同一ページ（子は再マウントされず取り直す）。世代は進めず下ろすだけにし、
//   取り直しの 403 を現世代のまま立てられるようにする（同一ページ・同一スコープなので誤置換にならない）
let lastNotFoundPath = route.path
watch(() => route.fullPath, () => {
  cancelChildFocusHandover()
  if (route.path !== lastNotFoundPath) {
    lastNotFoundPath = route.path
    resetChildNotFound()
  }
  else {
    clearChildNotFound()
  }
}, { flush: 'sync' })

// 永続シェルを維持したまま別組織へ遷移した場合（同一親ルート record）に再取得する。
watch(orgSlug, () => {
  reloadLock.reset()
  detailDenied.value = false
  orgLoaded.value = false
  org.value = null
  // followStatus の初期化は useScopeFollowWiring が slug 変更時に同期的に行う。
  joinRequestStatus.value = 'UNKNOWN'
  memberIntroductionEnabled.value = false
  memberSubtabMinRoles.value = null
  memberSubtabsLoading.value = false
  if (isShellRoute.value) void loadShellData()
})

/**
 * 権限グループの画面（一覧）を出してよいか（CMP-261211-1354。チーム画面の canViewPermissionGroups と同じ基準）。
 * 組織の ADMIN・DEPUTY_ADMIN 割当（BE の scopeAdminOrDeputy）かつ管理レンズ ON。SYSTEM_ADMIN 単独は出さない。
 */
const canViewPermissionGroups = computed(() => resolveCanViewPermissionGroups({
  adminLens: adminLens.value,
  isScopeAdminOrDeputy: canManageScope.value,
}))

/**
 * 管理者レンズ OFF、または管理権限が無い状態で管理ルートに居る場合は
 * ダッシュボード（/organizations/{slug}）へ戻す（旧 index.vue の activeTab リセット相当）。
 * フルロードの URL 直打ちでも効くよう、シェルと権限の読み込み完了（ready）になった時点で一度判定し、
 * 以後はレンズ・権限・タブの変化で再判定する（CMP-260910-1056）。ready 前は判定しない
 * （roleName 未確定で isAdmin=false に見えるため、正当な管理者を追い返さない）。
 * 招待・参加申請は副管理者以上、その他（権限グループ/サポーター/機能設定）は管理者のみ。
 */
useAdminSegmentGuard({
  tab: () => activeTab.value,
  ready: () => orgLoaded.value && roleResolved.value && !roleLoading.value,
  adminLens: () => adminLens.value,
  isAdmin: () => isAdmin.value,
  isAdminOrDeputy: () => isAdminOrDeputy.value,
  // 権限グループ（scopeAdminOrDeputy）とサポーター管理は組織の ADMIN・DEPUTY_ADMIN 割当で判定する（SYSTEM_ADMIN 単独は差し戻す。CMP-261211-1354）
  canManageScope: () => canManageScope.value,
  // ルートミドルウェアが拒否済み（ScopeNotFound 表示中）なら差し戻さず表示を保つ（レンズ OFF は従来どおり差し戻す）
  routeDenied: () => isRouteDenied(route.path),
  policy: ORG_ADMIN_SEGMENT_POLICY,
  // 差し戻し元の管理ルートを履歴に残さない（戻るで再び差し戻されるループを作らない）
  leave: () => void navigateTo(`/organizations/${orgSlug.value}`, { replace: true }),
})

// =============================================================================
// タブ定義（権限出し分けは visible に移植）
// =============================================================================
/**
 * 機能の表示設定（feature-display-policies）は、シェルの判定（組織詳細の取得）が終わって閲覧できると決まってから取得する
 * （CMP-261124-0159 PR-E2EFIX）。判定前・拒否（org=null）の間は実ロールを渡さない。
 */
const featureVisibility = useScopeFeatureVisibility(
  'organization',
  orgSlug,
  () => (org.value ? roleName.value : null),
  () => !adminLens.value,
)

/**
 * 子ページ（NuxtPage）を描かずに、シェルが最終的な表示を出しているか（テンプレートの分岐と同じ条件）。
 * このとき遷移の読み込み表示をシェルが終える（CMP-261124-0159 PR-E2EFIX。useSettleNavigationWithoutChildPage）。
 */
const childPageSkipped = computed(() => {
  if (!isShellRoute.value) return childNotFound.value
  // シェルの読み込みを始める前（setup 直後）と読み込み中は、まだ判定していない
  if (!orgLoaded.value || loading.value || roleLoading.value || memberSubtabsLoading.value) return false
  return !org.value || childNotFound.value
})
useSettleNavigationWithoutChildPage(() => childPageSkipped.value)

function canViewMemberSubtab(subtab: 'member_list' | 'member_profiles') {
  if (isAdminOrDeputy.value) return true
  const minRole = memberSubtabMinRoles.value?.[subtab]
  if (!minRole) return false
  const viewerLevel = roleName.value === 'MEMBER' ? 2 : roleName.value === 'SUPPORTER' ? 1 : 0
  const requiredLevel = minRole === 'MEMBER' ? 2 : minRole === 'SUPPORTER' ? 1 : 0
  return viewerLevel >= requiredLevel
}

/** 組織は Phase 1 個別 minRole を正本にし、紹介だけ既存 member_intro 条件を AND する。 */
const canViewMemberProfiles = computed(() =>
  canViewMemberSubtab('member_profiles')
  && memberIntroductionEnabled.value,
)
const canViewMembers = computed(() => canViewMemberSubtab('member_list'))
const memberTabs = computed<ScopeTab[]>(() => {
  const base = `/organizations/${orgSlug.value}`
  return [
    {
      key: 'members',
      to: `${base}/members`,
      icon: 'pi pi-users',
      labelKey: 'orgShell.tab.members',
      visible: canViewMembers.value,
    },
    {
      key: 'member-profiles',
      to: `${base}/member-profiles`,
      icon: 'pi pi-id-card',
      labelKey: 'orgSidebar.memberProfiles',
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
  const base = `/organizations/${orgSlug.value}`
  // 範囲外（閉鎖中の supporters・reservations など）への導線は共通部品で絞る（陣 A4-2・CMP-261201-2347）。
  // ScopePageShell も同じ判定で絞るが、タブ表の側でも通して静的番人（scope_in_closed_links.py）の型にそろえる。
  return filterAvailable([
    {
      key: 'dashboard',
      to: base,
      icon: 'pi pi-th-large',
      labelKey: 'orgShell.tab.dashboard',
    },
    {
      key: 'info',
      to: `${base}/info`,
      icon: 'pi pi-info-circle',
      labelKey: 'orgShell.tab.info',
      visible: featureVisibility.isVisible('info'),
    },
    {
      key: 'members',
      to: memberTabs.value.find(tab => tab.visible !== false)?.to ?? `${base}/members`,
      icon: 'pi pi-users',
      labelKey: 'orgShell.tab.members',
      visible: hasMemberTab.value,
    },
    {
      key: 'member-teams',
      to: `${base}/member-teams`,
      icon: 'pi pi-sitemap',
      labelKey: 'orgShell.tab.member_teams',
      visible: featureVisibility.isVisible('member-teams'),
    },
    {
      key: 'children',
      to: `${base}/children`,
      icon: 'pi pi-share-alt',
      labelKey: 'organization.children_tab',
      visible: (showChildrenTab.value) && featureVisibility.isVisible('children'),
    },
    {
      key: 'invites',
      to: `${base}/invites`,
      icon: 'pi pi-envelope',
      labelKey: 'orgShell.tab.invites',
      visible: isAdminOrDeputy.value && adminLens.value,
    },
    {
      key: 'permission-groups',
      to: `${base}/permission-groups`,
      icon: 'pi pi-shield',
      labelKey: 'orgShell.tab.permission_groups',
      visible: canViewPermissionGroups.value,
    },
    {
      key: 'supporters',
      to: `${base}/supporters`,
      icon: 'pi pi-heart',
      labelKey: 'orgShell.tab.supporters',
      // CMP-261010-1127 C1'': supporterEnabled は条件にしない（OFF でも既存の PENDING・サポーターを管理できる）。
      // 開放中（filterAvailable）・設定権限（ADMIN/DEPUTY_ADMIN。SYSTEM_ADMIN 単独は不可）・管理者レンズのとき。
      visible: canManageScope.value && adminLens.value,
    },
    {
      key: 'join-requests',
      to: `${base}/join-requests`,
      icon: 'pi pi-user-plus',
      labelKey: 'orgShell.tab.joinRequests',
      visible: isAdminOrDeputy.value && adminLens.value,
    },
    {
      key: 'modules',
      to: `${base}/modules`,
      icon: 'pi pi-sliders-h',
      labelKey: 'orgShell.tab.modules',
      visible: isAdmin.value && adminLens.value,
    },
  ], tab => tab.to)
})

// =============================================================================
// 子タブへ provide
// =============================================================================
/** 親 org ref を子から部分更新するミューテータ群。 */
const orgMutators = {
  updateOrgIcon: (url: string | null) => { if (org.value?.metadata) org.value.metadata.iconUrl = url },
  updateOrgBanner: (url: string | null) => { if (org.value?.metadata) org.value.metadata.bannerUrl = url },
}

provideOrgShellContext({
  org: computed(() => org.value),
  displayName,
  roleName,
  roleResolved,
  roleLoadFailed,
  isAdmin,
  isScopeAdmin,
  canGrantAdminOnlyPermissions,
  permissionsLoading: computed(() => roleLoading.value),
  canViewPermissionGroups,
  isAdminOrDeputy,
  canManageScope,
  effectiveViewerRole,
  adminLens,
  widgetVisibilitySettings,
  orgTeams,
  ancestors,
  children,
  childrenHasNext,
  hierarchyLoading,
  fetchChildren,
  showChildrenTab,
  showTeamSearchLink,
  orgTeamsError,
  orgTeamsLoading,
  refreshOrgTeams: fetchOrgTeams,
  refresh,
  reloadDetail,
  reloadLock,
  mutators: orgMutators,
})
</script>

<template>
  <div>
    <!--
      非シェルルート（budget / analytics / advertiser 等）は永続シェルで包まず
      bare <NuxtPage/> を描画する。各ページの layout:'organization' の見た目を変えない。
      （pageTransition out-in 対応でルートは単一 <div>。）
    -->
    <!--
      非シェルの子の拒否は、詳細も拒否される相手（サポーターになれる部外者）かもしれないので入口判定へ
      （詳細が取れる所属者には従来の「見つかりません」。CMP-261010-1128 AC-1128-30 (b)）。
    -->
    <ScopeDeniedEntry
      v-if="!isShellRoute && childNotFound"
      scope-type="ORGANIZATION"
      :slug="orgSlug"
      verify-detail
      @approved="reevaluateChildAfterApproval"
    />
    <NuxtPage v-else-if="!isShellRoute" />

    <!-- シェル対象ルート（8 タブ + ウィジェット遷移先）: 永続シェルで包む -->
    <template v-else>
      <!-- サポーター登録後の権限の取り直しは裏で行い、本文を読み込み表示へ戻さない（開いているタブのページは残る。CMP-261226-0029 A-13） -->
      <div v-if="loading || (roleLoading && !followPermissionReloading) || memberSubtabsLoading" class="flex justify-center px-6 py-12">
        <LoadingBounce />
      </div>

      <ScopePageShell
        v-else-if="org"
        :tabs="tabs"
        :active-tab="activeTab"
        :member-tabs="activeTab === 'members' ? memberTabs : []"
        :member-tab-active="memberTabActive"
        member-navigation-label-key="orgShell.tab.members"
        :sidebar="OrganizationSidebar"
        :sidebar-props="{ orgId: orgSlug, memberLensActive: !adminLens }"
        :show-sidebar="showSidebar"
        :show-lens="isAdminOrDeputy"
        :lens="adminLens"
        @update:lens="adminLens = $event"
      >
        <template #header>
          <OrgPageHeader
            ref="shellHeader"
            :org="org"
            :org-id="orgSlug"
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
            :ancestors="ancestors"
            @back="navigateTo('/dashboard')"
            @apply-supporter="applySupporter"
            @cancel-supporter="cancelSupporter"
            @retry-follow-status="retryFollowStatus"
            @retry-follow-permission-sync="retryFollowPermissionSync"
            @apply-join-request="applyJoinRequest"
            @retry-join-request-status="retryJoinRequestStatus"
            @withdraw-join-request="withdrawJoinRequest"
            @show-cancel-confirm="showCancelSupporterConfirm = true"
            @show-leave-confirm="showLeaveConfirm = true"
            @icon-updated="orgMutators.updateOrgIcon"
            @banner-updated="orgMutators.updateOrgBanner"
          />
        </template>

        <!-- メニューの判定に使う権限の取得失敗。登録・解除直後はヘッダー（followPermissionSyncError）が同じ失敗を出すので重ねない -->
        <template #notice>
          <ScopeMenuLoadError v-if="!followPermissionSyncError" :failed="roleLoadFailed" :error="roleLoadError" @retry="retryShellData" />
        </template>

        <!-- タブ本体（子）— 永続シェル下で差し替え -->
        <!-- 子ページの 403/404 は ScopeNotFound だけを出す（機能可視性のエラー表示と二重に出さない） -->
        <ScopeNotFound v-if="childNotFound" />
        <template v-else>
          <DashboardErrorState v-if="featureVisibility.error.value" :error="featureVisibility.error.value" @retry="featureVisibility.refresh(true)" />
          <NuxtPage />
        </template>
      </ScopePageShell>

      <!--
        詳細の 403/404（非所属・権限なし・不存在）: サポーターの入口カード・取消カード・「見つかりません」を
        部品が出し分ける（CMP-261010-1128）。承認されたらシェルの読み込みをやり直す。
      -->
      <ScopeDeniedEntry
        v-else-if="detailDenied"
        scope-type="ORGANIZATION"
        :slug="orgSlug"
        @approved="reloadShellAfterApproval"
      />

      <ScopeNotFound v-else-if="showScopeNotFound" />

      <!--
        取得失敗フォールバック（loading 完了かつ org=null: 5xx・通信断等）。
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
        <NuxtLink to="/dashboard" class="mt-4 inline-flex min-h-11 items-center text-primary-600 hover:underline">
          <i class="pi pi-arrow-left mr-1" />
          {{ t('common.scopeShell.back_to_dashboard') }}
        </NuxtLink>
      </div>

      <!-- サポーター解除 / 組織退出の確認ダイアログ（親集約） -->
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
        :header="t('orgShell.action.leave_confirm_title')"
        :style="{ width: '400px' }"
        modal
      >
        <p>{{ t('orgShell.action.leave_confirm_body') }}</p>
        <template #footer>
          <Button :label="t('button.cancel')" text @click="showLeaveConfirm = false" />
          <Button :label="t('common.scopeShell.leave_action')" severity="danger" @click="leaveOrganization" />
        </template>
      </Dialog>
    </template>
    <MemberPermissionSetupDialog
      v-if="isShellRoute && org?.numericId && roleName === 'ADMIN'"
      scope-type="ORGANIZATION"
      :scope-id="org.numericId"
      :slug="orgSlug"
      :role-name="roleName"
    />
  </div>
</template>
