<script setup lang="ts">
import {
  useAdminPermissionGroupApi,
  type AdminPermissionGroup,
  type AdminPermissionGroupBody,
} from '~/composables/useAdminPermissionGroupApi'
import type { ExtendedScopeView } from '~/composables/useExtendedScopeView'
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'
import { ViewMismatchError, StaleBaselineError,
  groupListScopes,
  providePageFlight,
  useInputRegistration,
  useSavingDialog,
  type ReloadResult,
  useViewWriteOperations,
  viewTargetKeys,
  type ViewScope,
} from '~/composables/useViewWriteOperations'
import { memberWriteBusy, type MemberRow } from '~/composables/useMemberRowWrites'
import type { MemberScope } from '~/composables/writeResync'
import { captureScope } from '~/utils/captureScope'
import { useDialogRetention, useRetainedRow } from '~/composables/useDialogRetention'
import { onUnknownCreationConfirmed, type UnknownCreation } from '~/composables/unknownCreations'
import { isFileSharingShown } from '~/constants/extendedScopeView'
import { DUPLICATE_NAME_SUFFIX, UNKNOWN_OUTCOME_KEYS } from '~/composables/writeResync'
import PermissionGroupContent from '~/components/team/PermissionGroupContent.vue'
import { useConsentBasis } from '~/composables/useConsentBasis'
import { parseIdText } from '~/utils/digitText'
import { joinFetches } from '~/utils/joinFetches'
import { classifyGroupStaleness, STALE_MESSAGE_KEYS } from '~/utils/classifyStaleBaseline'
import { LAPSED, useGenerationActivity, liveRequest, SupersededError } from '~/composables/useGenerationActivity'
import { isReadableFingerprint, permissionCountSummary, permissionGroupFingerprint } from '~/utils/permissionGroupFingerprint'
import { getLoadErrorHttpStatus } from '~/utils/loadError'

/**
 * 管理画面「権限グループ管理」（/admin/permission-groups）。対象はスコープ切替で選んだチーム／組織。
 *
 * 一覧は ADMIN・DEPUTY_ADMIN が閲覧できる（BE の GET は checkAdminOrAbove）。作成・編集・複製・割当・削除は、
 * 権限名を問わずスコープの ADMIN 本人（SYSTEM_ADMIN 不可）だけ（CMP-261211-1354。BE は checkScopeAdminOnly）。
 * 判定は BE の /me/permissions の canGrantAdminOnlyPermissions を使う。未所属・403/404（権限なし）は閲覧専用。
 * 確認の取得が通信断・5xx 等で失敗したときは権限なしに倒さず、取得失敗として理由と再試行を出し、確認できるまで操作は出さない。
 * 一覧の取得に失敗したときは空表示や切替前の一覧を出さず、表の代わりに取得失敗と再試行を出す。
 * 入口ガードが所属一覧を取得できなかったとき（通信断・5xx。スコープ切替後を含む）も本文を空白にせず、取得失敗と
 * 再試行（ガードの判定のやり直し）を出す。取れれば一覧を読み込む（ブラウザの再読み込みなしで回復する。CMP-261225-0902）。
 * スコープを切り替えたら、編集・割当ダイアログ・入力・対象・一覧を捨て、切替前に始めたカタログ取得の応答も捨てる
 * （切替前のグループへ保存したり、古い入力のまま切替先へ作成したりしない）。保存・割当・複製・削除の応答が切替後に
 * 届いても、切替先のダイアログ・一覧・通知には触れない。
 * 選べる権限は権限カタログ API（GET /api/v1/permissions）由来で、保存は BE の PermissionGroupRequest
 * （name・targetRole・permissionIds）で送る。作成・編集ダイアログはチーム・組織の画面と共通。
 *
 * 陣 A4-7 T8a: 一覧は表示版と一緒に持ち、書き込みに添える。書き込みはすべて `useViewWriteOperations` の `run` で行う
 * （同じ対象の応答を待つ間は再送しない）。閉鎖中の範囲外を含むグループは複製・割当できない。
 */
definePageMeta({ middleware: 'auth' })

const api = useApi()
const groupApi = useAdminPermissionGroupApi()
const scopeStore = useScopeStore()
const { success, error: showError } = useNotification()
const featureFlags = useFeatureFlagStore()
const { formatDate } = useDatetime()
const { t } = useI18n()
/** 一覧の件数。分からない・隠れている権限があるときは、件数を言い切らない。 */
function permissionCountLabel(group: object): string {
  const { key, count } = permissionCountSummary(group)
  return key === 'count'
    ? t('adminConsole.permissionGroups.permissionCount', { count })
    : t(`teamAffiliations.permission_group_list.${key}`, { count })
}
const { findMyAffiliation } = useMyAffiliationLookup()

// admin API は scopeType・scopeId が必須（欠落は 400）。チーム／組織スコープのときだけ呼ぶ（CMP-261123-2129）。
const apiScopeType = computed<'TEAM' | 'ORGANIZATION' | null>(() => {
  if (scopeStore.current.type === 'team') return 'TEAM'
  if (scopeStore.current.type === 'organization') return 'ORGANIZATION'
  return null
})
const apiScopeId = computed(() => {
  const value = Number(scopeStore.current.id)
  return Number.isSafeInteger(value) && value > 0 ? value : null
})
const hasValidScope = computed(() => apiScopeType.value !== null && apiScopeId.value !== null)
/** どのチーム／組織のグループを表示しているか（直前に開いたスコープで変わるため見出しに出す）。 */
const scopeLabel = computed(() => {
  if (!hasValidScope.value) return ''
  const key = apiScopeType.value === 'TEAM' ? 'adminConsole.permissionGroups.scopeTeam' : 'adminConsole.permissionGroups.scopeOrganization'
  return t(key, { name: scopeStore.current.name })
})
/** hasValidScope のときだけ使う。 */
const apiScope = computed(() => ({ scopeType: apiScopeType.value!, scopeId: apiScopeId.value! }))

