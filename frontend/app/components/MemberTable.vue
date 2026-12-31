<script setup lang="ts">
import type { MemberProfile, TeamPage } from '~/types/member-profile'
import type { TeamReturnStayPlan } from '~/composables/returnStayPlan/useReturnStayPlanApi'
import { MEMBER_CALENDAR_COLORS } from '~/utils/memberCalendarColor'
import TeamDialogLoadError from '~/components/team/TeamDialogLoadError.vue'
import { beginMemberRowWrite, isMemberRowWriting, memberWriteBusy, memberRowTick, memberRowsWrittenSince, registerMemberList } from '~/composables/useMemberRowWrites'
import {
  classifyLoadError,
  isAssignedMemberAdminOnlyError,
  isHigherRoleBlockError,
  isLastAdminError,
  isPeerAdminOnlyError,
  isTransientLoadError,
  isUnknownWriteOutcome,
} from '~/utils/loadError'
const props = withDefaults(defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  /** 紹介 API 用の数値スコープ ID。 */
  profileScopeId?: number | null
  canChangeRole: boolean
  canRemove: boolean
  /** 権限グループ割当の入口を操作列に出す。対象スコープの管理画面で親が制御する。 */
  canAssignPermissionGroups?: boolean
  /** 権限グループの書き込みが進行中（割当を始めさせない）。 */
  permissionGroupsBusy?: boolean
  /**
   * 権限グループの割当を持つメンバーの除名・ロール変更ができる操作者か（スコープの ADMIN 本人。BE の checkScopeAdminOnly と同じ
   * canGrantAdminOnlyPermissions）。false のとき、割当（permissionGroups）が分かっている行は操作を出さず理由を出す
   * （CMP-261211-1354・マスター裁定 2026-12-15）。未指定は従来どおり（行ごとの出し分けをしない）。
   */
  canManageAssignedMembers?: boolean
}>(), {
  profileScopeId: null,
  // 未指定を false（boolean の既定の扱い）にせず undefined のまま残し、「未指定は従来どおり」を守る。
  canManageAssignedMembers: undefined,
})

const emit = defineEmits<{
  roleChanged: []
  memberRemoved: []
  /** 「権限グループ」ボタンが押された。ダイアログは親が開く。 */
  assignPermissionGroups: [member: { userId: number, displayName: string, roleName: string, permissionGroups?: { id: number, name: string }[] | null, listPage: { page: number, size: number } }]
}>()

interface Member {
  userId: number
  displayName: string
  avatarUrl: string | null
  roleName: string
  joinedAt: string
  calendarColor?: string | null
  permissionGroups?: { id: number, name: string }[] | null
}

interface PagedMembers {
  data: Member[]
  meta: { page: number; size: number; total: number; totalPages: number }
}

