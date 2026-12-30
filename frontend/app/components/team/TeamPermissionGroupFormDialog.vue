<script setup lang="ts">
import { useOrganizationApi } from '~/composables/useOrganizationApi'
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import { usePermissionCatalogApi, type PermissionCatalogItem } from '~/composables/usePermissionCatalogApi'
import { useConsistentViewFetch } from '~/composables/useConsistentViewFetch'
import { useExtendedScopeView, type ExtendedScopeView, type Viewed } from '~/composables/useExtendedScopeView'
import PermissionGroupContent from '~/components/team/PermissionGroupContent.vue'
import { onUnknownCreationConfirmed, type UnknownCreation } from '~/composables/unknownCreations'
import { FILE_PERMISSION_NAMES } from '~/constants/extendedScopeView'
import { UNKNOWN_OUTCOME_KEYS } from '~/composables/writeResync'
import { groupListScopes, StaleBaselineError, useInputRegistration, useViewWriteOperations, ViewMismatchError, viewTargetKeys, usePageFlight, useSavingDialog, type ViewScope, type ReloadResult } from '~/composables/useViewWriteOperations'
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import type { MemberScopeIds } from '~/composables/useMemberRowWrites'
import type { MemberScope } from '~/composables/writeResync'
import TeamDialogLoadError from '~/components/team/TeamDialogLoadError.vue'
import { permissionLabel } from '~/utils/permissionLabel'
import { permissionGroupFingerprint, refreshedBaseline, sameGroupContent } from '~/utils/permissionGroupFingerprint'
import { classifyGroupStaleness, STALE_MESSAGE_KEYS, type StaleKind } from '~/utils/classifyStaleBaseline'
import { OUT_OF_SCOPE_PERMISSION_NAMES } from '~/constants/permissionExtendedScope.generated'
import { createAutoHiddenSelection } from '~/utils/autoHiddenSelection'

/**
 * F01.2.1 8-D — チーム・組織の権限グループ 作成・編集ダイアログ（設計書 §3.2・AC-P03/P04/P10）。
 *
 * チーム ADMIN 割当・管理レンズ ON のときだけ親（permission-groups）が開く。権限は権限カタログ
 * （GET /api/v1/permissions）から選ぶ。BE は権限グループの作成・更新を、含む権限を問わずスコープの ADMIN 本人
 * （SYSTEM_ADMIN 不可）だけに許す（CMP-261211-1354）。操作できない操作者（副管理者・SYSTEM_ADMIN 兼任者）には
 * 全体を読み取り専用にして保存させない（理由を表示）。
 * 保存後は成功表示に切り替え、メンバー一覧（割当の入口）への案内を出す（作成→割当の導線）。
 *
 * 陣 A4-7 T8a（表示版）: カタログは表示版と一緒に取得し、保存に添える。一覧の表示版（`groupsView`）と食い違えば
 * `reload` で両方を 1 回だけ取り直す（それでも食い違えばエラー）。保存が開閉に由来して拒否されたら `reload` し、
 * 親の取得の世代（`generation`）が進むと入力と選択を初期化する。
 *
 * 範囲外の機能の権限（BE の分類表から生成した `OUT_OF_SCOPE_PERMISSION_NAMES`）は、開放が確認できたとき以外は
 * 新しく選ばせない（カタログが返しても出さない）。グループが保持している分だけを、外せない形で出して送る。
 *
 * /admin/permission-groups も本ダイアログを使う。保存先は `submit`（admin API）に差し替え、slug が無いので
 * メンバー一覧への案内は出さない。
 */
/** 照合で比べる、グループの保存対象の値。 */
type GroupSnapshot = { id: number, name: string, targetRole?: string, permissions?: string[] }

const props = defineProps<{
  teamSlug: string
  scopeType?: 'team' | 'organization'
  /** 対象スコープの数値 ID（権限カタログの問い合わせ用）。 */
  teamId: number | null
  /** メンバー一覧が行を持つ識別子のうち、`teamId`・`teamSlug` で分からないもの（管理画面の slug）。 */
  memberScopeIds?: MemberScopeIds
  /** 編集対象。null なら新規作成。 */
  group: {
    id: number
    name: string
    targetRole?: string
    /** 無ければ未取得（「権限なし」とはみなさない）。 */
    permissions?: string[]
    retainedByExtendedScope?: string[]
    restrictedByExtendedScope?: boolean
  } | null
  /** ADMIN 専用権限を含む権限グループを作成・更新できる操作者か（チーム ADMIN 本人。SYSTEM_ADMIN 兼任者は不可）。 */
  canGrantAdminOnly: boolean
  /** 親の一覧の表示版。 */
  groupsView?: ExtendedScopeView | null
  /** 親が一覧を取り直している間は保存させない。 */
  /** 親が一覧（と操作可否）を、表示を残したまま取り直している。 */
  groupsReloading?: boolean
  groupsLoading?: boolean
  /** 親の一覧の取得の世代。 */
  generation?: number
  /** 親の一覧の取り直し（書き込みの後に使う）。 */
  reloadSince?: (mark: number) => Promise<ReloadResult>
  /** 送信直前の照合に使う一覧の取得（管理画面の API）。無ければ `scopeType`・`teamSlug` の一覧。 */
  fetchGroups?: () => Promise<Viewed<{ data: GroupSnapshot[] }>>
  /** 名前の入力欄の data-testid（管理画面は画面固有の名前にする）。 */
  nameTestid?: string
  /** 親が表示している一覧（作成の結果が分からないときに、同じ名前のグループを示す）。 */
  groups?: readonly GroupSnapshot[]
  /** 保存先の差し替え（admin API）。無ければ slug の API（チーム・組織）へ保存する。 */
  submit?: (
    groupId: number | null,
    body: { name: string, targetRole: string, permissionIds: number[] },
    view: ExtendedScopeView | null,
  ) => Promise<unknown>
  /** ファイルの権限の選択肢を出さない（選択済み＝保持している分は、送る内容に残す）。 */
  hideFileOptions?: boolean
  /** 親が一覧・操作可否を確かめられない間（一時的な失敗）。隠して入力を保ち、送らない。 */
  interrupted?: boolean
}>()