// 入口ガード: 対象スコープの ADMIN / DEPUTY_ADMIN（BE の checkAdminOrAbove と同じ。CMP-261121-2127）。
// 所属一覧の取得失敗はページ内に失敗と再試行を出すので、ガードのトーストは重ねない（CMP-261225-0902）。
const { ready, loadError: guardLoadError, retry: retryGuard } = useAdminScopeGuard('DEPUTY_ADMIN', undefined, { silentLoadError: true })
/** 入口ガードの再試行の進行。スコープの切り替えで失効する。 */
const guardRetry = useGenerationActivity()
const retryingGuard = computed(() => guardRetry.isActive())

/**
 * 入口ガードの判定をやり直す（所属一覧の取得失敗の表示の再試行ボタン）。通れば whenAdminGuardReady で一覧を読み込む。
 * 応答待ちにスコープを切り替えたら、再試行中の表示は失効させる（切替先の一覧を失敗の表示で隠したり、切替先の
 * 再試行ボタンを読み込み中のまま止めたりしない）。ガード側は古い判定の結果を通し番号で捨てる。
 */
async function retryGuardCheck() {
  const attempt = guardRetry.begin()
  try {
    await retryGuard()
  }
  finally {
    attempt()
  }
}

function listScopes(): string[] {
  if (!apiScopeType.value) return []
  return groupListScopes(apiScopeType.value === 'TEAM' ? 'team' : 'organization', apiScopeId.value)
}

/**
 * 操作可否の確認状態。editable: スコープの ADMIN 本人／readonly: 未所属・権限なし／failed: 確認の取得に失敗／
 * checking: 確認中。操作は editable のときだけ出す。
 */
type EditableState = 'checking' | 'editable' | 'readonly' | 'failed'
type ResolvedEditable = { scope: string, state: Exclude<EditableState, 'checking'> }
const scopeKey = () => `${apiScopeType.value}:${apiScopeId.value}`

const dismiss = useDialogDismissal()

/** 操作可否の再確認の進行。一覧の取得とスコープの切り替えで失効する。 */
const editableRetry = useGenerationActivity()

/** 一覧と操作可否は、同じ取り直しで揃える（権限が変わった後に古い操作を出し続けない）。 */
async function fetchGroupsWithEditable(isSuperseded: () => boolean, onLost: () => void) {
  const scope = scopeKey()
  // 一覧の取得は操作可否も取り直す。先に始めた再確認は役目を引き継がれたので失効させる（進行中の表示も解く）。
  editableRetry.cancel()
  const [response, state] = await joinFetches<[Awaited<ReturnType<typeof groupApi.getPermissionGroupsWithView>>, Exclude<EditableState, 'checking'>]>(
    [groupApi.getPermissionGroupsWithView(apiScope.value), resolveEditable(isSuperseded)],
    value => value === 'readonly', onLost)
  return { view: response.view, data: { data: response.data.data, extra: { scope, state } } }
}

const {
  groups,
  extra: resolvedEditable,
  view,
  loading,
  reloading: listReloading,
  loadFailed,
  loadError,
  losses,
  generation,
  load,
  refresh,
  reloadSince,
} = usePermissionGroupList<AdminPermissionGroup, ResolvedEditable>(
  fetchGroupsWithEditable,
  // 入口ガードの判定が通るまで admin API を呼ばない。
  () => ready.value && hasValidScope.value,
  () => listScopes(),
)

const editableState = computed<EditableState>(() =>
  resolvedEditable.value?.scope === scopeKey() ? resolvedEditable.value.state : 'checking')
/** 作成・編集・複製・割当・削除を出してよいか（スコープの ADMIN 本人と確認できたときだけ true）。 */
const editable = computed(() => editableState.value === 'editable')
const retryingEditable = computed(() => editableRetry.isActive())
/** 表示中のスコープの slug（メンバーの行の鍵に使う。一覧の画面は slug で持つ）。 */
const adminSlug = ref<{ scope: string, slug: string } | null>(null)
/** 表示中のスコープの、メンバーの行の識別子（`useMemberRowWrites`）。 */
function memberScope(): MemberScope {
  return {
    scopeType: apiScopeType.value === 'TEAM' ? 'team' : 'organization',
    scopeIds: [apiScopeId.value, adminSlug.value?.scope === scopeKey() ? adminSlug.value.slug : null],
  }
}
const memberRow = (userId: number): MemberRow => ({ ...memberScope(), userId })
/**
 * 操作者が権限グループを操作できるかを BE に問い合わせる。未所属・403/404 は閲覧専用（readonly）。
 * 所属一覧・/me/permissions の取得が通信断・5xx 等で失敗したときは権限なしと区別して failed にする（握りつぶさない）。
 */