const api = useApi()
const authStore = useAuthStore()
const notification = useNotification()
const { formatDate } = useDatetime()
const { t, te } = useI18n()
const members = ref<Member[]>([])
const profileApi = useMemberProfileApi()
const profileByUser = ref(new Map<number, MemberProfile>())
const profileLoadError = ref(false)
const profileDetail = ref<MemberProfile | null>(null)
const profileDetailVisible = ref(false)
let profileSequence = 0
let profileDetailSequence = 0
let profileFocus: HTMLElement | null = null
function isMainPage(page: TeamPage, scopeId: number): boolean {
  return page.pageType === 'MAIN' && page.status === 'PUBLISHED'
    && (props.scopeType === 'team'
      ? page.teamId === scopeId && page.organizationId === null
      : page.organizationId === scopeId && page.teamId === null)
}
async function loadProfiles() {
  const sequence = ++profileSequence
  const scopeId = props.profileScopeId
  profileByUser.value = new Map()
  profileLoadError.value = false
  if (scopeId == null) return
  try {
    const query = props.scopeType === 'team' ? { teamId: scopeId } : { organizationId: scopeId }
    let pageIndex = 0
    let pageCount = 1
    let main: TeamPage | undefined
    while (!main && pageIndex < pageCount) {
      const result = await profileApi.listPages({ ...query, page: pageIndex, size: 100 })
      main = result.data.find(page => isMainPage(page, scopeId))
      pageCount = result.meta.totalPages
      pageIndex++
    }
    if (!main) return
    const page = await profileApi.getPage(main.id)
    if (!isMainPage(page, scopeId)) return
    const found = new Map<number, MemberProfile>()
    pageIndex = 0
    pageCount = 1
    while (pageIndex < pageCount) {
      const result = await profileApi.listMembers(page.id, pageIndex, 100)
      for (const profile of result.data) {
        if (profile.teamPageId === page.id && profile.isVisible === true && profile.userId != null) found.set(profile.userId, profile)
      }
      pageCount = result.meta.totalPages
      pageIndex++
    }
    if (sequence === profileSequence) profileByUser.value = found
  } catch (error) {
    if (sequence === profileSequence) profileLoadError.value = classifyLoadError(error) !== 'forbidden'
  }
}
async function openProfile(userId: number) {
  const item = profileByUser.value.get(userId)
  const scopeId = props.profileScopeId
  if (!item || scopeId == null) return
  const sequence = profileSequence
  const detailSequence = ++profileDetailSequence
  const focus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  try {
    const page = await profileApi.getPage(item.teamPageId)
    if (sequence !== profileSequence || detailSequence !== profileDetailSequence || !isMainPage(page, scopeId)) return
    const profile = await profileApi.getMember(item.id)
    if (sequence !== profileSequence || detailSequence !== profileDetailSequence || profile.teamPageId !== page.id || profile.userId !== userId || profile.isVisible !== true) return
    profileFocus = focus
    profileDetail.value = profile
    profileDetailVisible.value = true
  } catch (error) {
    if (sequence === profileSequence && detailSequence === profileDetailSequence) {
      profileLoadError.value = classifyLoadError(error) !== 'forbidden'
      profileByUser.value.delete(userId)
    }
  }
}
function setProfileDetailVisible(value: boolean) {
  if (!value) profileDetailSequence++
  profileDetailVisible.value = value
}
function restoreProfileFocus() { profileFocus?.focus({ preventScroll: true }) }

const totalRecords = ref(0)
const loading = ref(false)
/** 直近の一覧取得が失敗した（空の一覧とは区別する）。 */
const loadFailed = ref(false)
/** `members` を取ったときのスコープ（取れた行が無ければ空）。ページと件数は `loadedPage`。 */
const listScope = ref('')
/** 失敗した取得が要求したページ（再試行はこれを取りに行く）。 */
let failedPage: { page: number, size: number } | null = null
const { markIfDenied } = useScopeNotFound()
/**
 * 行への書き込みの状態は `useMemberRowWrites` で画面とダイアログが共有する。書き換わった行のうち、その後に始めた
 * 一覧の取得をまだ反映できていないものは、手元の値が古いので操作させない。取り直しに失敗したら、反映できるまで
 * 全部の行の操作を止める。
 */
/** スコープの識別子（slug と、分かれば数値 ID）。 */
const rowScopeIds = () => [props.scopeId, props.profileScopeId]
const memberRow = (userId: number) => ({ scopeType: props.scopeType, scopeIds: rowScopeIds(), userId })
/** 表示中の行を取った取得の時点の番号。 */
const syncedTick = ref(memberRowTick())
/** 最後に始めた取得の時点の番号。 */
let fetchTick = memberRowTick()
const resyncFailed = ref(false)
const markList = registerMemberList(() => ({ scopeType: props.scopeType, scopeIds: rowScopeIds() }), () => syncedTick.value)
const written = computed(() => memberRowsWrittenSince(props.scopeType, rowScopeIds(), syncedTick.value))
const listStale = computed(() => written.value.all || written.value.userIds.size > 0)
const rowStale = (userId: number) => written.value.all || written.value.userIds.has(userId) || resyncFailed.value
/** 行の操作を始められない（古い・別の書き込みが進行中）。 */
const rowBlocked = (userId: number) => rowStale(userId) || isMemberRowWriting(memberRow(userId))
/** 権限グループの保存・削除中で、行を操作できない（無効なボタンの理由として出す）。 */
const groupWriting = computed(() => shownMembers.value.some(member => memberWriteBusy(memberRow(member.userId)) === 'group_writing'))
/** 行の書き込みを始める。排他で始められなければ、理由を知らせて null。 */
function beginRowWrite(userId: number) {
  const busy = memberWriteBusy(memberRow(userId))
  if (busy) notification.warn(t(`teamAffiliations.member_write_busy.${busy}`))
  return beginMemberRowWrite(memberRow(userId))
}
const removingMemberId = ref<number | null>(null)
const page = ref(0)
const rows = ref(20)
/** `members` を取ったページ。 */
const loadedPage = ref({ page: 0, size: 20 })
/**
 * 画面に出し、操作させてよい行。行を取ったときの問い合わせ（スコープ・ページ・件数）が画面の表示条件と
 * 一致するときだけ出す（ページ切替の応答待ちに、前のページの行を今のページの行として操作させない）。
 */