const visible = defineModel<boolean>('visible', { default: false })

const emit = defineEmits<{
  saved: []
  reload: []
}>()

const { t } = useI18n()
const { listPermissionCatalogWithView } = usePermissionCatalogApi()
const { isStale } = useConsistentViewFetch()
const { syncClosure } = useExtendedScopeView()
const dismiss = useDialogDismissal()
const scopeFetch = useScopeFetch(() => {
  dismiss('forbidden', visible.value, () => {
    visible.value = false
  })
  emit('reload')
})
/** 取得を始めたスコープを、もう表示していない。 */
function leftScope() {
  const type = props.scopeType ?? 'team'
  const id = props.teamId
  return () => (props.scopeType ?? 'team') !== type || props.teamId !== id
}
const { error: notifyError } = useNotification()
const featureFlags = useFeatureFlagStore()
const teamApi = useTeamMembers()
const orgApi = useOrganizationApi()

const catalog = ref<PermissionCatalogItem[]>([])
const loading = ref(false)
const loadFailed = ref(false)
const name = ref('')
const targetRole = ref<string>('MEMBER')
const selected = ref<Set<number>>(new Set())
const saveFailed = ref(false)
/** 作成の結果が分からないまま、利用者が送り直しを選んだ。 */
const resendAllowed = ref(false)
/** 別の場所で変わっていて送らなかった（読み直すまで保存させない）。 */
const outdated = ref(false)
/** 送らなかった理由（案内文に使う）。 */
const outdatedKind = ref<StaleKind>('target')
/** 編集を始めた時点の値（`permissionGroupFingerprint`）。 */
let baseline: string | null = null
/** 入力欄を初期化し終えてカタログを表示した（残す入力がある）。取り直しに失敗しても下りない。 */
let entered = false
const savedOk = ref(false)
/** 保存の結末が確定する前に親が取り直した。保存が解けてから反映する。 */
let deferred = false
/** 開放を確認できない間に自動で直す前の、利用者の入力。`applied` は直した後の値（利用者が変えていなければ戻せる）。 */
interface Suspended {
  readonly role: string
  readonly ids: ReadonlySet<number>
  /** 退避した時点の「自動で外れた」記録（`autoHidden`）。入力を戻すときに一緒に戻す。 */
  readonly hidden: ReadonlySet<number>
  applied: { role: string, ids: ReadonlySet<number> }
}
let suspended: Suspended | null = null
/** 入力を始めてから、一度でもカタログに出た権限（利用者が付け外しを選べたもの）。 */
let offeredIds = new Set<number>()
/**
 * 選べるかを左右する入力（表示版・対象ロール・カタログ）で自動的に選択から外れた権限（利用者が外したものではない）。
 * 閉鎖中に何を編集しても、どの理由で再び選べるようになっても、その時点で選択へ戻す（`adjustInput`）。開放版の更新は BE が合成しないので、戻さないと既存の範囲外の権限が保存で消える。
 */
const autoHidden = createAutoHiddenSelection()
/**
 * 最後の自動調整を終えた時点の対象ロール。調整の入口で今の値と違えば、利用者が対象ロールを変えた（そのロールに付与できない
 * 選択を外す。外した分も `autoHidden` に記録し、付与できるロールへ戻したら選択へ戻す）。
 */
let adjustedRole = 'MEMBER'

const roleOptions = computed(() => [
  { value: 'DEPUTY_ADMIN', label: t('teamAffiliations.group_form.target_role_deputy') },
  { value: 'MEMBER', label: t('teamAffiliations.group_form.target_role_member') },
])

let requestSeq = 0
const flight = usePageFlight()
const { saving, inputsLocked, dialogVisible, whileSaving } = useSavingDialog(flight, visible)
/** 中断（`interrupted`）の間は隠す。閉じてはいないので、入力は残る。 */
const shown = computed({
  get: () => dialogVisible.value && !props.interrupted,
  set: (next: boolean) => { dialogVisible.value = next },
})
const writes = useViewWriteOperations({
  flight,
  // 入力中の一覧・カタログ（対象と権限の選択肢）の取り直し。
  reloading: () => loading.value || !!props.groupsLoading || !!props.groupsReloading,
  reloadSince: async (mark) => {
    // 中断の間は、画面の再試行に任せる（失敗した一覧を自動で取り直し直さない）。
    if (props.interrupted) return 'failed'
    if (props.reloadSince) return props.reloadSince(mark)
    emit('reload')
    return 'applied'
  },
  scope: () => scope(),
  listScopes: () => groupListScopes(props.scopeType ?? 'team', props.teamId, props.teamSlug),
})
useInputRegistration(() => visible.value && !props.interrupted)
function scope(): ViewScope | null {
  return props.teamId === null ? null : { type: props.scopeType ?? 'team', id: props.teamId }
}
/** 同一対象ロックのキー（スコープが分からなければ null）。新規作成はスコープで 1 件（作成中に開き直しても二重に作らない）。 */
const lockKey = () => {
  const current = scope()
  if (current === null) return null
  return props.group ? viewTargetKeys.group(current, props.group.id) : viewTargetKeys.groupCreate(current)
}
/** このスコープの、反映されたか分からない作成。残る間は、開き直しても確認してからだけ作成する。 */
const unknownRecords = computed(() => props.group ? [] : writes.unknownCreations('groupCreate'))
const resendBlocked = computed(() => unknownRecords.value.length > 0 && !resendAllowed.value)
/** 取り直した一覧の、記録と同じ名前のグループ（作成されたかを確かめられるようにする）。 */
const sameNameGroups = computed(() => (props.groups ?? []).filter(item => unknownRecords.value.some(record => record.name === item.name)))
/** 後から作成を確認できたが、入力は別の内容になっている場合の、その作成の名前。 */
const confirmedName = ref<string | null>(null)
/** 今の入力が、記録の作成を送ったときの内容と同じか。 */
function inputMatches(record: UnknownCreation): boolean {
  const names = catalog.value.filter(item => selected.value.has(item.id)).map(item => item.name)
  return name.value.trim() === record.name && targetRole.value === record.targetRole
    && names.length === record.permissions.length && record.permissions.every(permission => names.includes(permission))
}
// 成功の表示に切り替えるのは、今の入力が送った内容のままのときだけ。違えば入力を残して知らせる。
onUnknownCreationConfirmed(() => unknownRecords.value, (record) => {
  if (!visible.value || savedOk.value) return
  if (inputMatches(record)) savedOk.value = true
  else confirmedName.value = record.name
})
// 確認は送信 1 回分。
watch(saving, (now) => {
  if (now) resendAllowed.value = false
}, { flush: 'sync' })