async function resolveEditable(isSuperseded: () => boolean): Promise<Exclude<EditableState, 'checking'>> {
  const live = liveRequest(isSuperseded)
  const type = apiScopeType.value === 'TEAM' ? 'team' : 'organization'
  const scope = scopeKey()
  const isSameScope = captureScope(scopeKey)
  try {
    const affiliation = await live(() => findMyAffiliation(type, String(apiScopeId.value)))
    if (!affiliation) return 'readonly'
    // 切替前の応答の slug を、切替先のものとして登録しない。
    if (!isSuperseded() && isSameScope()) adminSlug.value = { scope, slug: affiliation.slug }
    const base = type === 'team' ? 'teams' : 'organizations'
    const res = await live(() => api<{ data: { canGrantAdminOnlyPermissions?: boolean } }>(
      `/api/v1/${base}/${affiliation.slug}/me/permissions`,
    ))
    return res.data.canGrantAdminOnlyPermissions === true ? 'editable' : 'readonly'
  }
  catch (e: unknown) {
    // 失効した確認の結果は使われない。
    if (e instanceof SupersededError) return 'failed'
    const status = getLoadErrorHttpStatus(e)
    if (status === 403 || status === 404) return 'readonly'
    return 'failed'
  }
}

/** 操作可否の確認だけを取り直す（取得失敗の表示の再試行ボタン）。 */
async function retryEditable() {
  // 一覧の取得中は、その取得が操作可否も取り直す。
  if (listReloading.value) return
  // 再試行中も取得失敗の表示（と再試行ボタンの読み込み中表示）を残し、確認できるまで操作は出さない。
  const attempt = editableRetry.begin()
  try {
    const scope = scopeKey()
    const isSameScope = captureScope(scopeKey)
    const state = await resolveEditable(() => !attempt.isCurrent() || !isSameScope())
    // 後の一覧の取得・再確認に引き継がれた答えと、切り替え前のスコープの答えは反映しない。
    if (attempt.isCurrent() && isSameScope()) resolvedEditable.value = { scope, state }
  }
  finally {
    attempt()
  }
}

/** ファイル共有は範囲外。閉鎖中・開閉が未取得や取得失敗のときは選択肢を出さない。 */
const fileOptionsAvailable = computed(() => isFileSharingShown(featureFlags.closureState, view.value))

const showAssignDialog = ref(false)
/**
 * 割当の対象の、開いたときに見せた内容（同意の比較基準と対象の ID）。画面に「今の内容」として出さない
 * （出すのは一覧から ID で引く `selectedGroup`）。
 */
const assignSeen = shallowRef<AdminPermissionGroup | null>(null)
/**
 * 割当先の入力欄の中身。打ち込んだ途中（確定前）の値まで含むので、「入力があるか」はこれで判定する（値の確定が
 * blur・Enter まで遅れる部品は使わない）。
 */
const assignInput = ref('')
/** 入力が利用者 ID（半角・全角の数字だけ）として読めるときの値。 */
const assignUserId = computed<number | null>({
  get: () => parseIdText(assignInput.value),
  set: (value) => { assignInput.value = value === null ? '' : String(value) },
})
/** 打ち込んだ内容が ID として読めない（理由を出して、送らせない）。 */
const assignInputInvalid = computed(() => assignInput.value !== '' && assignUserId.value === null)
/** 割当の対象の今の内容を確かめられていない（照合で判定できなかった）。 */
const assignUnverified = ref(false)

const showForm = ref(false)
const editingId = ref<number | null>(null)
/** 一覧や操作可否を一時的に確かめられない間は、ダイアログを隠して入力を保つ。 */
const interrupted = useDialogRetention({
  loadFailed,
  loadError,
  losses,
  grant: () => (editableState.value === 'checking' ? undefined : editableState.value),
  generation,
  // この画面は取得の失敗を「見つかりません」にしないので、403/404 の表示も一覧の失敗の区画が担う。
  onLost: (explained) => {
    if (!explained) {
      dismiss('forbidden', showForm.value, closeForm)
      dismiss('forbidden', showAssignDialog.value, closeAssign)
    }
    closeForm()
    closeAssign()
  },
  onConfirmed: () => {
    if (editingId.value !== null && !groups.value.some(row => row.id === editingId.value)) dismiss('gone', showForm.value, closeForm)
    reconcileAssignGroup()
  },
})
const editingGroup = useRetainedRow(() => groups.value, editingId, interrupted)
/**
 * 割当の対象の今の内容（名前・権限・対象ロール）。表示はどの分岐でもここから出し、写しを持たない。
 */
const selectedGroup = useRetainedRow(() => groups.value, computed(() => assignSeen.value?.id ?? null), interrupted)

function closeForm() {
  showForm.value = false
  editingId.value = null
}
function openCreate() {
  if (!editable.value || flight.busy) return
  editingId.value = null
  showForm.value = true
}
function openEdit(group: { id: number }) {
  if (!editable.value || flight.busy) return
  editingId.value = group.id
  if (editingGroup.value) showForm.value = true
}
function submitForm(groupId: number | null, body: AdminPermissionGroupBody, formView: ExtendedScopeView | null) {
  return groupId === null
    ? groupApi.createPermissionGroup(apiScope.value, body, formView)
    : groupApi.updatePermissionGroup(groupId, body, formView)
}
/** 保存の成功。閉じた・スコープを切り替えた後は、ダイアログが知らせないので呼ばれない。 */
function onSaved() {
  success(t('adminConsole.permissionGroups.saved'))
  void load()
}

/** 今の一覧に表示している行（見た内容の基準）。 */
const shownRow = (group: AdminPermissionGroup) => groups.value.find(row => row.id === group.id) ?? group

function openAssign(group: AdminPermissionGroup) {
  if (!editable.value || flight.busy) return
  // 画面の行の内容を、見た内容として持つ。
  assignSeen.value = shownRow(group)
  assignUnverified.value = false
  assignUserId.value = null
  showAssignDialog.value = true
}