const shownMembers = computed(() =>
  listScope.value === `${props.scopeType}:${props.scopeId}`
  && loadedPage.value.page === page.value && loadedPage.value.size === rows.value
    ? members.value
    : [])
const returnStayApi = useReturnStayPlanTeamApi()
const returnStayPlans = ref<Map<number, TeamReturnStayPlan[]>>(new Map())
const returnStayLoadError = ref(false)
const returnStayLoading = ref(false)
const selectedReturnStayPlan = ref<TeamReturnStayPlan | null>(null)
const returnStayDetailVisible = ref(false)
const returnStayDetailFocus = ref<HTMLButtonElement | null>(null)
let returnStayRequestSequence = 0
// 帰省は範囲外（先行リリース A4-5 T5）。閉鎖・未取得・取得失敗（fail-closed）では列を描かず、一括取得も呼ばない。
// 開放が確定したら（取得済みのメンバーに対して）取り直し、閉鎖になったら旧結果を捨てる。
const scopeOpen = useExtendedScopeOpen()
let memberRequestSequence = 0
let memberController: AbortController | null = null
function openReturnStayDetail(plan: TeamReturnStayPlan) {
  selectedReturnStayPlan.value = plan
  returnStayDetailVisible.value = true
}

async function focusReturnStayDetail() {
  await nextTick()
  returnStayDetailFocus.value?.focus()
}

function returnStayLocation(plan: TeamReturnStayPlan): string {
  const { regionName, prefectureCode, countryCode } = plan.location
  return regionName ?? (prefectureCode ? (te(`prefecture.${prefectureCode}`) ? t(`prefecture.${prefectureCode}`) : prefectureCode) : countryCode)
}
async function loadReturnStayPlans() {
  const sequence = ++returnStayRequestSequence
  if (!scopeOpen.value || props.scopeType !== 'team' || members.value.length === 0) { returnStayPlans.value = new Map(); returnStayLoadError.value = false; returnStayLoading.value = false; return }
  returnStayLoadError.value = false
  returnStayLoading.value = true
  try {
    const items = await returnStayApi.fetchForMembers(props.scopeId, members.value.map((member) => member.userId))
    if (sequence === returnStayRequestSequence && items) returnStayPlans.value = new Map(items.map((item) => [item.memberId, item.plans]))
  } catch {
    if (sequence === returnStayRequestSequence) { returnStayLoadError.value = true; returnStayPlans.value = new Map() }
  }
  finally { if (sequence === returnStayRequestSequence) returnStayLoading.value = false }
}

// 最新の一覧取得。後の loadMembers() が先の取得を中断しても、ロールの変更中ロックは最後の取得が終わるまで解かない。
let latestMembersLoad: Promise<void> = Promise.resolve()
async function awaitLatestMembersLoad() {
  let observed: Promise<void>
  do {
    observed = latestMembersLoad
    await observed
  } while (observed !== latestMembersLoad)
}

/** 画面を離れた後は取りに行かない（書き込みの後の取り直しは、表示中の一覧がストアの印を見て行う）。 */
let disposed = false
function loadMembers(): Promise<void> {
  if (disposed) return Promise.resolve()
  latestMembersLoad = fetchMembers()
  return latestMembersLoad
}