/** 表示版の食い違いで取り直しを頼んだか（取り直しは 1 回）。 */
let viewRetried = false
/** 表示中のカタログの表示版。保存に添える。 */
const catalogView = ref<ExtendedScopeView | null>(null)

/**
 * `keep` は、同じ対象の取り直し。名前・対象ロール・選択を残してカタログだけを取り直し、
 * 選べなくなった分だけを選択から外す（`reconcileSelection`）。
 */
/**
 * 入力を持ち越す取り直しで、隠れていた持ち分が初めてカタログに出たら選択に加える（利用者はまだ外すかを選んで
 * いない。加えないと、全置換の保存で消える）。加えたら true。
 */
function selectFirstShown(items: PermissionCatalogItem[]): boolean {
  const held = new Set(props.group?.permissions ?? [])
  const first = items.filter(i => !offeredIds.has(i.id))
  offeredIds = new Set([...offeredIds, ...first.map(i => i.id)])
  const added = first.filter(i => held.has(i.name) && !selected.value.has(i.id)).map(i => i.id)
  if (added.length === 0) return false
  if (suspended) {
    suspended = {
      role: suspended.role,
      ids: new Set([...suspended.ids, ...added]),
      hidden: suspended.hidden,
      applied: { role: suspended.applied.role, ids: new Set([...suspended.applied.ids, ...added]) },
    }
  }
  selected.value = new Set([...selected.value, ...added])
  return true
}

/** 編集対象の保存内容（対象ロールと権限）が分かっているか。新規作成は常に分かる。 */
const targetKnown = () => !props.group
  || (Array.isArray(props.group.permissions) && typeof props.group.targetRole === 'string')

async function init(keep = false, quiet = false) {
  const seq = ++requestSeq
  savedOk.value = false
  loadFailed.value = false
  loading.value = false
  if (!keep) {
    catalog.value = []
    catalogView.value = null
    selected.value = new Set()
    suspended = null
    autoHidden.clear()
    outdated.value = false
    baseline = null
    entered = false
  }
  // この対象の保存がまだ終わっていなければ、終わって最新の一覧を取り直すまで読み込み中にする。
  const key = lockKey()
  if (key !== null && writes.isLocked(key)) {
    loading.value = true
    // 待つ間に閉じた・対象が変わった初期化は、取り直しを始めない。取り直せた親の値（`props.group`）で初期化する。
    const reloaded = await writes.settle(key, () => seq !== requestSeq)
    await nextTick()
    if (seq !== requestSeq) return
    loading.value = false
    if (!reloaded) {
      loadFailed.value = true
      return
    }
  }
  // 分からないグループは、空や既定値とみなして編集させない（判定を保留し、取り直しを案内する）。
  if (!targetKnown()) {
    loadFailed.value = true
    loading.value = false
    return
  }
  if (!keep) {
    name.value = props.group?.name ?? ''
    baseline = props.group ? permissionGroupFingerprint(props.group) : null
    targetRole.value = props.group?.targetRole ?? 'MEMBER'
    adjustedRole = targetRole.value
  }
  if (props.teamId === null) {
    loadFailed.value = true
    return
  }
  loading.value = true
  try {
    const before = featureFlags.closureState
    const type = props.scopeType === 'organization' ? 'ORGANIZATION' : 'TEAM'
    const id = props.teamId
    const left = leftScope()
    const { data: items, view } = await scopeFetch(() => listPermissionCatalogWithView(type, id), () => seq !== requestSeq || left())
    if (seq !== requestSeq) return
    const mismatched = view !== null && !!props.groupsView && view !== props.groupsView
    // 食い違うときは親の取り直しが開閉もそろえる（ここでそろえると一覧の取り直しが二重になる）。
    if (!mismatched) await syncClosure(view)
    if (seq !== requestSeq) return
    if (mismatched || isStale(view, before)) {
      if (viewRetried) throw new Error('permission catalog view mismatch')
      viewRetried = true
      emit('reload')
      return
    }
    viewRetried = false
    // 範囲内の権限は常にあるので、0 件は異常。取得の失敗にして、入力を残したまま再試行させる。
    if (items.length === 0) throw new Error('permission catalog is empty')
    catalogView.value = view
    catalog.value = items
    if (keep) {
      const added = selectFirstShown(items)
      adjustInput(quiet)
      dismiss('heldShown', added && !quiet)
    }
    else {
      // 既存グループの権限は名前で返るので、カタログの ID に写像する。
      const names = new Set(props.group?.permissions ?? [])
      selected.value = new Set(items.filter(i => names.has(i.name)).map(i => i.id))
      offeredIds = new Set(items.map(i => i.id))
    }
    entered = true
  }
  catch (error) {
    if (seq !== requestSeq) return
    console.error('[permission-groups] 権限カタログの取得に失敗しました', error)
    // 取得失敗は「選べる権限なし」に見せず、エラー表示にして保存させない。
    catalog.value = []
    loadFailed.value = true
  }
  if (seq === requestSeq) loading.value = false
}