function closeAssign() {
  showAssignDialog.value = false
  assignSeen.value = null
  assignUserId.value = null
  assignUnverified.value = false
}

/**
 * 一覧を取り直すとき、割当の入力があれば残す（対象の確認は取り直した後の `generation` の監視が行う）。
 * 未入力と保存の途中は閉じる。
 */
let closingForReload = false
watch(loading, (now) => {
  if (!now) return
  closingForReload = true
  // 書き込みの結末が確定した後の取り直しは、結末(失敗・開閉が変わった)が理由を知らせる。送る前と応答待ちの間は閉じない。
  if (saving.value) {
    if (writes.outcomeSettled()) closeAssign()
  }
  else if (!interrupted.value && !assignInput.value && !writes.announcingReload()) dismiss('reloaded', showAssignDialog.value, closeAssign)
  closingForReload = false
})

/** 割当で同意しようとして食い違ったグループの、そのとき見ていた内容（開き直したときに差分を見せる）。 */
const consent = useConsentBasis()
/** 見ていた内容と今の内容が違うと確定したら、閉じて知らせる。確かめられなければ送らせない。 */
function dismissChanged(seen: AdminPermissionGroup, found: AdminPermissionGroup, isOpen: boolean) {
  const kind = classifyGroupStaleness(permissionGroupFingerprint(seen), found)
  if (!isOpen) return
  // 開いた時点の内容が読めなかった場合は、比べる基準が無い。読めた内容を見てもらう基準にする。
  if (!isReadableFingerprint(permissionGroupFingerprint(seen)) && isReadableFingerprint(permissionGroupFingerprint(found))) {
    assignSeen.value = found
    assignUnverified.value = false
    return
  }
  assignUnverified.value = kind === 'unknown'
  if (kind !== 'target') return
  consent.agree(seen)
  dismiss('changed', true, closeAssign)
}

/** 取り直した一覧で、開いている割当の対象を確かめる。 */
function reconcileAssignGroup() {
  const seen = assignSeen.value
  if (!showAssignDialog.value || !seen) return
  const found = groups.value.find(group => group.id === seen.id)
  if (!found) dismiss('gone', true, closeAssign)
  // 割当禁止になった場合は、開いたまま理由を出す(送れない)。見た内容の基準は差し替えない。
  else if (found.restrictedByExtendedScope) return
  else dismissChanged(seen, found, true)
}

/** 割当の対象の内容を確かめられていない（照合で判定できない・開いた時点の内容が読めない）。入力は残して送らせない。 */
const assignBlocked = computed(() => assignUnverified.value
  || (!!assignSeen.value && !isReadableFingerprint(permissionGroupFingerprint(assignSeen.value))))
/** このページの単一進行。進行中は、ほかの書き込みの開始を止める。 */
const flight = providePageFlight()
/** 割当ダイアログの保存状態。 */
const { saving, inputsLocked, dialogVisible: assignDialogVisible, whileSaving } = useSavingDialog(flight, showAssignDialog)
/** 中断の間は隠す。閉じてはいないので、入力は残る。 */
const assignShown = computed({
  get: () => assignDialogVisible.value && !interrupted.value,
  set: (next: boolean) => { assignDialogVisible.value = next },
})
/** 表示中の一覧・操作可否を取り直している。 */
const reloading = computed(() => listReloading.value || retryingEditable.value)
const writes = useViewWriteOperations({
  flight,
  reloading: () => reloading.value,
  reloadSince,
  scope: () => currentScope(),
  listScopes,
})
/** hasValidScope でなければ null。 */
function currentScope(): ViewScope | null {
  if (apiScopeType.value === null || apiScopeId.value === null) return null
  return { type: apiScopeType.value === 'TEAM' ? 'team' : 'organization', id: apiScopeId.value }
}
/** 表示中のスコープのキー。操作ボタンは hasValidScope のときだけ出る。 */
const keyOf = {
  group: (groupId: number) => viewTargetKeys.group(currentScope()!, groupId),
  duplicate: (groupId: number) => viewTargetKeys.duplicate(currentScope()!, groupId),
  member: (userId: number) => viewTargetKeys.memberAssignment(currentScope()!, userId),
}
/** 同じメンバーの割当を書き換える応答を待っているか（どの画面からでも）。 */
const assignBusy = computed(() =>
  currentScope() && assignUserId.value ? memberWriteBusy(memberRow(assignUserId.value)) : null)
const assignWriting = computed(() => assignBusy.value !== null)
/** 複製の前の取り直し中のグループ（二重の複製を防ぐ）。 */
const resolving = useGenerationActivity()
/** 割当ダイアログの対象の取り直し。ダイアログを閉じた・対象が替わったら失効する。 */
const assignSync = useGenerationActivity()
/** グループ本体の書き込み中・取り直し待ちは、そのグループの割当・複製を始めさせない。 */
const groupBusy = (groupId: number) => writes.isBusy(keyOf.group(groupId)) || resolving.isActive(groupId)
/** 割当ダイアログの対象の内容が、まだ最新と確かめられていない。 */
const assignGroupPending = computed(() =>
  !!currentScope() && !!assignSeen.value && writes.isLocked(keyOf.group(assignSeen.value.id)))
/**
 * 書き込みの完了を待って一覧を取り直す（入力中は保留される取り直しを、ここで揃える）。一覧と同じ取得なので、
 * 表示版・制限・操作可否も一緒に新しくなる。
 */