async function fetchMembers() {
  const sequence = ++memberRequestSequence
  memberController?.abort()
  memberController = new AbortController()
  loading.value = true
  loadFailed.value = false
  const requested = { page: page.value, size: rows.value }
  const scopeKey = `${props.scopeType}:${props.scopeId}`
  /** この取得より前の書き込み。 */
  const since = memberRowTick()
  fetchTick = since
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    const response = await api<PagedMembers>(
      `/api/v1/${base}/${props.scopeId}/members?page=${requested.page}&size=${requested.size}`,
      { signal: memberController.signal },
    )
    if (sequence !== memberRequestSequence) return
    members.value = response.data
    listScope.value = scopeKey
    loadedPage.value = requested
    failedPage = null
    syncedTick.value = since
    markList.synced()
    resyncFailed.value = false
    totalRecords.value = response.meta.total
    await loadReturnStayPlans()
  }
  catch (error) {
    if (sequence !== memberRequestSequence || memberController?.signal.aborted) return
    console.error('[MemberTable] failed to load members', error)
    loadFailed.value = true
    failedPage = requested
    resyncFailed.value = listStale.value
    // 前の行を保つのは、同じスコープの一時的な失敗だけ。表示条件は行を取ったページへ戻して、表示と行を一致させる。
    // 403/404 は保たず、共通の「見つかりません」に寄せる。
    if (markIfDenied(error) || !isTransientLoadError(error) || listScope.value !== scopeKey) {
      members.value = []
      listScope.value = ''
      totalRecords.value = 0
    }
    else {
      page.value = loadedPage.value.page
      rows.value = loadedPage.value.size
    }
  }
  finally {
    if (sequence === memberRequestSequence) loading.value = false
  }
}

// 変更先のロール（BE の roles 初期データの ID。招待のロール選択と同じ値）。
// DEPUTY_ADMIN ⇔ MEMBER だけにする。SUPPORTER・GUEST への降格は、BE の RoleService#changeRole が
// memberships.role_kind を書き換えない欠陥の修正まで UI に出さない（メンバー限定の 60d 契約もこの形で満たす）。
const ROLE_CHOICES = [
  { name: 'DEPUTY_ADMIN', id: 3 },
  { name: 'MEMBER', id: 4 },
] as const
const roleChoices = computed(() => ROLE_CHOICES.map(choice => ({ value: choice.id, label: t(`role.${choice.name}`) })))
/**
 * 「現在のロール」（操作対象になるか）は「変更先の候補」とは別に判定する。
 * Select は user_roles を持つ行（現ロールが MEMBER / DEPUTY_ADMIN / GUEST）にだけ出す。GUEST は昇格の導線のために操作対象に含める。
 * 所属だけのサポーターや ADMIN の行には出さない。
 */
const OPERABLE_ROLES: Record<string, number> = { DEPUTY_ADMIN: 3, MEMBER: 4, GUEST: 6 }
/** 権限グループの割当を持つため、この操作者には除名・ロール変更を出さない行か（ADMIN 本人だけが操作できる）。 */
function lockedByAssignment(member: Member): boolean {
  return props.canManageAssignedMembers === false && (member.permissionGroups?.length ?? 0) > 0
}
/**
 * 副管理者（canManageAssignedMembers === false）には、管理者の行と自分以外の副管理者の行の除名・ロール変更を出さない
 * （BE は 403 ROLE_022。CMP-261225-1332・マスター裁定 2026-12-25）。自分の行は自分の降格・除名が許されるので出す。
 * 操作者が分からない（未ログイン扱い）ときは自分の行とみなさない。未指定は従来どおり（行ごとの出し分けをしない）。
 */
function lockedByPeerRank(member: Member): boolean {
  if (props.canManageAssignedMembers !== false) return false
  if (member.roleName === 'ADMIN') return true
  return member.roleName === 'DEPUTY_ADMIN' && member.userId !== (authStore.user?.id ?? null)
}
/** この操作者に、その行の除名・ロール変更を出さないか。 */
function operationLocked(member: Member): boolean {
  return lockedByAssignment(member) || lockedByPeerRank(member)
}
/** 副管理者が除名・ロール変更を操作できる画面か（表の上に、管理者・副管理者は管理者だけが外せる旨を出す）。 */
const showPeerAdminOnlyNotice = computed(() =>
  (props.canChangeRole || props.canRemove) && props.canManageAssignedMembers === false,
)
/** 割当のために除名・ロール変更を出さない行があるか（あれば理由の全文を表の上に 1 回だけ出す）。 */
const hasAssignmentLockedRow = computed(() =>
  (props.canChangeRole || props.canRemove) && shownMembers.value.some(member => lockedByAssignment(member)),
)

/**
 * 理由の分かる拒否だけ理由を出す。割当起因（403 ROLE_021）・管理者と副管理者は管理者だけ（403 ROLE_022）・
 * 最後の管理者（409 ROLE_004）・同じ立場以上（403 ROLE_005）。他の 403（ADMIN 昇格の権限不足・プラン外など）は汎用の失敗文言に任せる。
 */