watch(
  [visible, () => props.group?.id, () => props.teamSlug, () => props.scopeType, () => props.teamId],
  () => {
    viewRetried = false
    // 保存の失敗の表示は、同じ対象の取り直し（`generation`）では消さない。
    saveFailed.value = false
    resendAllowed.value = false
    confirmedName.value = null
    deferred = false
    writes.invalidate()
    if (visible.value) void init()
    else requestSeq++
  },
  // 既定の pre で、visible と group の反映がそろってから初期化する（sync だと直前の group で始まる）。
  { immediate: true },
)

/** 別の場所で変わったと確定して、保存を止めている。 */
const isKnownChanged = () => outdated.value && outdatedKind.value !== 'unknown'
/**
 * 親が一覧を取り直したら、カタログも取り直す（保存済みの成功表示は残す）。対象の内容が変わっていなければ入力と選択は
 * 残す。初期化するのは、書き込みの結末が確定した後（結末が理由を知らせる）・別の場所の変更を表示済みのとき・内容が
 * 変わったとき（知らせる）だけ。送る前と応答待ちの間は何も捨てない。
 */
function applyReload({ quiet = false } = {}) {
  if (!visible.value || savedOk.value) return
  const settled = saving.value && writes.outcomeSettled()
  if (saving.value && !settled) {
    deferred = true
    return
  }
  deferred = false
  // 分からない間は「変わった」とも判定しない（入力を残して、分かってから見比べる）。
  const latest = targetKnown() && props.group ? permissionGroupFingerprint(props.group) : null
  const changedTarget = latest !== null && baseline !== null && !sameGroupContent(baseline, latest)
  if (latest !== null && baseline !== null && !changedTarget) baseline = refreshedBaseline(baseline, latest)
  // カタログを一度も取れていなければ、残す入力は無い。
  // 判定できない（`unknown`）で止めた場合は、変わったと扱わない。今の内容と一致を確かめられたら、止めるのをやめる。
  const knownChanged = isKnownChanged()
  if (outdated.value && !knownChanged && latest !== null && !changedTarget) outdated.value = false
  const keep = entered && !changedTarget && !settled && !knownChanged
  dismiss('refreshed', changedTarget && !knownChanged && !settled && !quiet)
  void init(keep, quiet)
}
watch(() => props.generation, () => applyReload({ quiet: writes.announcingReload() }))
watch(saving, (now) => {
  if (now || !deferred) return
  deferred = false
  // 照合で内容の変化が分かった場合は、入力を残して利用者の読み込み直しを待つ。
  if (!isKnownChanged()) applyReload({ quiet: writes.notifiedReload() })
})

/** 取得の失敗からの再試行。入力欄を表示済みなら、入力を残して取り直す。 */
function retry() {
  viewRetried = false
  // 対象が分からない場合は、親の一覧から取り直す（取り直せば `generation` で反映する）。
  if (!targetKnown()) emit('reload')
  else void init(entered)
}

onBeforeUnmount(() => {
  requestSeq++
})

function toggle(id: number, checked: boolean) {
  const next = new Set(selected.value)
  if (checked) next.add(id)
  else next.delete(id)
  autoHidden.userChanged(id)
  selected.value = next
}

/** 開放が確認できたか（カタログの表示版と公開フラグの両方が開放）。未確定・取得失敗は閉鎖側。 */
const extendedScopeConfirmedOpen = computed(() =>
  catalogView.value === 'OPEN' && featureFlags.closureState === 'open')
const isOutOfScopeName = (permissionName: string) => OUT_OF_SCOPE_PERMISSION_NAMES.includes(permissionName)

/**
 * 権限グループを操作できない操作者（副管理者・SYSTEM_ADMIN 兼任者）。BE は作成・更新を権限名を問わずスコープの ADMIN 本人だけに
 * 許すため（CMP-261211-1354）、全体を読み取り専用にして保存させない。
 */
const lockedByAdminOnly = computed(() => !props.canGrantAdminOnly)
/**
 * チェックボックスの無効判定。制約に反する選択（対象ロールに付与できない権限）を新規に加えることはできないが、
 * 既に選択されている不適合な権限は外せる（既存の違反を解消する方向の操作は許す）。外した後は再チェックできない。
 */
const isItemDisabled = (item: PermissionCatalogItem) =>
  lockedByAdminOnly.value
  || isRetainedByExtendedScope(item)
  || (!selected.value.has(item.id) && !roleAllows(item))

/**
 * 陣 A4-7 T3a: 範囲外機能の閉鎖中に、このグループが保持している範囲外の権限（BE の retainedByExtendedScope）。
 * 閉鎖中は外しても BE が保存済みの範囲外を合成して残す（T3b＋T11）ため、外せたと誤認させないようチェックを外せないようにして
 * 理由を出す（開放中は空）。T3b＋T11 以降の BE は閉鎖中に範囲外の名前を返さない（retainedByExtendedScope も空）ので、
 * 名前が見える場合（取り直し前の応答など）だけが対象になる。
 */