async function syncAssignGroup(groupId: number) {
  const superseded = () => !showAssignDialog.value || assignSeen.value?.id !== groupId
  // 取り直しで入力中の別の作業が消えないよう、待つ間はほかの書き込みを始めさせない。
  const done = flight.start()
  let result: ReloadResult = 'discarded'
  const latest = await assignSync.until(writes.fetchLatest(keyOf.group(groupId),
    async () => (result = await refresh()) === 'applied' ? groups.value : null, superseded)).finally(() => done?.())
  // 反映できなかった取り直し（画面の破棄など）の後は、何もしない。
  if (latest === LAPSED || latest === undefined || result === 'discarded' || superseded()) return
  const found = latest?.find(group => group.id === groupId)
  const seen = assignSeen.value
  if (found && seen) {
    // 開いたときに見ていた内容が同意の基準。変わっていたら差し替えて進めず、選び直してもらう。
    // 割当禁止になった場合は、開いたまま理由を出す(送れない)。見た内容の基準は差し替えない。
    if (!found.restrictedByExtendedScope) dismissChanged(seen, found, showAssignDialog.value)
    return
  }
  if (latest !== null) {
    dismiss('gone', showAssignDialog.value, closeAssign)
    return
  }
  showError(t('adminConsole.permissionGroups.loadError'))
}
/** 一覧の行の操作の送信可能条件（操作権限・対象の行がある。`allowed` は行の追加の条件）。 */
function rowSendable(groupId: number, allowed: (group: AdminPermissionGroup) => boolean = () => true): string | null {
  const row = groups.value.find(group => group.id === groupId)
  return editable.value && row && allowed(row) ? `${scopeKey()}:${groupId}` : null
}
const unrestricted = (group: AdminPermissionGroup) => !group.restrictedByExtendedScope
/** 割当ダイアログの対象が、今の一覧で閉鎖中の割当禁止になっている。 */
const assignRestricted = computed(() =>
  selectedGroup.value?.restrictedByExtendedScope === true)
watch(() => showAssignDialog.value && assignGroupPending.value ? assignSeen.value!.id : null, (groupId) => {
  if (groupId !== null) void syncAssignGroup(groupId)
})
// 作成・編集ダイアログは自分で登録する。割当ダイアログは画面が持つので、ここで登録する。
useInputRegistration(() => showAssignDialog.value && !interrupted.value)
// ダイアログの開閉・対象の切替で、それより前の書き込みは今の画面の操作ではなくなる。
// 取り直しのために割当を閉じるのは利用者の操作ではないので、数えない（拒否を知らせられるようにする）。
watch([showForm, editingId, showAssignDialog, assignSeen, assignUserId, apiScopeType, apiScopeId], () => {
  if (closingForReload) return
  writes.invalidate()
}, { flush: 'sync' })

/** 照合の GET が 403・404。入力を捨てて、一覧と操作可否を取り直す。 */
const scopeFetch = useScopeFetch(() => {
  dismiss('forbidden', showForm.value, closeForm)
  dismiss('forbidden', showAssignDialog.value, closeAssign)
  void load()
}, { markPage: false })
/** 送る直前に、行・ダイアログで見た内容のままであることを確かめる（違えば送らない。読めなくても送らない）。 */
function verifyShown(shown: AdminPermissionGroup, shownView: ExtendedScopeView | null) {
  const seen = permissionGroupFingerprint(shown)
  const scope = apiScope.value
  const isSameScope = captureScope(scopeKey)
  return async (isLapsed: () => boolean) => {
    const latest = await scopeFetch(() => groupApi.getPermissionGroupsWithView(scope), () => isLapsed() || !isSameScope())
    if (latest.view !== shownView) throw new ViewMismatchError()
    const found = latest.data.data.find(group => group.id === shown.id)
    const kind = classifyGroupStaleness(seen, found)
    if (kind !== 'none') throw new StaleBaselineError(kind)
  }
}
/** 見た内容と違って送らなかったことを知らせて、一覧を取り直す。それ以外の失敗は `message`。 */
function onRowFailure(error: unknown, message: string) {
  if (!(error instanceof StaleBaselineError)) {
    showError(message)
    return
  }
  showError(t(STALE_MESSAGE_KEYS.group[error.kind]))
  // 判定できないだけなら、割当の入力は残して、利用者の取り直しを待つ。
  if (error.kind === 'unknown' && showAssignDialog.value) {
    assignUnverified.value = true
    return
  }
  // 理由は今知らせたので、下の取り直しで割当ダイアログをもう一度知らせて閉じない。
  closeAssign()
  void load()
}

/** 一覧を取り直してロックを解消する。見ていた内容のままなら true。違えば知らせて、見直してもらう。 */
async function resolveGroup(
  group: AdminPermissionGroup,
  rejectionOf?: (latest: AdminPermissionGroup) => string | null,
): Promise<boolean> {
  const isSameScope = captureScope(scopeKey)
  const seen = permissionGroupFingerprint(group)
  const resolved = resolving.begin(group.id)
  try {
    let result: ReloadResult = 'discarded'
    const latest = await writes.fetchLatest(keyOf.group(group.id),
      async () => (result = await refresh()) === 'applied' ? groups.value : null, () => !isSameScope() || !editable.value)
    if (latest === undefined || result === 'discarded' || !isSameScope()) return false
    if (latest === null) {
      showError(t('adminConsole.permissionGroups.loadError'))
      return false
    }
    const found = latest.find(item => item.id === group.id)
    const rejection = found && rejectionOf?.(found)
    if (rejection) {
      showError(rejection)
      return false
    }
    const kind = classifyGroupStaleness(seen, found)
    if (kind === 'none') return true
    showError(t(STALE_MESSAGE_KEYS.group[kind]))
    return false
  }
  finally {
    resolved()
  }
}