function forbiddenReason(error: unknown): string | null {
  if (isAssignedMemberAdminOnlyError(error)) return t('teamAffiliations.member_menu.assigned_admin_only_forbidden')
  if (isPeerAdminOnlyError(error)) return t('teamAffiliations.member_menu.peer_admin_only_forbidden')
  if (isLastAdminError(error)) return t('teamAffiliations.member_menu.last_admin_forbidden')
  if (isHigherRoleBlockError(error)) return t('teamAffiliations.member_menu.higher_role_forbidden')
  return null
}
/**
 * 書き込みの失敗のうち、手元の行が古いと分かる・古いかもしれないもの。
 * - 理由の分かる拒否（forbiddenReason。403 ROLE_021・ROLE_022・ROLE_005、409 ROLE_004）: 表示後に割当やロールが変わったとみなす。
 *   取り直して、その行の除名・ロール変更の出し分け（operationLocked）を最新にする。
 * - 結果が分からない失敗: サーバーで反映されたかもしれない。
 */
function changedByFailure(error: unknown): boolean {
  return forbiddenReason(error) !== null || isUnknownWriteOutcome(error)
}
async function reloadIfChanged(error: unknown): Promise<void> {
  if (!changedByFailure(error)) return
  await loadMembers()
  await awaitLatestMembersLoad()
}
// どの画面の書き込みでも、行が書き換わったら取り直す（自分の書き込みは直後に取り直すので、ここでは重ねない）。
watch(() => written.value.latest, (latest) => {
  if (latest > fetchTick) void loadMembers()
})

function currentRoleId(roleName: string): number | null {
  return OPERABLE_ROLES[roleName] ?? null
}
/** 変更中（PATCH〜一覧の再同期）の行。その行の Select は無効にする。 */
const changingRoleUserIds = ref<number[]>([])
/** 失敗時に Select を確定済みのロールへ戻すための再描画キー（PrimeVue の Select は内部値を持つため）。 */
const roleSelectRevisions = ref<Record<number, number>>({})

async function onChangeRole(userId: number, roleId: number) {
  if (changingRoleUserIds.value.includes(userId) || rowStale(userId)) return
  const done = beginRowWrite(userId)
  if (!done) return
  changingRoleUserIds.value = [...changingRoleUserIds.value, userId]
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}/role`, {
      method: 'PATCH',
      body: { roleId },
    })
    notification.success(t('member.roleChanged'))
    done(true)
    await loadMembers()
    await awaitLatestMembersLoad()
    emit('roleChanged')
  }
  catch (error) {
    // 失敗した行の Select だけを確定済みのロールへ戻す。TEAM_073 等は BE の文言を出す。
    roleSelectRevisions.value = { ...roleSelectRevisions.value, [userId]: (roleSelectRevisions.value[userId] ?? 0) + 1 }
    const apiError = (error as { data?: { error?: { code?: string, message?: string } } } | null)?.data?.error
    notification.error(apiError?.code === 'TEAM_073' && apiError.message ? apiError.message : forbiddenReason(error) ?? t('member.roleChangeFailed'))
    done(changedByFailure(error))
    await reloadIfChanged(error)
  }
  finally {
    done(false)
    changingRoleUserIds.value = changingRoleUserIds.value.filter(id => id !== userId)
  }
}

async function onRemoveMember(userId: number, displayName: string) {
  if (removingMemberId.value !== null || rowStale(userId)) return
  if (!confirm(t('member.remove.confirmMessage', { name: displayName }))) return
  const done = beginRowWrite(userId)
  if (!done) return
  removingMemberId.value = userId
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}`, { method: 'DELETE' })
    notification.success(t('member.removed'))
    done(true)
    await loadMembers()
    emit('memberRemoved')
  }
  catch (error) {
    notification.error(forbiddenReason(error) ?? t('member.removeFailed'))
    done(changedByFailure(error))
    await reloadIfChanged(error)
  }
  finally {
    done(false)
    removingMemberId.value = null
  }
}