const retainedNames = computed(() => new Set([
  ...(props.group?.retainedByExtendedScope ?? []),
  ...(extendedScopeConfirmedOpen.value ? [] : (props.group?.permissions ?? []).filter(isOutOfScopeName)),
]))
const isRetainedByExtendedScope = (item: PermissionCatalogItem) =>
  retainedNames.value.has(item.name) && selected.value.has(item.id)
const hasRetainedItems = computed(() => catalog.value.some(isRetainedByExtendedScope))
/**
 * 保持対象があるグループは対象ロールを変えられない（BE は閉鎖中のロール変更を 403 にする）。
 * 変えられると下の watch が保持対象を選択から外すため、Select ごと止めて理由を出す。
 */
const roleLockedByRetained = computed(() => retainedNames.value.size > 0)

/** 閉鎖中の範囲外を含むグループ。対象ロールを変えられない（名前が応答から隠れていても BE の印で分かる）。 */
const restrictedByExtendedScope = computed(() => props.group?.restrictedByExtendedScope === true)

/** 選択中の対象ロールに付与できない権限か（課金権限は DEPUTY_ADMIN 向けのみ等。BE が 400 にする組合せ）。 */
const roleAllows = (item: PermissionCatalogItem) =>
  item.assignableTargetRoles === undefined || item.assignableTargetRoles.includes(targetRole.value)
const conflictItems = computed(() => catalog.value.filter(i => selected.value.has(i.id) && !roleAllows(i)))
const roleConflict = computed(() => conflictItems.value.length > 0)

// 対象ロールの切替えで付与できなくなった権限の除外と、付与できるロールへ戻したときの復元は `adjustInput` が行う
// （選べるかを左右する入力の監視は下の 1 つの watch にまとめる）。

/**
 * 「シフトの管理」を対象ロールがメンバーのグループに含めたとき。BE の ShiftManageAccessGate は MEMBER に MANAGE_SHIFTS が
 * 付いていても 403 にする（副管理者のグループでのみ有効）ので、効かない組合せであることを注記する（保存は止めない）。
 */
const shiftRoleNotice = computed(() =>
  targetRole.value === 'MEMBER'
  && catalog.value.some(i => i.name === 'MANAGE_SHIFTS' && selected.value.has(i.id)))

/**
 * 「カルテの管理」を対象ロールがメンバーのグループに含めたとき（CMP-261205-2113）。BE の ChartAccessAuthorizer は
 * MEMBER に MANAGE_CHARTS が付いていても 403 にする（副管理者のグループでのみ有効）ので、注記する（保存は止めない）。
 */
const chartRoleNotice = computed(() =>
  targetRole.value === 'MEMBER'
  && catalog.value.some(i => i.name === 'MANAGE_CHARTS' && selected.value.has(i.id)))

/** 担当スタッフの権限（SERVE_AS_STAFF。CMP-261216-1048）を選んでいるか。 */
const staffSelected = computed(() =>
  catalog.value.some(i => i.name === 'SERVE_AS_STAFF' && selected.value.has(i.id)))

/**
 * 対象ロールがメンバーのグループ（CMP-261216-1048）。BE の実効権限の規則では、メンバーに一致するグループが 1 つでもあると
 * メンバーの既定の権限ではなくグループの権限だけが効く（既存仕様）。権限を 1 つだけ渡すつもりで既定の権限を失わないよう注記する。
 */
const memberGroupNotice = computed(() => targetRole.value === 'MEMBER')

/** 担当スタッフの権限を副管理者向けのグループに含めたとき。副管理者は権限が無くても担当者になれる（保存は止めない）。 */
const staffDeputyNotice = computed(() =>
  props.scopeType !== 'organization' && targetRole.value === 'DEPUTY_ADMIN' && staffSelected.value)

/** 担当スタッフの権限を組織のグループに含めたとき。担当者の判定はチームの権限グループだけを見る（保存は止めない）。 */
const staffOrgNotice = computed(() => props.scopeType === 'organization' && staffSelected.value)

/** 管理画面で閉鎖中に 1 件も出さない、ファイル共有の権限（保持している分も出さず、送る内容には残る）。 */
const visibleCatalog = computed(() => catalog.value.filter(item =>
  (extendedScopeConfirmedOpen.value || !isOutOfScopeName(item.name) || retainedNames.value.has(item.name))
  && !(props.hideFileOptions && FILE_PERMISSION_NAMES.includes(item.name))))

const sameIds = (a: ReadonlySet<number>, b: ReadonlySet<number>) => a.size === b.size && [...a].every(id => b.has(id))

/**
 * 利用者の操作でない入力の自動調整（保持権限の復元・選べなくなった項目の除外・閉鎖や unknown への切替）はここだけで行う。
 * 不変条件: 調整した後の入力は、画面の操作で保存できる状態に到達できる。保持する権限があるグループは対象ロールを
 * 変えられないので、保持権限を戻すときは対象ロールも編集前の値へ戻す（戻さないと、外せない権限とロールが食い違って
 * 行き止まりになる）。開放を確認できないことは一時的なことがあるので、直す前の入力を覚え、開放を確認できて利用者が
 * 変えていなければ戻す。
 */