/**
 * 一覧の行の内容を使う操作（複製・削除）の入口。失敗や照合の不一致の後で未解消のロックがあれば、画面の内容が古いかも
 * しれないので、取り直して同じ内容のときだけ `operate` へ進む。
 */
async function withResolvedGroup(
  group: AdminPermissionGroup,
  operate: () => Promise<void>,
  rejectionOf?: (latest: AdminPermissionGroup) => string | null,
) {
  if (!editable.value || flight.busy) return
  if (writes.isLocked(keyOf.group(group.id))) {
    // 取り直しも進行に含める（待つ間に作成・編集を始めると、取り直しで入力が消える）。
    const done = flight.start()
    if (!done) return
    const resolved = await resolving.until(resolveGroup(group, rejectionOf)).finally(done)
    if (resolved !== true) return
  }
  await operate()
}

async function duplicateGroup(group: AdminPermissionGroup) {
  if (groupBusy(group.id)) return
  // 閉鎖中の割当禁止のグループは複製できない（BE は拒否する）。削除はできる。
  await withResolvedGroup(group, () => duplicate(group),
    latest => latest.restrictedByExtendedScope ? t('teamAffiliations.group_form.extended_scope_restricted') : null)
}

/** 反映されたか分からない複製。 */
const duplicateRecords = computed(() => writes.unknownCreations('groupDuplicate'))
/** 送信の処理がまだ終わっていない複製の記録（結末はその処理が知らせる）。 */
const settlingRecords = new Set<number>()
onUnknownCreationConfirmed(() => duplicateRecords.value, (record) => {
  if (!settlingRecords.has(record.id)) success(t('teamAffiliations.unknown_outcome.confirmed', { name: record.name }))
})

async function duplicate(group: AdminPermissionGroup) {
  const formView = view.value
  const target = keyOf.duplicate(group.id)
  // 前の複製の結果が分からないままなら、一覧を確かめてもらってからだけ送り直す。
  if (duplicateRecords.value.some(record => record.sourceId === group.id)
    && !confirm(t('teamAffiliations.unknown_outcome.duplicate_confirm', { name: group.name }))) return
  const shown = shownRow(group)
  const content = {
    name: `${shown.name}${DUPLICATE_NAME_SUFFIX}`,
    targetRole: shown.targetRole ?? '',
    permissions: shown.permissions ?? [],
    sourceId: group.id,
    knownIds: new Set(groups.value.map(item => item.id)),
  }
  /** この送信が反映されたか分からなかった場合の記録。 */
  let unknown: UnknownCreation | null = null
  await writes.run({
    target,
    hold: 'write',
    effect: { kind: 'groupDuplicate', content },
    onUnknown: (record) => {
      unknown = record
      settlingRecords.add(record.id)
    },
    sendable: () => rowSendable(group.id, unrestricted),
    verify: verifyShown(shownRow(group), formView),
    write: () => groupApi.duplicatePermissionGroup(group.id, formView),
    onSuccess: () => success(t('adminConsole.permissionGroups.duplicated')),
    onFailure: (_, error) => {
      if (unknown) settlingRecords.delete(unknown.id)
      if (unknown?.confirmed) success(t('adminConsole.permissionGroups.duplicated'))
      else onRowFailure(error, unknown ? t(UNKNOWN_OUTCOME_KEYS.groupDuplicate) : t('adminConsole.permissionGroups.duplicateError'))
    },
  })
}

async function deleteGroup(group: AdminPermissionGroup) {
  await withResolvedGroup(group, () => confirmAndDelete(group))
}

async function confirmAndDelete(group: AdminPermissionGroup) {
  const shownView = view.value
  const shown = shownRow(group)
  if (!confirm(t('adminConsole.permissionGroups.deleteConfirm', { name: group.name }))) return
  await writes.run({
    target: keyOf.group(group.id),
    hold: 'refetch',
    effect: { kind: 'groupDelete', members: memberScope() },
    sendable: () => rowSendable(group.id),
    verify: verifyShown(shown, shownView),
    write: () => groupApi.deletePermissionGroup(group.id),
    onSuccess: () => success(t('adminConsole.permissionGroups.deleted')),
    onFailure: (_, error) => onRowFailure(error, t('adminConsole.permissionGroups.deleteError')),
  })
}

async function assignToUser() {
  if (!editable.value || !assignSeen.value || !assignUserId.value || assignGroupPending.value || assignRestricted.value || assignBlocked.value || interrupted.value || flight.busy) return
  const groupId = assignSeen.value.id
  const userId = assignUserId.value
  const scope = apiScope.value
  const formView = view.value
  const shown = assignSeen.value
  await whileSaving(() => writes.run({
    target: keyOf.member(userId),
    hold: 'foreign',
    effect: { kind: 'assignmentAdd', row: memberRow(userId) },
    sendable: () => {
      const row = rowSendable(groupId, unrestricted)
      return row !== null && showAssignDialog.value && assignSeen.value?.id === groupId && assignUserId.value === userId
        ? `${row}:${userId}`
        : null
    },
    verify: verifyShown(shown, formView),
    write: () => groupApi.assignPermissionGroup(scope, groupId, userId, formView),
    onSuccess: (current) => {
      consent.forget(groupId)
      success(t('adminConsole.permissionGroups.assigned'))
      if (current) showAssignDialog.value = false
    },
    onFailure: (_, error) => {
      if (error instanceof StaleBaselineError && error.kind === 'target') consent.agree(shown)
      onRowFailure(error, t('adminConsole.permissionGroups.assignError'))
    },
  }))
}