async function onChangeCalendarColor(userId: number, calendarColor: string) {
  if (rowStale(userId)) return
  const done = beginRowWrite(userId)
  if (!done) return
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}/calendar-color`, {
      method: 'PATCH',
      body: { calendarColor },
    })
    notification.success(t('schedule.memberColor.updated'))
    done(true)
    await loadMembers()
  }
  catch (error) {
    notification.error(t('schedule.memberColor.updateFailed'))
    done(changedByFailure(error))
    await reloadIfChanged(error)
  }
  finally {
    done(false)
  }
}

async function onResetCalendarColor(userId: number) {
  if (rowStale(userId)) return
  const done = beginRowWrite(userId)
  if (!done) return
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}/calendar-color`, { method: 'DELETE' })
    notification.success(t('schedule.memberColor.resetDone'))
    done(true)
    await loadMembers()
  }
  catch (error) {
    notification.error(t('schedule.memberColor.updateFailed'))
    done(changedByFailure(error))
    await reloadIfChanged(error)
  }
  finally {
    done(false)
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadMembers()
}

/** 失敗した表示条件の取得をやり直す（表示条件は失敗時に戻してあるので、要求していた値を入れ直す）。 */
function retryMembers() {
  if (failedPage) {
    page.value = failedPage.page
    rows.value = failedPage.size
  }
  loadMembers()
}

function formatMemberDate(dateStr: string): string {
  return formatDate(dateStr)
}

onMounted(() => { loadMembers(); loadProfiles() })
watch(() => [props.scopeType, props.scopeId, props.profileScopeId], () => { setProfileDetailVisible(false); profileDetail.value = null; loadProfiles() })
watch(
  () => [props.scopeType, props.scopeId],
  () => loadMembers(),
)
watch(scopeOpen, (open) => {
  // 閉鎖になったら、開いている詳細ダイアログも選択済みの予定も捨てる（列の外のダイアログが帰省先・期間を出し続けない）
  if (!open) { returnStayDetailVisible.value = false; selectedReturnStayPlan.value = null }
  void loadReturnStayPlans()
})
onBeforeUnmount(() => { disposed = true; memberController?.abort(); profileSequence++; profileDetailSequence++ })

/** 一覧の今の行から、権限グループの割当の対象を作る（この一覧に居なければ null）。呼んだ computed は一覧の変化を追う。 */
function permissionGroupTargetOf(userId: number) {
  const member = shownMembers.value.find(item => item.userId === userId)
  if (!member) return null
  return { userId, displayName: member.displayName, roleName: member.roleName, permissionGroups: member.permissionGroups, listPage: loadedPage.value }
}

defineExpose({ loading, loadFailed, refresh: loadMembers, changeRole: onChangeRole, permissionGroupTargetOf })
</script>