function adjustInput(quiet: boolean) {
  // 取得に失敗している間は照合できるカタログが無い（入力は残し、保存はさせない）。
  if (loadFailed.value) return
  const before = { role: targetRole.value, ids: selected.value }
  /** 前回の調整の後に、利用者が対象ロールを変えた。 */
  const roleChosen = before.role !== adjustedRole
  const hiddenBefore = autoHidden.hidden
  if (suspended && !(suspended.applied.role === before.role && sameIds(suspended.applied.ids, before.ids))) suspended = null
  let restored = false
  let role = before.role
  let ids: ReadonlySet<number> = before.ids
  if (suspended && extendedScopeConfirmedOpen.value) {
    ({ role, ids } = suspended)
    autoHidden.restore(suspended.hidden)
    suspended = null
    restored = true
  }
  const roleFixed = retainedNames.value.size > 0 || restrictedByExtendedScope.value
  if (props.group && roleFixed) role = props.group.targetRole ?? 'MEMBER'
  targetRole.value = role
  const held = new Set(props.group?.permissions ?? [])
  const choosable = new Map(visibleCatalog.value.map(item => [item.id, item]))
  const pruned = new Set([...ids].filter((id) => {
    const item = catalog.value.find(i => i.id === id)
    if (!item) return false
    if (held.has(item.name)) return true
    const shown = choosable.get(id)
    return !!shown && roleAllows(shown)
  }))
  for (const item of catalog.value) {
    if (held.has(item.name) && retainedNames.value.has(item.name)) pruned.add(item.id)
    // 利用者が対象ロールを変えたら、そのロールに付与できない選択を外す（持ち分でも外す。既存の不適合を開いた時点では外さない）。
    // 閉鎖中に保持される範囲外の権限は外さない（外しても BE の合成で残るので、外せたと誤認させない）。
    else if (roleChosen && role === before.role && !roleAllows(item)) pruned.delete(item.id)
  }
  // 自動で外した分を記録し、再び選べるようになった記録済みの分を戻す（利用者が外した分は記録に無いので戻らない）。
  const { ids: next, restored: shownAgain } = autoHidden.reconcile(ids, pruned, (id) => {
    const shown = choosable.get(id)
    return !!shown && roleAllows(shown)
  })
  if (shownAgain.length > 0) restored = true
  selected.value = next
  adjustedRole = role
  const roleChanged = role !== before.role
  if (!roleChanged && sameIds(next, before.ids)) return
  // 利用者のロールの変更に伴って外しただけなら、利用者の操作の結果なので知らせず、開閉の退避も作らない。
  if (roleChosen && !restored && !roleChanged) return
  if (!extendedScopeConfirmedOpen.value) {
    const applied = { role, ids: next }
    if (suspended) suspended.applied = applied
    else suspended = { ...before, hidden: hiddenBefore, applied }
  }
  dismiss(restored ? 'inputRestored' : roleChanged ? 'roleReverted' : 'pruned', !quiet)
}

// 取り直し・保存を伴わずに開閉の確認状態だけが変わった場合も、同じ調整を通す。
// 選べるかを左右する入力（開閉・対象ロール・カタログ）の変化は、すべてこの watch から `adjustInput` を通す。
watch([extendedScopeConfirmedOpen, targetRole, visibleCatalog, loading, saving, () => !!props.groupsLoading, () => !!props.groupsReloading], () => {
  if (!visible.value || !entered || savedOk.value || loading.value || saving.value || outdated.value
    || props.interrupted || props.groupsLoading || props.groupsReloading) return
  adjustInput(false)
})

/**
 * 送ってよい権限の ID。画面に出している選択肢に限る。例外は、管理画面で選択肢を出さないファイルの権限のうち、
 * グループが保持している分（外せないまま送る内容に残す）。
 */
const sendableIds = computed(() => new Set([
  ...visibleCatalog.value.map(item => item.id),
  ...(props.hideFileOptions
    ? catalog.value.filter(item => FILE_PERMISSION_NAMES.includes(item.name) && props.group?.permissions?.includes(item.name)).map(item => item.id)
    : []),
]))
const allShown = (ids: Iterable<number>) => [...ids].every(id => sendableIds.value.has(id))

const valid = computed(() => name.value.trim().length > 0 && selected.value.size > 0 && !roleConflict.value
  && allShown(selected.value))