// 操作できなくなったら、開いているダイアログと入力を捨てる(取得の失敗は画面の表示が理由になる)。
/** 送る前の取り直し（操作可否の再確認・行の取り直し）を待たない。 */
function lapsePreparations() {
  editableRetry.cancel()
  guardRetry.cancel()
  resolving.cancel()
  assignSync.cancel()
}
onBeforeUnmount(lapsePreparations)
// 操作できない間は、行の取り直しを待たない（ダイアログを閉じるかは `useDialogRetention` が決める）。
watch(editable, (now) => {
  if (!now) resolving.cancel()
})

watch([showAssignDialog, assignSeen], () => assignSync.cancel(), { flush: 'sync' })
// スコープの切替は利用者の操作なので、知らせずに閉じる(操作可否や取り直しの監視より先に閉じる)。
watch([apiScopeType, apiScopeId], () => {
  // 切替前のスコープの通信は、切替先の操作を止めない。
  lapsePreparations()
  closeForm()
  closeAssign()
}, { flush: 'sync' })
watch([apiScopeType, apiScopeId], () => {
  void load()
})
whenAdminGuardReady(ready, () => {
  void load()
})
</script>

<template>
  <div v-if="ready || guardLoadError || retryingGuard" class="mx-auto max-w-6xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader :title="t('adminConsole.permissionGroups.title')">
        <template v-if="scopeLabel" #subtitle>
          <span data-testid="permission-groups-scope-name">{{ scopeLabel }}</span>
        </template>
      </PageHeader>
      <Button
        v-if="editable && !loadFailed"
        :label="t('adminConsole.permissionGroups.create')"
        icon="pi pi-plus"
        :disabled="!hasValidScope || loading || flight.busy"
        data-testid="permission-group-create"
        @click="openCreate()"
      />
    </div>

    <PersonalScopeUnsupportedNotice v-if="!hasValidScope" />

    <Message
      v-else-if="guardLoadError || retryingGuard"
      severity="error"
      class="mb-4"
      data-testid="permission-groups-guard-error"
    >
      <div class="flex flex-wrap items-center justify-between gap-2">
        <span>{{ t('adminConsole.permissionGroups.guardLoadError') }}</span>
        <Button
          :label="t('adminConsole.permissionGroups.editableRetry')"
          icon="pi pi-refresh"
          size="small"
          severity="secondary"
          class="shrink-0 whitespace-nowrap"
          :loading="retryingGuard"
          data-testid="permission-groups-guard-retry"
          @click="retryGuardCheck"
        />
      </div>
    </Message>

    <PageLoading v-else-if="loading" />

    <Message
      v-else-if="loadFailed"
      severity="error"
      class="mb-4"
      data-testid="permission-groups-load-error"
    >
      <div class="flex flex-wrap items-center justify-between gap-2">
        <span>{{ t('adminConsole.permissionGroups.loadError') }}</span>
        <Button
          :label="t('adminConsole.permissionGroups.listRetry')"
          icon="pi pi-refresh"
          size="small"
          severity="secondary"
          class="shrink-0 whitespace-nowrap"
          data-testid="permission-groups-load-retry"
          @click="load"
        />
      </div>
    </Message>

    <template v-else>
      <Message
        v-if="editableState === 'failed'"
        severity="error"
        class="mb-4"
        data-testid="permission-groups-editable-error"
      >
        <div class="flex flex-wrap items-center justify-between gap-2">
          <span>{{ t('adminConsole.permissionGroups.editableLoadError') }}</span>
          <Button
            :label="t('adminConsole.permissionGroups.editableRetry')"
            icon="pi pi-refresh"
            size="small"
            severity="secondary"
            class="shrink-0 whitespace-nowrap"
            :loading="retryingEditable"
            data-testid="permission-groups-editable-retry"
            @click="retryEditable"
          />
        </div>
      </Message>
      <Message
        v-else-if="editableState === 'readonly'"
        severity="info"
        class="mb-4"
        data-testid="permission-groups-admin-only-notice"
      >
        {{ t('adminConsole.permissionGroups.adminOnlyNotice') }}
      </Message>
      <Message v-for="record in duplicateRecords" :key="record.id" severity="warn" data-testid="admin-pg-duplicate-unknown">
        <div class="flex items-center justify-between gap-2">
          <span>{{ t('teamAffiliations.unknown_outcome.duplicate_record', { name: record.name }) }}</span>
          <Button
            :label="t('teamAffiliations.unknown_outcome.dismiss')"
            size="small"
            text
            data-testid="admin-pg-duplicate-unknown-dismiss"
            @click="writes.dismissUnknownCreation(record.id)"
          />
        </div>
      </Message>
      <DataTable :value="groups" striped-rows data-key="id">
        <template #empty>
          <div class="py-8 text-center text-surface-500">{{ t('adminConsole.permissionGroups.empty') }}</div>
        </template>
        <Column field="name" :header="t('adminConsole.permissionGroups.colName')">
          <template #body="{ data }">
            <span>{{ data.name }}</span>
            <span
              v-if="data.restrictedByExtendedScope"
              class="block text-xs text-amber-600"
              :data-testid="`group-restricted-${data.id}`"
            >{{ t('teamAffiliations.group_form.extended_scope_restricted') }}</span>
          </template>
        </Column>
        <Column :header="t('adminConsole.permissionGroups.colPermissions')" style="width: 140px">
          <template #body="{ data }">
            <Tag :value="permissionCountLabel(data)" severity="info" :data-testid="`group-count-${data.id}`" />
          </template>
        </Column>
        <Column :header="t('adminConsole.permissionGroups.colCreatedAt')" style="width: 140px">
          <template #body="{ data }">
            <span class="text-sm">{{ formatDate(data.createdAt) }}</span>
          </template>
        </Column>
        <Column v-if="editable" :header="t('adminConsole.permissionGroups.colActions')" style="width: 260px">
          <template #body="{ data }">
            <div class="flex flex-wrap gap-1">
              <Button :label="t('adminConsole.permissionGroups.edit')" size="small" class="shrink-0 whitespace-nowrap" severity="info" text :disabled="flight.busy" :data-testid="`permission-group-edit-${data.id}`" @click="openEdit(data)" />
              <Button :label="t('adminConsole.permissionGroups.duplicate')" size="small" class="shrink-0 whitespace-nowrap" severity="secondary" text :loading="groupBusy(data.id)" :disabled="flight.busy || reloading || data.restrictedByExtendedScope || groupBusy(data.id) || writes.isWriting(keyOf.duplicate(data.id))" :data-testid="`permission-group-duplicate-${data.id}`" @click="duplicateGroup(data)" />
              <Button :label="t('adminConsole.permissionGroups.assign')" size="small" class="shrink-0 whitespace-nowrap" severity="success" text :loading="groupBusy(data.id)" :disabled="flight.busy || data.restrictedByExtendedScope || groupBusy(data.id)" :data-testid="`permission-group-assign-${data.id}`" @click="openAssign(data)" />
              <Button :label="t('adminConsole.permissionGroups.delete')" size="small" class="shrink-0 whitespace-nowrap" severity="danger" text :disabled="flight.busy || reloading || writes.isWriting(keyOf.group(data.id))" :data-testid="`permission-group-delete-${data.id}`" @click="deleteGroup(data)" />
            </div>
          </template>
        </Column>
      </DataTable>
    </template>

    <!-- 作成・編集ダイアログ（スコープの ADMIN 本人だけ。チーム・組織の画面と共通） -->
    <TeamPermissionGroupFormDialog
      v-if="editable || interrupted"
      v-model:visible="showForm"
      :interrupted="interrupted"
      :scope-type="apiScopeType === 'ORGANIZATION' ? 'organization' : 'team'"
      team-slug=""
      :team-id="apiScopeId"
      :member-scope-ids="memberScope().scopeIds"
      :group="editingGroup"
      :groups="groups"
      :can-grant-admin-only="editable"
      :groups-view="view"
      :groups-loading="loading"
      :groups-reloading="reloading"
      :generation="generation"
      :reload-since="reloadSince"
      :submit="submitForm"
      :fetch-groups="() => groupApi.getPermissionGroupsWithView(apiScope)"
      :hide-file-options="!fileOptionsAvailable"
      name-testid="admin-pg-name"
      @saved="onSaved"
      @reload="load"
    />

    <!-- ユーザー割り当てダイアログ（スコープの ADMIN 本人だけ） -->
    <Dialog
      v-if="editable || interrupted"
      v-model:visible="assignShown"
      :closable="!saving"
      :close-on-escape="!saving"
      :dismissable-mask="false"
      :header="t('adminConsole.permissionGroups.assignTitle', { name: selectedGroup?.name ?? '' })"
      :style="{ width: '400px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label for="admin-pg-assign-user" class="mb-1 block text-sm font-medium">{{ t('adminConsole.permissionGroups.userId') }}</label>
          <InputText id="admin-pg-assign-user" v-model="assignInput" inputmode="numeric" autocomplete="off" class="w-full" :disabled="inputsLocked" :invalid="assignInputInvalid" />
          <small v-if="assignInputInvalid" class="mt-1 block text-red-500" data-testid="admin-pg-assign-user-invalid">{{ t('adminConsole.permissionGroups.userIdInvalid') }}</small>
        </div>
        <!-- 割り当てると同意になるので、付く権限をその場で見せる -->
        <PermissionGroupContent
          v-if="selectedGroup"
          :group="selectedGroup"
          :previous="consent.fingerprint(selectedGroup.id)"
          :view="view"
        />
        <Message v-if="assignRestricted" severity="warn" data-testid="admin-pg-assign-restricted">
          {{ t('teamAffiliations.group_form.extended_scope_restricted') }}
        </Message>
        <!-- 自分の割当の送信中は、ボタンの読み込み中表示が理由になる -->
        <Message v-if="assignBusy && !saving" severity="info" data-testid="admin-pg-assign-busy">
          {{ t(`teamAffiliations.member_write_busy.${assignBusy}`) }}
        </Message>
        <div v-if="assignBlocked" class="space-y-2">
          <Message severity="warn" data-testid="admin-pg-assign-unverified">
            {{ t(STALE_MESSAGE_KEYS.group.unknown) }}
          </Message>
          <Button :label="t('teamAffiliations.group_form.reload')" size="small" outlined :disabled="saving || reloading" data-testid="admin-pg-assign-reload" @click="load" />
        </div>
        <div class="flex justify-end gap-2">
          <Button :label="t('adminConsole.permissionGroups.cancel')" severity="secondary" text :disabled="saving" data-testid="admin-pg-assign-cancel" @click="showAssignDialog = false" />
          <Button id="admin-pg-assign-submit" :label="t('adminConsole.permissionGroups.assign')" :loading="saving || assignGroupPending" :disabled="!assignUserId || reloading || assignWriting || assignGroupPending || assignRestricted || assignBlocked || flight.busy" @click="assignToUser" />
        </div>
      </div>
    </Dialog>
  </div>
</template>