<template>
  <Message
    v-if="showPeerAdminOnlyNotice"
    severity="info"
    size="small"
    class="mb-2"
    data-testid="member-peer-admin-only-notice"
  >{{ t('teamAffiliations.member_menu.peer_admin_only') }}</Message>
  <Message
    v-if="hasAssignmentLockedRow"
    severity="info"
    size="small"
    class="mb-2"
    data-testid="member-assigned-admin-only-notice"
  >{{ t('teamAffiliations.member_menu.assigned_admin_only') }}</Message>
  <Message
    v-if="groupWriting"
    severity="info"
    size="small"
    class="mb-2"
    data-testid="member-write-busy"
  >{{ t('teamAffiliations.member_write_busy.group_writing') }}</Message>
  <TeamDialogLoadError
    v-if="loadFailed"
    class="mb-2"
    :message="listStale ? t('member.staleList') : t('member.loadFailed')"
    testid="member-list-load-error"
    retry-testid="member-list-retry"
    @retry="retryMembers"
  />
  <DataTable
    :value="shownMembers"
    :loading="loading"
    lazy
    paginator
    :first="page * rows"
    :rows="rows"
    :total-records="totalRecords"
    :rows-per-page-options="[10, 20, 50]"
    data-key="userId"
    @page="onPage"
  >
    <Column :header="$t('member.columns.name')" field="displayName">
      <template #body="{ data }">
        <div class="flex items-center gap-3">
          <Avatar
            class="shrink-0"
            :image="data.avatarUrl"
            :label="data.avatarUrl ? undefined : data.displayName?.charAt(0)"
            shape="circle"
            size="normal"
          />
          <div class="flex min-w-28 flex-col items-start sm:min-w-0 sm:flex-row sm:items-center sm:gap-3">
            <span class="break-words font-medium">{{ data.displayName }}</span>
            <Button v-if="profileByUser.has(data.userId)" :data-testid="`member-profile-open-${data.userId}`" :label="t('memberProfile.detail.open')" text size="small" @click="openProfile(data.userId)" />
          </div>
        </div>
      </template>
    </Column>
    <Column :header="$t('member.columns.role')" field="roleName" style="min-width: 160px">
      <template #body="{ data }">
        <div class="flex flex-col gap-1">
          <RoleBadge :role="data.roleName" />
          <Select
            v-if="canChangeRole && currentRoleId(data.roleName) !== null && !operationLocked(data)"
            :key="`${data.userId}-${roleSelectRevisions[data.userId] ?? 0}`"
            :disabled="changingRoleUserIds.includes(data.userId) || rowBlocked(data.userId)"
            :model-value="currentRoleId(data.roleName)"
            :options="roleChoices"
            :placeholder="t(`role.${data.roleName}`)"
            option-label="label"
            option-value="value"
            size="small"
            class="w-full"
            :aria-label="t('inviteToken.role')"
            :data-testid="`member-role-select-${data.userId}`"
            @update:model-value="(roleId: number | null) => roleId !== null && roleId !== currentRoleId(data.roleName) && onChangeRole(data.userId, roleId)"
          />
          <!-- 狭いロール列でも読めるよう短い表示だけを出す。理由の全文は表の上に 1 回だけ出す（hasAssignmentLockedRow） -->
          <span
            v-if="(canChangeRole || canRemove) && lockedByAssignment(data)"
            class="inline-flex items-center gap-1 whitespace-nowrap text-xs text-surface-500"
            :data-testid="`member-assigned-admin-only-${data.userId}`"
          ><i class="pi pi-lock text-[10px]" aria-hidden="true" />{{ t('teamAffiliations.member_menu.assigned_admin_only_short') }}</span>
        </div>
      </template>
    </Column>
    <Column :header="t('schedule.memberColor.column')" header-class="whitespace-nowrap" style="min-width: 170px">
      <template #body="{ data }">
        <div class="flex items-center gap-2">
          <span
            class="h-4 w-4 shrink-0 rounded-full ring-1 ring-surface-300 dark:ring-surface-600"
            :style="{ backgroundColor: data.calendarColor ?? '#64748b' }"
            :aria-label="t('schedule.memberColor.colorLabel', { name: data.displayName })"
          />
          <Select
            v-if="canChangeRole"
            :model-value="data.calendarColor ?? null"
            :options="MEMBER_CALENDAR_COLORS"
            :placeholder="t('schedule.memberColor.auto')"
            :disabled="rowBlocked(data.userId)"
            class="min-w-0 flex-1"
            @update:model-value="(color) => color && onChangeCalendarColor(data.userId, color)"
          >
            <template #option="{ option }">
              <span class="flex items-center gap-2"><span class="h-3 w-3 rounded-full" :style="{ backgroundColor: option }" />{{ option }}</span>
            </template>
          </Select>
          <Button
            v-if="canChangeRole && data.calendarColor"
            :aria-label="t('schedule.memberColor.reset')"
            icon="pi pi-replay"
            text
            rounded
            size="small"
            :disabled="rowBlocked(data.userId)"
            @click="onResetCalendarColor(data.userId)"
          />
        </div>
      </template>
    </Column>
    <Column :header="$t('member.columns.joinedAt')" field="joinedAt" style="min-width: 120px">
      <template #body="{ data }">
        {{ formatMemberDate(data.joinedAt) }}
      </template>
    </Column>
    <Column v-if="scopeType === 'team' && scopeOpen" :header="$t('returnStayPlan.memberPill.title')" style="min-width: 180px">
      <template #body="{ data }">
        <div v-if="returnStayLoading" class="text-xs text-surface-400">{{ $t('button.loading') }}</div>
        <div v-else-if="returnStayLoadError" class="flex items-center gap-1 text-xs text-surface-400">
          <span>{{ $t('returnStayPlan.memberPill.unavailable') }}</span>
          <Button text size="small" :label="$t('loadErrorState.retry')" @click="loadReturnStayPlans" />
        </div>
        <div v-else class="flex flex-wrap gap-1">
          <button v-for="plan in returnStayPlans.get(data.userId) ?? []" :key="plan.id" :data-testid="`return-stay-member-plan-${plan.id}`" type="button" class="rounded focus:outline-none focus:ring-2 focus:ring-primary" :aria-label="$t('returnStayPlan.memberPill.title')" @click="openReturnStayDetail(plan)">
            <Tag :severity="plan.status === 'ACTIVE' ? 'success' : 'info'" :value="plan.status === 'ACTIVE' ? $t(`returnStayPlan.status.${plan.planType}`) : `${plan.startDate}–${plan.endDate}`" />
          </button>
        </div>
      </template>
    </Column>
    <Column v-if="canChangeRole || canRemove || canAssignPermissionGroups" :header="$t('member.columns.actions')" style="min-width: 140px">
      <template #body="{ data }">
        <div class="flex gap-1">
          <Button
            v-if="canAssignPermissionGroups"
            icon="pi pi-shield"
            text
            rounded
            size="small"
            :aria-label="t('teamAffiliations.member_menu.permission_groups_aria', { name: data.displayName })"
            :title="t('teamAffiliations.member_menu.permission_groups')"
            :data-testid="`member-permission-groups-${data.userId}`"
            :disabled="permissionGroupsBusy || rowBlocked(data.userId)"
            @click="emit('assignPermissionGroups', { userId: data.userId, displayName: data.displayName, roleName: data.roleName, permissionGroups: data.permissionGroups, listPage: loadedPage })"
          />
          <Button
            v-if="canRemove && !operationLocked(data)"
            icon="pi pi-trash"
            severity="danger"
            text
            rounded
            size="small"
            :aria-label="$t('member.removeAria', { name: data.displayName })"
            :data-testid="`member-remove-${data.userId}`"
            :disabled="removingMemberId !== null || rowBlocked(data.userId)"
            :loading="removingMemberId === data.userId"
            @click="onRemoveMember(data.userId, data.displayName)"
          />
        </div>
      </template>
    </Column>
    <template #empty>
      <div v-if="!loadFailed && !loading" class="p-4 text-center text-surface-500">
        {{ $t('member.empty') }}
      </div>
    </template>
  </DataTable>
  <div v-if="profileLoadError" data-testid="member-profile-load-error" class="flex items-center gap-2 text-sm text-surface-500">
    <span>{{ t('memberProfile.loadFailed') }}</span>
    <Button :label="t('memberProfile.detail.retry')" text size="small" @click="loadProfiles" />
  </div>
  <MemberProfileDetailDialog :visible="profileDetailVisible" :profile="profileDetail" @update:visible="setProfileDetailVisible" @hide="restoreProfileFocus" />
  <Dialog v-model:visible="returnStayDetailVisible" modal closable close-on-escape dismissable-mask class="return-stay-detail-dialog" :header="$t('returnStayPlan.dialog.title')" :style="{ width: 'min(34rem, calc(100vw - 2rem))' }" :breakpoints="{ '640px': '100vw' }" @show="focusReturnStayDetail">
    <dl v-if="selectedReturnStayPlan" class="grid gap-3">
      <div><dt class="text-sm text-surface-500">{{ $t('returnStayPlan.form.type') }}</dt><dd class="font-medium">{{ $t(`returnStayPlan.planType.${selectedReturnStayPlan.planType}`) }}</dd></div>
      <div><dt class="text-sm text-surface-500">{{ $t('returnStayPlan.form.prefecture') }}</dt><dd class="font-medium">{{ returnStayLocation(selectedReturnStayPlan) }}</dd></div>
      <div><dt class="text-sm text-surface-500">{{ $t('returnStayPlan.form.start') }}–{{ $t('returnStayPlan.form.end') }}</dt><dd class="font-medium">{{ selectedReturnStayPlan.startDate }}–{{ selectedReturnStayPlan.endDate }}</dd></div>
      <button ref="returnStayDetailFocus" type="button" class="justify-self-end rounded px-3 py-2 text-sm focus:outline-none focus:ring-2 focus:ring-primary" @click="returnStayDetailVisible = false">{{ $t('returnStayPlan.dialog.close') }}</button>
    </dl>
  </Dialog>
</template>

<style scoped>
@media (max-width: 640px) {
  :global(.return-stay-detail-dialog) {
    width: 100vw !important;
    height: 100vh !important;
    max-height: none !important;
    margin: 0 !important;
  }
}
</style>