async function save() {
  const target = lockKey()
  if (target === null || props.interrupted || props.groupsLoading || props.groupsReloading || loading.value || loadFailed.value || saving.value || flight.busy || outdated.value || !valid.value || lockedByAdminOnly.value || resendBlocked.value) return
  saveFailed.value = false
  // 送り先と内容は開始時の値で固定する。
  const scopeApi = props.scopeType === 'organization' ? orgApi : teamApi
  const { teamSlug, submit } = props
  const groupId = props.group?.id ?? null
  const view = catalogView.value
  const body = {
    name: name.value.trim(),
    targetRole: targetRole.value,
    permissionIds: [...selected.value].sort((a, b) => a - b),
  }
  const started = baseline
  const fetchGroups = props.fetchGroups ?? (() => scopeApi.getPermissionGroupsWithView(teamSlug))
  /** 更新は権限を全置換するので、編集を始めた値のままであることを送る直前に確かめる。 */
  async function verifyUnchanged(id: number, isLapsed: () => boolean) {
    const left = leftScope()
    const latest = await scopeFetch(fetchGroups, () => isLapsed() || left())
    // 表示版が違えば内容を比べられない。送るまでに開閉が戻ると BE の照合を通ってしまうので、ここで止める。
    if (latest.view !== view) throw new ViewMismatchError()
    const found = latest.data.data.find(group => group.id === id)
    // 全置換する対象そのものなので、定義の変更も消失も `target`（入力を捨てて読み込み直す）。読めなければ `unknown`。
    const kind = classifyGroupStaleness(started ?? '', found)
    if (kind !== 'none') throw new StaleBaselineError(kind)
  }
  // メンバー一覧は画面によって slug と数値 ID のどちらで行を持つかが違うので、分かるものをすべて渡す。
  const members: MemberScope = { scopeType: props.scopeType ?? 'team', scopeIds: [props.teamId, teamSlug, ...props.memberScopeIds ?? []] }
  /** この送信が反映されたか分からなかった場合の記録。 */
  let unknown: UnknownCreation | null = null
  const sentNames = catalog.value.filter(item => body.permissionIds.includes(item.id)).map(item => item.name)
  await whileSaving(() => writes.run({
    target,
    hold: 'refetch',
    effect: groupId === null
      ? { kind: 'groupCreate', content: { name: body.name, targetRole: body.targetRole, permissions: sentNames } }
      : { kind: 'groupUpdate', members },
    onUnknown: (record) => {
      unknown = record
    },
    sendable: () => visible.value && props.canGrantAdminOnly && (props.group?.id ?? null) === groupId
      && allShown(body.permissionIds)
      ? `${props.scopeType ?? 'team'}:${props.teamId}:${props.teamSlug}:${groupId ?? 'create'}`
      : null,
    verify: groupId === null ? undefined : isLapsed => verifyUnchanged(groupId, isLapsed),
    write: async () => {
      if (submit) return submit(groupId, body, view)
      return groupId === null
        ? scopeApi.createPermissionGroup(teamSlug, body, view)
        : scopeApi.updatePermissionGroup(teamSlug, groupId, body, view)
    },
    onSuccess: (current) => {
      // 閉じた・対象を切り替えた後の成功は、今の入力を書き換えず一覧にだけ反映する。
      if (!current) return
      savedOk.value = true
      emit('saved')
    },
    onFailure: (current, error) => {
      // 失敗は残して示す（作成・更新できたように見せない）。閉じた後は、今のフォームではなく通知で知らせる。
      const stale = error instanceof StaleBaselineError ? error.kind : null
      // 作成の結果が分からない場合は、失敗と言い切らない（開いていれば記録の表示が理由になる）。
      if (unknown) {
        if (!current && !unknown.confirmed) notifyError(t(UNKNOWN_OUTCOME_KEYS.groupCreate))
        return
      }
      if (!current) notifyError(t(stale ? STALE_MESSAGE_KEYS.group[stale] : 'teamAffiliations.group_form.save_error'))
      else if (stale) {
        outdated.value = true
        outdatedKind.value = stale
      }
      else saveFailed.value = true
    },
  }))
}

/** 保存ボタンは form の送信ボタンでもあるので、押したときは既定の送信を止めて 1 回だけ保存する（Enter はフォームの submit）。 */
function submitByClick(event?: Event) {
  event?.preventDefault()
  void save()
}
</script>

<template>
  <Dialog
    v-model:visible="shown"
    modal
    :closable="!saving"
    :close-on-escape="!saving"
    :dismissable-mask="false"
    :header="group ? t('teamAffiliations.group_form.edit_title') : t('teamAffiliations.group_form.create_title')"
    class="w-full max-w-lg"
  >
    <form @submit.prevent="save">
      <div v-if="savedOk" class="space-y-3 text-sm" data-testid="pf-saved">
        <Message severity="success">
          {{ t('teamAffiliations.group_form.saved') }}
        </Message>
        <p v-if="teamSlug">
          {{ t('teamAffiliations.group_form.saved_hint') }}
        </p>
        <NuxtLink
          v-if="teamSlug"
          :to="`/${scopeType === 'organization' ? 'organizations' : 'teams'}/${teamSlug}/members`"
          class="text-primary-600 hover:underline"
          data-testid="pf-go-members"
        >
          {{ t('teamAffiliations.group_form.go_members') }}
        </NuxtLink>
      </div>

      <div v-else class="space-y-3 text-sm">
        <div v-if="loading || groupsLoading" class="flex justify-center py-4">
          <ProgressSpinner style="width: 2rem; height: 2rem" />
        </div>

        <TeamDialogLoadError
          v-else-if="loadFailed"
          :message="t('teamAffiliations.group_form.load_error')"
          testid="pf-load-error"
          retry-testid="pf-retry"
          @retry="retry"
        />

        <template v-else>
          <label class="block space-y-1">
            <span class="font-medium">{{ t('teamAffiliations.group_form.name') }}</span>
            <InputText
              v-model="name"
              class="w-full"
              maxlength="100"
              :disabled="lockedByAdminOnly || inputsLocked"
              :data-testid="nameTestid ?? 'pf-name'"
            />
          </label>

          <label class="block space-y-1">
            <span class="font-medium">{{ t('teamAffiliations.group_form.target_role') }}</span>
            <Select
              v-model="targetRole"
              :options="roleOptions"
              option-label="label"
              option-value="value"
              class="w-full"
              :disabled="inputsLocked || lockedByAdminOnly || roleLockedByRetained || restrictedByExtendedScope"
              data-testid="pf-target-role"
            />
            <span class="block text-xs text-surface-500">{{ t('teamAffiliations.group_form.target_role_hint') }}</span>
            <span
              v-if="roleLockedByRetained"
              class="block text-xs text-amber-600"
              data-testid="pf-retained-role-reason"
            >{{ t('teamAffiliations.group_form.retained_role_reason') }}</span>
          </label>

          <fieldset class="space-y-2">
            <legend class="font-medium">
              {{ t('teamAffiliations.group_form.permissions') }}
            </legend>
            <label
              v-for="item in visibleCatalog"
              :key="item.id"
              class="flex items-start gap-2"
              :data-testid="`permission-option-${item.id}`"
            >
              <Checkbox
                binary
                :model-value="selected.has(item.id)"
                :disabled="inputsLocked || isItemDisabled(item)"
                :data-testid="`pf-perm-${item.id}`"
                @update:model-value="(v: boolean) => toggle(item.id, v)"
              />
              <span class="min-w-0">
                <span>{{ permissionLabel(t, item.name) }}</span>
                <span
                  v-if="!roleAllows(item)"
                  class="ml-2 text-xs text-amber-600"
                  :data-testid="`pf-role-reason-${item.id}`"
                >{{ t('teamAffiliations.group_form.role_reason') }}</span>
                <span
                  v-if="isRetainedByExtendedScope(item)"
                  class="ml-2 text-xs text-amber-600"
                  :data-testid="`pf-retained-reason-${item.id}`"
                >{{ t('teamAffiliations.group_form.retained_reason') }}</span>
              </span>
            </label>
          </fieldset>

          <Message v-if="restrictedByExtendedScope" severity="warn" data-testid="pf-extended-scope-restricted">
            {{ t('teamAffiliations.group_form.extended_scope_restricted') }}
          </Message>

          <Message v-if="hasRetainedItems" severity="info" data-testid="pf-retained-notice">
            {{ t('teamAffiliations.group_form.retained_notice') }}
          </Message>

          <Message v-if="roleConflict" severity="warn" data-testid="pf-role-conflict">
            {{ t('teamAffiliations.group_form.role_conflict') }}
          </Message>

          <Message v-if="shiftRoleNotice" severity="warn" data-testid="pf-shift-role-notice">
            {{ t('teamAffiliations.group_form.shift_role_notice') }}
          </Message>

          <Message v-if="chartRoleNotice" severity="warn" data-testid="pf-chart-role-notice">
            {{ t('teamAffiliations.group_form.chart_role_notice') }}
          </Message>

          <Message v-if="memberGroupNotice" severity="info" data-testid="pf-member-group-notice">
            <!-- 既定の権限の例は範囲外（ファイル共有）に触れるので、開放が確認できたときだけ従来の文言を出す（陣 A4-7 T13）。
                 閉鎖・未取得・取得失敗・表示版との食い違いは閉鎖用の文言（fail-closed）。 -->
            {{ extendedScopeConfirmedOpen
              ? t('teamAffiliations.group_form.member_group_notice')
              : t('teamAffiliations.group_form.member_group_notice_closed') }}
          </Message>

          <Message v-if="staffDeputyNotice" severity="info" data-testid="pf-staff-deputy-notice">
            {{ t('teamAffiliations.group_form.staff_deputy_notice') }}
          </Message>

          <Message v-if="staffOrgNotice" severity="warn" data-testid="pf-staff-org-notice">
            {{ t('teamAffiliations.group_form.staff_org_notice') }}
          </Message>

          <Message v-if="lockedByAdminOnly" severity="info" data-testid="pf-admin-only-locked">
            {{ t('teamAffiliations.group_form.admin_only_locked') }}
          </Message>

          <div v-if="outdated" class="space-y-2">
            <Message severity="warn" data-testid="pf-changed">
              {{ t(STALE_MESSAGE_KEYS.group[outdatedKind]) }}
            </Message>
            <Button :label="t('teamAffiliations.group_form.reload')" size="small" outlined data-testid="pf-reload" @click="emit('reload')" />
          </div>

          <Message v-if="confirmedName !== null" severity="info" data-testid="pf-confirmed">
            {{ t('teamAffiliations.unknown_outcome.confirmed', { name: confirmedName }) }}
          </Message>

          <div v-if="unknownRecords.length > 0" class="space-y-2" data-testid="pf-result-unknown">
            <Message severity="warn">
              {{ t(UNKNOWN_OUTCOME_KEYS.groupCreate) }}
            </Message>
            <UnknownCreationRecord
              v-for="record in unknownRecords"
              :key="record.id"
              :record="record"
              :view="groupsView ?? null"
              :label="t('teamAffiliations.unknown_outcome.record', { name: record.name })"
              dismiss-testid="pf-unknown-dismiss"
              :disabled="saving"
              data-testid="pf-unknown-record"
              @dismiss="writes.dismissUnknownCreation(record.id)"
            />
            <template v-if="sameNameGroups.length > 0">
              <p>{{ t('teamAffiliations.unknown_outcome.same_name') }}</p>
              <PermissionGroupContent v-for="item in sameNameGroups" :key="item.id" :group="item" :view="groupsView ?? null" />
            </template>
            <Button
              v-if="resendBlocked"
              :label="t('teamAffiliations.unknown_outcome.resend')"
              size="small"
              outlined
              :disabled="saving"
              data-testid="pf-resend-allow"
              @click="resendAllowed = true"
            />
          </div>

          <Message v-if="saveFailed" severity="error" data-testid="pf-error">
            {{ t('teamAffiliations.group_form.save_error') }}
          </Message>
        </template>
      </div>

      <!-- 保存ボタンは form の中に置く（Enter でも保存でき、送信ボタンとフォームが対応する） -->
      <div class="mt-4 flex justify-end gap-2">
        <Button :label="savedOk ? t('button.close') : t('button.cancel')" text :disabled="saving" data-testid="pf-cancel" @click="visible = false" />
        <Button
          v-if="!savedOk && !loading && !groupsLoading && !loadFailed && !lockedByAdminOnly"
          :label="t('teamAffiliations.group_form.save')"
          :loading="saving"
          :disabled="saving || flight.busy || groupsReloading || outdated || !valid || resendBlocked"
          data-testid="pf-submit"
          type="submit"
          @click="submitByClick"
        />
      </div>
    </form>
  </Dialog>
</template>
