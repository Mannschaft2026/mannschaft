<script setup lang="ts">
import { useOrganizationApi } from '~/composables/useOrganizationApi'
import { useTeamMembers, type TeamPermissionGroup } from '~/composables/team/useTeamMembers'
import { MANAGE_ORG_AFFILIATION } from '~/utils/teamAffiliationAccess'
import { useConsistentViewFetch } from '~/composables/useConsistentViewFetch'
import type { ExtendedScopeView, Viewed } from '~/composables/useExtendedScopeView'
import { groupListScopes, confirmAdopted, pendingScopeWrites, subscribeScopeWrites, nextLoadTick, StaleBaselineError, ViewMismatchError, useInputRegistration, useViewWriteOperations, viewTargetKeys, usePageFlight, useSavingDialog, type ViewScope, type ViewTargetKey, type ReloadResult } from '~/composables/useViewWriteOperations'
import PermissionGroupContent from '~/components/team/PermissionGroupContent.vue'
import TeamDialogLoadError from '~/components/team/TeamDialogLoadError.vue'
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import { memberWriteBusy, type MemberRow } from '~/composables/useMemberRowWrites'
import { useGenerationActivity, useLatestRequest, liveRequest } from '~/composables/useGenerationActivity'
import { isReadableFingerprint, permissionGroupFingerprint } from '~/utils/permissionGroupFingerprint'
import { isTransientLoadError, isScopeNotFound } from '~/utils/loadError'
import { joinFetches } from '~/utils/joinFetches'
import { useConsentBasis } from '~/composables/useConsentBasis'
import { assignmentKey, classifyGroupStaleness, classifyStaleness, STALE_MESSAGE_KEYS, withoutGroups, type Staleness } from '~/utils/classifyStaleBaseline'

/**
 * F01.2.1 8-D — メンバー一覧の操作メニュー「権限グループ」ダイアログ（設計書 §3.2・AC-P03〜P05）。
 *
 * 対象スコープの管理権限と管理レンズを確認して親（members）が開く。BE の PUT
 * （/teams/{slug}/members/{userId}/permission-groups）は割当の全置換なので、メンバー一覧が返す現在の割当
 * （permissionGroups）でチェック状態を初期化し、追加・削除の差分を見せてから保存する。
 * 既存の割当を黙って消さない。全部外すと空配列で保存する（AC-P05）。
 * 現在の割当が分からない（permissionGroups が無い）ときは、置き換えで既存を消さないよう保存させない。
 *
 * BE は割当の追加・外し・差し替えを、権限名を問わずスコープの ADMIN 本人（SYSTEM_ADMIN 不可）だけに許す
 * （CMP-261211-1354）。割当できない操作者には、全グループを読み取り専用で出して理由を表示し、保存させない。
 * 権限名の一覧は持たない（新しい権限で判定が漏れないように）。
 *
 * 陣 A4-7 T8a: 閉鎖中の範囲外を含むグループ（`restrictedByExtendedScope`）は新しく付けられない（付いている分は外せる）。
 * 一覧は表示版と一緒に持ち、保存に添える。保存が拒否されたときは取り直して選択を
 * 初期化する（拒否の理由を知らせる）。開閉が変わっただけの取り直しは未保存の選択を残し、使えなくなった分だけを外して知らせる。
 *
 * 開くときの文脈は、props（visible・member・スコープ）の反映がすべて終わってから固定する（監視は既定の pre。
 * sync だと visible だけが先に変わり、古い member の割当を固定してしまう）。開いている間に親が渡す割当が変わったら、
 * 未操作なら初期化し直し、操作済みなら保存を止めて読み込み直しを促す。
 */
const props = defineProps<{
  teamSlug: string
  /** スコープの数値 ID（同じメンバーの割当を書き換える画面と直列化するキーに使う）。分からないうちは保存させない。 */
  scopeId: number | null
  scopeType?: 'team' | 'organization'
  member: {
    userId: number
    displayName: string
    roleName: string
    permissionGroups?: { id: number, name: string }[] | null
    /** 親の一覧でこのメンバーが載っていたページ。割当を取り直すときはこのページだけを取る。 */
    listPage?: { page: number, size: number }
  } | null
  /** 開いている対象の行が、親の一覧から消えた（`member` は null）。操作させず、読み込み直しだけを出す。 */
  /** 親が、このダイアログに渡している情報（対象の行・操作権限）を取り直している。 */
  sourceReloading?: boolean
  targetMissing?: boolean
  /** 親の一覧の取り直しに失敗した（対象の行が消えたかは分からない）。操作させず、再試行を出す。 */
  sourceFailed?: boolean
  /** 権限グループを割り当てられる操作者か（スコープの ADMIN 本人。副管理者・SYSTEM_ADMIN 兼任者は不可）。 */
  canGrantAdminOnly: boolean
}>()

const visible = defineModel<boolean>('visible', { default: false })

const emit = defineEmits<{
  assigned: []
  /** 親の一覧の読み込み直し（対象の行が消えたとき）。 */
  reloadTarget: []
}>()

const { t, te } = useI18n()

/** メンバー自身のロールの表示名（既存の role.* キー）。グループの対象ロールは権限グループ画面と同じ targetRoleLabel（group_form.target_role_*）で出す。 */
function roleLabel(role: string | null | undefined): string {
  if (!role) return ''
  return te(`role.${role}`) ? t(`role.${role}`) : role
}
const toast = useToast()
const { error: notifyError } = useNotification()
const dismiss = useDialogDismissal()
/** 403・404 を親に知らせたか（親の取り直しのたびに読み直して知らせ直すと終わらないので、1 回にする）。 */
let deniedNotified = false
// 開いたまま取得失敗の表示にする（再試行できる）。見せていた内容と入力は捨てる。
const scopeFetch = useScopeFetch(() => {
  forgetInput()
  snapshot.value = null
  loadFailed.value = true
  if (deniedNotified) return
  deniedNotified = true
  emit('reloadTarget')
})
/** 取得を始めたスコープを、もう表示していない。 */
const leftScope = (type: 'team' | 'organization', slug: string) => () =>
  (props.scopeType ?? 'team') !== type || props.teamSlug !== slug
const featureFlags = useFeatureFlagStore()
const { fetchConsistent, disagrees } = useConsistentViewFetch()
const teamApi = useTeamMembers()
const orgApi = useOrganizationApi()

const loading = ref(false)
const loadFailed = ref(false)
const selected = ref<Set<number>>(new Set())
/** ダイアログを開いた時点の割当（差分の基準）。 */
const current = ref<Set<number>>(new Set())
const currentKnown = computed(() => Array.isArray(assigned.value) && !unknownIds.value)
const unknownIds = ref(false)
const saveFailed = ref(false)
/**
 * 同意の基準（`useConsentBasis`）。開いたときに初めて見た内容か、利用者がグループを選んだ（外した）時点の内容。
 * 取り直し（どの経路でも）は上書きしない。
 */
const consent = useConsentBasis()
/** 同意した内容と違うと言えないか（同じなら、範囲外まで見えた値を基準に残す。判定できなければ基準は替えない）。 */
function stillAgreed(group: TeamPermissionGroup): boolean {
  const seen = consent.fingerprint(group.id)
  const now = permissionGroupFingerprint(group)
  if (seen === undefined) return false
  const kind = classifyGroupStaleness(seen, group)
  if (kind === 'none') consent.confirm(group)
  if (kind !== 'unknown') return kind === 'none'
  // 内容を読めないまま選んだ分は、読めるようになったら見て選び直してもらう。今読めないだけなら判定を保留する。
  return isReadableFingerprint(seen) || !isReadableFingerprint(now)
}
/** 取り直しで内容が変わり、選んだ変更を戻したグループ。 */
const unconfirmed = ref<Set<number>>(new Set())

let requestSeq = 0
/** 最後に始めた取得の通し番号と、その完了。 */
let startedTick = 0
const requests = useLatestRequest<ReloadResult>('discarded')
const flight = usePageFlight()
const { saving, inputsLocked, dialogVisible, whileSaving } = useSavingDialog(flight, visible)
const writes = useViewWriteOperations({
  reloading: () => reloading(),
  flight,
  reloadSince: async (mark) => {
    if (startedTick <= mark) void load()
    return requests.result()
  },
  scope: () => scope(),
  // メンバー一覧（親）は古いことがあるので、保存した相手を開き直すときはここで最新の割当を取りに行く。
  reloadOnSuccess: false,
})
useInputRegistration(() => visible.value)
/**
 * 取得・保存の文脈。開始時に固定し、待った後やページ送りの途中で props を読み直さない
 * （切り替わった後の値で、別のスコープの相手を読まないため）。
 */
interface MemberContext {
  readonly scopeType: 'team' | 'organization'
  readonly teamSlug: string
  readonly userId: number
  /** 選べるグループを決める、開始時のロール。 */
  readonly roleName: string
  readonly listPage: { readonly page: number, readonly size: number }
  /** 親が渡した割当（無い・分からないときは null）。 */
  readonly source: { id: number, name: string }[] | null
  readonly lockKey: ViewTargetKey
  readonly viewScope: ViewScope
}
function memberRow(scopeType: MemberRow['scopeType'], slug: string, id: number | null, userId: number): MemberRow {
  return { scopeType, scopeIds: [slug, id], userId }
}
function scope(): ViewScope | null {
  return props.scopeId === null ? null : { type: props.scopeType ?? 'team', id: props.scopeId }
}
function currentContext(member: NonNullable<typeof props.member>, current: ViewScope): MemberContext {
  const scopeType = current.type
  return Object.freeze({
    scopeType,
    teamSlug: props.teamSlug,
    userId: member.userId,
    roleName: target.value!.roleName,
    // 指定が無ければ一覧の最初のページ（MemberTable の初期の件数）。
    listPage: Object.freeze({ ...(member.listPage ?? { page: 0, size: 20 }) }),
    source: target.value!.permissionGroups ?? null,
    lockKey: viewTargetKeys.memberAssignment(current, member.userId),
    viewScope: current,
  })
}
/** 対象の属性のうち、選択肢と判定を決めるもの。 */
interface TargetRow {
  readonly roleName: string
  readonly permissionGroups?: { id: number, name: string }[] | null
}
/**
 * 最後に成功した取得。一覧・割当・対象の行はここからだけ組み立て、取り直した値を別に持ち続けない。
 * 取得元(スコープと相手)が変われば全体を捨て、対象の行は親が行を渡し直したら(取得世代が変わったら)使わない。
 */
interface Loaded {
  /** 取得した文脈。保存はこれで行う。 */
  readonly context: MemberContext
  readonly view: ExtendedScopeView | null
  readonly groups: TeamPermissionGroup[]
  /** このダイアログで基準にする割当(親が渡した値か、取り直した行の値)。 */
  readonly assigned: { id: number, name: string }[] | null
  /** 対象の行を取り直した結果と、取り直した時点の親の取得世代。 */
  readonly read: { readonly target: Exclude<TargetRead, { kind: 'unread' }>, readonly parentGeneration: number } | null
}
const snapshot = shallowRef<Loaded | null>(null)
/** 親が対象の行を渡し直した回数(消えた・戻った・取り直した)。 */
const generation = ref(0)
watch(() => props.member, () => { generation.value++ }, { flush: 'sync' })
/**
 * 非同期の取得を始める時点の親の行を覚え、返す関数で「親がその後に行を渡し直していないか」を確かめる。親の行と
 * 突き合わせる結果(対象の行)は、状態へ書く前に必ずこれを通す。
 */
function sinceParentRow(): () => boolean {
  const started = generation.value
  return () => generation.value === started
}
const sourceKeyOf = (type: string, id: number | null, teamSlug: string, userId: number) => `${type}:${id}:${teamSlug}:${userId}`
const contextKey = (c: MemberContext) => sourceKeyOf(c.viewScope.type, c.viewScope.id, c.teamSlug, c.userId)
watch(
  () => sourceKeyOf(props.scopeType ?? 'team', props.scopeId, props.teamSlug, props.member?.userId ?? 0),
  () => { snapshot.value = null },
  { flush: 'sync' },
)
/** 対象の行の取り直し結果。親がその後に行を渡し直していれば無い。 */
const currentRead = computed(() => {
  const read = snapshot.value?.read
  return read && read.parentGeneration === generation.value ? read : null
})
/** 表示中の一覧。読み込み中・失敗の間は無い。 */
const listed = computed(() => loading.value || loadFailed.value ? null : snapshot.value)
const groups = computed(() => listed.value?.groups ?? [])
const assigned = computed(() => listed.value?.assigned ?? null)
/** 表示中の一覧の表示版。保存に添える。 */
const view = computed(() => listed.value?.view ?? null)
/** 表示と判定に使う対象(ロール・割当)。取り直した行は、親が次の行を渡すまで親の値より正とする。 */
const target = computed<TargetRow | null>(() => {
  const read = currentRead.value?.target
  return read?.kind === 'present' ? read.row : props.member
})
const keyOfRow = (row: TargetRow) => baselineOf(row.roleName, row.permissionGroups)
/** 取り直した行が親の値と違えば、親にも対象行を取り直させる(取得 1 回につき 1 回だけ呼ぶ)。 */
function notifyIfParentStale(row: TargetRow, userId: number, alreadyNotified = false) {
  const member = props.member
  if (!alreadyNotified && member?.userId === userId && keyOfRow(row) !== keyOfRow(member)) emit('reloadTarget')
}

/**
 * メンバーの現在の割当を取り直す。割当だけを取る API は無いので、親の一覧で載っていたページを 1 回だけ取る
 * （BE はページごとに所属を全件走査するので、全ページは順に取らない）。そのページに居ない・返らないときは null
 * （置き換え保存をさせない。親の一覧が更新されれば、開き直しで新しいページを取る）。
 */
/** `isSuperseded` は、この取得を使う読み込み・操作が失効したか（失効後の失敗は、画面に反映しない）。 */
async function fetchMemberRow(
  { scopeType, teamSlug, userId, listPage }: MemberContext,
  isSuperseded: () => boolean,
  marksPage?: () => boolean,
) {
  const scopeApi = scopeType === 'organization' ? orgApi : teamApi
  const res = await scopeFetch(
    () => scopeApi.getMembers(teamSlug, { page: listPage.page, size: listPage.size }),
    () => isSuperseded() || leftScope(scopeType, teamSlug)(),
    marksPage)
  return res.data.find(m => m.userId === userId) ?? null
}
/**
 * 読み込みで取り直した対象の行。取っていない（親の値を使う）・取ったが居ない（割当が返らない場合を含む。親の値は使わない）・
 * 居る、を区別する。
 */
type TargetRead =
  | { readonly kind: 'unread' }
  | { readonly kind: 'absent' }
  | { readonly kind: 'present', readonly row: TargetRow }
async function readTarget(context: MemberContext, isSuperseded: () => boolean): Promise<TargetRead> {
  const row = await fetchMemberRow(context, isSuperseded)
  return row?.permissionGroups ? { kind: 'present', row } : { kind: 'absent' }
}
/** 読み込みで取り終えた一式。整合を確かめてから、まとめて反映する。 */
interface Snapshot {
  readonly groups: TeamPermissionGroup[]
  readonly target: TargetRead
  /** 一覧の取得を始めた番号。 */
  readonly listStarted: number
}
/**
 * 表示に要るものをすべて取る。表示版は一覧のもので、整合（後の要求が無い・表示版と現在の開閉）は呼び出し側の
 * `fetchConsistent` が取り終えた後に 1 回だけ確かめ、合わなければ全体を取り直す（回数は上限つき）。
 * `needsRow` は、対象の行も取り直すとき(ロックの解除・前に行が無かった)。
 */
async function readSnapshot(context: MemberContext, needsRow: boolean, seq: number): Promise<Viewed<Snapshot>> {
  // この取得を始めた後に終わる書き込みは、完了の通知（`refreshGroupList`）が取り直す。
  const superseded = () => seq !== requestSeq
  const live = liveRequest(superseded)
  // 同じスコープの作成・複製などが進行中なら、終わってから一覧を取る。
  await live(() => pendingScopeWrites(listScopes()))
  const scopeApi = context.scopeType === 'organization' ? orgApi : teamApi
  let listStarted = 0
  const list = await live(() => {
    const pending = getGroupList(scopeApi, context.teamSlug, seq, superseded)
    listStarted = pending.tick
    return pending.response
  }) as Viewed<{ data: TeamPermissionGroup[] }>
  const groups = list.data.data
  // ロールの不一致で選べないグループがあるなら、親の行が古くないかを確かめる（古いままだと選び直せない）。
  const mismatched = groups.some(g => g.targetRole !== context.roleName)
  const target: TargetRead = needsRow || mismatched ? await live(() => readTarget(context, superseded)) : { kind: 'unread' }
  return { view: list.view, data: { groups, target, listStarted } }
}
/** 今の対象の読み込みで、グループ一覧の GET を最後に始めた通し番号。書き込みの完了より後なら、その結果で足りる。 */
let listTick = 0
function getGroupList(api: typeof teamApi | typeof orgApi, teamSlug: string, seq: number, isSuperseded: () => boolean) {
  const tick = nextLoadTick()
  // 失効した読み込みが始めた取得は、今の対象の分として数えない。
  if (seq === requestSeq) listTick = tick
  const type = api === orgApi ? 'organization' : 'team'
  const response = scopeFetch<Awaited<ReturnType<typeof api.getPermissionGroupsWithView>>>(
    () => api.getPermissionGroupsWithView(teamSlug), () => isSuperseded() || leftScope(type, teamSlug)())
  return { tick, response }
}

/**
 * `parentNotified` は、この読み込み直しを親にもう知らせたとき(同じ読み込みで二重に知らせない)。
 * `withRow` は、対象の行も必ず取るとき。
 */
/**
 * 取り直しをまたいで残す、未保存の選択。
 * 不変条件: 消すのは `releaseCarried` だけ。取り直しに成功して照合が確定した（一致・不一致）とき、利用者が捨てた・
 * 閉じたとき、書き込みの結末が確定して初期化を知らせるときに限る。前提が分からない間は「判定不能」として持ち続ける。
 */
interface Intent {
  /** 選んだ時点の前提（`baselineKey`）。違えば選択は引き継げない。 */
  readonly basis: string
  readonly add: number[]
  readonly remove: number[]
  readonly unconfirmed: number[]
}
let carried: Intent | null = null
/** 画面の選択が、分かっている割当を基準にしている（このとき退避分の正は画面の選択）。 */
let screenSelection = false
/** 送る直前の照合で見つかった食い違い（照合で止まっていなければ null）。 */
const staleness = shallowRef<Staleness | null>(null)
/** 書き込みの結末がこの取り直しを知らせ済み（外した分があっても重ねて知らせない。画面内の表示は出る）。 */
let quiet = false
function releaseCarried(_reason: 'reconciled' | 'discarded-by-user' | 'write-outcome') {
  carried = null
}
function captureIntent(): Intent | null {
  // 割当そのものの変更を表示済み（`outdated`）なら、読み込み直しは利用者が入力を捨てる操作になる。
  // 照合で止まった理由がグループの定義・削除だけか、判別できない場合は、入力を持ち越す。
  const discards = outdated.value && (staleness.value === null || staleness.value.kind === 'target')
  if (baselineKey === null || discards || !(changed.value || unconfirmed.value.size > 0)) return null
  return { basis: baselineKey, add: added.value, remove: removed.value, unconfirmed: [...unconfirmed.value] }
}
/** 利用者が入力を捨てた（閉じた・別の相手を開いた）。 */
function forgetInput() {
  releaseCarried('discarded-by-user')
  consent.clear()
  selected.value = new Set()
  current.value = new Set()
  unconfirmed.value = new Set()
  outdated.value = false
  baselineKey = null
  screenSelection = false
  staleness.value = null
}
/** 照合の結果。前提が 1 つでも分からなければ `unknown`（不一致とは扱わない）。 */
type Match = 'match' | 'mismatch' | 'unknown'
function matchBasis(intent: Intent, basisKnown: boolean, gone: ReadonlySet<number>): Match {
  // 対象の行が取れない・割当が返らない・一覧に無い割当がある間は、現在の割当が分からない。
  if (!basisKnown || unknownIds.value || baselineKey === null) return 'unknown'
  return withoutGroups(intent.basis, gone) === withoutGroups(baselineKey, gone) ? 'match' : 'mismatch'
}
/**
 * 取り直した一覧に、残せる選択を戻す。使えなくなった分は戻さず、1 回だけ知らせる。
 * 内容が変わった分は、続く `invalidateChanged` が取り消して再確認を求める。
 */
function restoreIntent(intent: Intent, latestGroups: TeamPermissionGroup[], basisKnown: boolean) {
  // 選んでいた・付いていたグループのうち、一覧から消えた分。
  const listedIds = new Set(latestGroups.map(g => g.id))
  const basisIds = (intent.basis.slice(intent.basis.lastIndexOf(':') + 1).match(/\d+/g) ?? []).map(Number)
  const removedByOthers = new Set([...basisIds, ...intent.add, ...intent.remove].filter(id => !listedIds.has(id)))
  const match = matchBasis(intent, basisKnown, removedByOthers)
  if (match === 'unknown') return
  releaseCarried('reconciled')
  if (match === 'mismatch') {
    dismiss('pruned', !quiet)
    return
  }
  const next = new Set(selected.value)
  const reverted = new Set(intent.unconfirmed.filter(id => latestGroups.some(g => g.id === id)))
  const gone = [...removedByOthers].map(id => consent.name(id) ?? String(id))
  let dropped = gone.length > 0
  // 消えた分は一度だけ知らせる（次の取り直しでは、同意の基準に残さない）。
  for (const id of removedByOthers) {
    consent.forget(id)
  }
  for (const id of [...intent.add, ...intent.remove]) {
    const group = latestGroups.find(g => g.id === id)
    const adding = intent.add.includes(id)
    if (!group) continue
    if (!stillAgreed(group)) dropped = true
    if (adding && isDisabled(group)) {
      reverted.add(id)
      dropped = true
    }
    else if (adding) next.add(id)
    else next.delete(id)
  }
  selected.value = next
  unconfirmed.value = reverted
  removedNames.value = gone
  dismiss('pruned', dropped && !quiet)
}

/**
 * `parentNotified` は、この読み込み直しを親にもう知らせたとき(同じ読み込みで二重に知らせない)。
 * `withRow` は、対象の行も必ず取るとき。
 */
function load({ parentNotified = false, withRow = false } = {}): Promise<ReloadResult> {
  // 書き込みの結末が確定した後の取り直しは、結末が理由を知らせて選択を初期化する。それ以外（送る前・応答待ちを含む）は
  // 呼び出し元によらず、未保存の選択を持ち越す（失敗・重なりで戻していない分があればそれを優先する）。
  if (saving.value && writes.outcomeSettled()) {
    releaseCarried('write-outcome')
  }
  else if (screenSelection) {
    // 画面の選択を唯一の正とする（利用者が戻した選択は、古い退避で復活させない）。
    const latestIntent = captureIntent()
    if (latestIntent) carried = latestIntent
    else releaseCarried('discarded-by-user')
  }
  quiet = writes.announcingReload() || (saving.value && writes.notifiedReload())
  startedTick = nextLoadTick()
  return requests.start(() => fetchGroups(parentNotified, withRow))
}

/** 親の一覧の更新・送る直前の照合と比べる、選択の前提（ロールと割当の中身。割当が分からなければ `?`）。 */
const baselineOf = (roleName: string, groupsOfMember: { id: number }[] | null | undefined) =>
  assignmentKey(roleName, groupsOfMember?.map(g => g.id))
/** いま基準にしている割当の中身（読み込み中は、開いたときに親が渡した値）。 */
let baselineKey: string | null = null
/** 操作した後で親の割当が変わった（保存を止める）。 */
const outdated = ref(false)

async function fetchGroups(parentNotified: boolean, withRow: boolean): Promise<ReloadResult> {
  const seq = ++requestSeq
  refreshing.cancel()
  const parentRowUnchanged = sinceParentRow()
  loading.value = true
  loadFailed.value = false
  saveFailed.value = false
  selected.value = new Set()
  current.value = new Set()
  screenSelection = false
  staleness.value = null
  unknownIds.value = false
  unconfirmed.value = new Set()
  outdated.value = false
  removedNames.value = []
  listStale.value = false
  const viewScope = scope()
  if (viewScope === null) {
    // スコープが分からないうちは、対象キーが作れないので保存させない。
    loadFailed.value = true
    loading.value = false
    return 'failed'
  }
  try {
    let context = currentContext(props.member!, viewScope)
    baselineKey = baselineOf(context.roleName, context.source)
    const superseded = () => seq !== requestSeq
    const needsRow = withRow || writes.isLocked(context.lockKey) || currentRead.value?.target.kind === 'absent'
    const result: { value: Viewed<Snapshot> | null } = { value: null }
    const fetchAll = async () => {
      result.value = await fetchConsistent(() => readSnapshot(context, needsRow, seq), superseded)
      return result.value
    }
    if (writes.isLocked(context.lockKey)) {
      // この相手の保存がまだ終わっていなければ終わりを待つ。対象の行まで含めて全部取れたときだけロックを解く。
      const released = await writes.fetchLatest(context.lockKey, async () => {
        const fetched = await fetchAll()
        // 取得の間に親が行を渡し直した結果は採用しないので、ロックも解かない。
        return fetched?.data.target.kind === 'present' && parentRowUnchanged() ? fetched : null
      }, superseded)
      if (released === undefined) return 'discarded'
    }
    else {
      await fetchAll()
    }
    const fetched = result.value
    if (!fetched) return 'discarded'
    if (seq !== requestSeq) return 'discarded'
    // 取得の間に親が行を渡し直した。どちらが新しいか分からないので、取った結果は反映せず取り直す。
    if (!parentRowUnchanged()) return load({ parentNotified, withRow: needsRow })
    const { groups: fetchedGroups, target: read } = fetched.data
    if (read.kind === 'present') context = Object.freeze({ ...context, roleName: read.row.roleName })
    // 現在の割当を全て保持し、一覧に無いIDがあれば全置換を禁止する。
    const existing = new Set(fetchedGroups.map(g => g.id))
    const basis = read.kind === 'unread'
      ? context.source
      : read.kind === 'present' ? read.row.permissionGroups ?? null : null
    snapshot.value = {
      context,
      view: fetched.view,
      groups: fetchedGroups,
      assigned: basis,
      // 今回取らなければ、前に取った行を(親が渡し直していない間は)引き継ぐ。
      read: read.kind === 'unread' ? currentRead.value : { target: read, parentGeneration: generation.value },
    }
    confirmAdopted(listScopes(), fetched.data.listStarted, fetchedGroups)
    if (read.kind === 'present') notifyIfParentStale(read.row, context.userId, parentNotified)
    baselineKey = baselineOf(context.roleName, basis)
    // 割当が分からない（null）のは「割当なし」ではない。分かるときだけ基準の選択を作る。
    const initial = basis === null ? null : new Set(basis.map(g => g.id))
    unknownIds.value = initial !== null && [...initial].some(id => !existing.has(id))
    if (initial !== null) {
      current.value = initial
      selected.value = new Set(initial)
      for (const group of fetchedGroups) {
        if (initial.has(group.id)) consent.initial(group)
      }
    }
    deniedNotified = false
    screenSelection = initial !== null && !unknownIds.value
    if (carried) restoreIntent(carried, fetchedGroups, initial !== null)
    invalidateChanged(fetchedGroups)
  }
  catch (error) {
    if (seq !== requestSeq) return 'discarded'
    console.error('[permission-groups] 権限グループの取得に失敗しました', error)
    // 取得失敗は「グループなし」に見せず、エラー表示にして保存させない。
    loadFailed.value = true
  }
  if (seq !== requestSeq) return 'discarded'
  loading.value = false
  return loadFailed.value ? 'failed' : 'applied'
}

const listScopes = () => groupListScopes(props.scopeType ?? 'team', props.scopeId, props.teamSlug)
/** 開いている間に削除され、選択から外したグループの名前。 */
const removedNames = ref<string[]>([])
let listSeq = 0
/** 後の取り直しに失敗し、表示中の一覧が古いかもしれない。 */
const listStale = ref(false)
/** 今の対象の一覧の取り直し（`refreshGroupList`）の進行。対象の読み込み直し・閉じたことで失効する。 */
const refreshing = useGenerationActivity()
/** 表示中の一覧・対象を取り直している。 */
const reloading = () => loading.value || refreshing.isActive() || !!props.sourceReloading

/**
 * 開いている間に同じスコープの書き込み（作成・複製・削除・更新）が終わったら、グループの一覧だけを取り直す。
 * 選択は残っているグループの分を保ち、消えたグループは選択と現在の割当から外して知らせる。
 */
async function refreshGroupList(mark: number) {
  if (!visible.value || !props.member) return
  await applyGroupList(mark)
}
async function applyGroupList(mark: number) {
  // 読み込み中なら終わりを待つ。
  if (loading.value && await requests.result() !== 'applied') return
  // 書き込みの完了より後に始めた取得があれば、その結果を共有して取り直さない。
  if (listTick > mark) return
  const tick = ++listSeq
  const seq = requestSeq
  const context = listed.value?.context
  const superseded = () => seq !== requestSeq || tick !== listSeq
  if (!context || superseded()) return
  const done = refreshing.begin()
  try {
    await adoptGroupList(context, seq, superseded)
  }
  finally {
    done()
  }
}
async function adoptGroupList(context: MemberContext, seq: number, superseded: () => boolean) {
  // 現在の割当に一覧に無いグループがあった場合は、守る入力が無いので最初から読み直す。
  if (!currentKnown.value) {
    void load()
    return
  }
  const scopeApi = context.scopeType === 'organization' ? orgApi : teamApi
  try {
    let started = 0
    const response = await fetchConsistent<{ data: TeamPermissionGroup[] }>(() => {
      const pending = getGroupList(scopeApi, context.teamSlug, seq, superseded)
      started = pending.tick
      return pending.response
    }, superseded)
    if (!response || superseded()) return
    listStale.value = false
    const existing = new Set(response.data.data.map(g => g.id))
    const gone = [...selected.value].filter(id => !existing.has(id)).map(groupName)
    const keep = (ids: Set<number>) => new Set([...ids].filter(id => existing.has(id)))
    selected.value = keep(selected.value)
    current.value = keep(current.value)
    unconfirmed.value = keep(unconfirmed.value)
    invalidateChanged(response.data.data)
    const previous = snapshot.value
    if (!previous) return
    const kept = previous.assigned?.filter(g => existing.has(g.id)) ?? null
    snapshot.value = { ...previous, view: response.view, groups: response.data.data, assigned: kept }
    baselineKey = baselineOf(context.roleName, kept)
    removedNames.value = [...removedNames.value, ...gone]
    confirmAdopted(listScopes(), started, response.data.data)
  }
  catch (error) {
    if (superseded()) return
    console.error('[permission-groups] 権限グループの取り直しに失敗しました', error)
    // 一覧を保つのは一時的な失敗だけ。選択は残し、読み込み直すまで保存させない。403/404 などは一覧を捨てる。
    if (!isTransientLoadError(error)) {
      snapshot.value = null
      loadFailed.value = true
    }
    else listStale.value = true
  }
}
// 入力中でも反映する（このダイアログは選択を保って取り直せる）。
subscribeScopeWrites(listScopes, mark => void refreshGroupList(mark), { whileInput: true })

/** 同意の基準と入力が、どの相手のものか。 */
let consentedFor: string | null = null
watch(
  [visible, () => props.member?.userId, () => props.teamSlug, () => props.scopeType, () => props.scopeId],
  () => {
    writes.invalidate()
    deniedNotified = false
    if (!visible.value) {
      forgetInput()
      consentedFor = null
    }
    if (visible.value && props.member) {
      // 対象の行がいったん消えて同じ相手が戻るのは、利用者の操作ではないので入力を残す。
      const key = sourceKeyOf(props.scopeType ?? 'team', props.scopeId, props.teamSlug, props.member.userId)
      if (key !== consentedFor) forgetInput()
      consentedFor = key
      void load()
    }
    else {
      requestSeq++
      refreshing.cancel()
    }
  },
  { immediate: true },
)

/**
 * 固定ページに行が無いとき（別ページへ移った等）の復旧。親の一覧を取り直せば、行が移っていれば `targetMissing` になり、
 * 同じページにあれば新しい値で初期化される。割当・グループの取り直しも行う。
 */
function reloadBoth() {
  emit('reloadTarget')
  void load({ parentNotified: true })
}

/** 親が渡す割当が基準と違えば、未操作なら初期化し直し、操作済みなら保存を止める。 */
function reconcileMember() {
  if (!visible.value || !props.member) return
  if (keyOfRow(target.value!) === baselineKey) return
  // 親の割当が分からないだけなら「変わった」とは扱わず、取り直して判定を保留する。
  const known = Array.isArray(target.value!.permissionGroups)
  if (known && !loading.value && !loadFailed.value && changed.value) outdated.value = true
  else void load()
}

// 開いたまま親が同じメンバーの値を差し替えた場合（相手の切替・開閉は上の監視が扱う）。保存中に届いた分は、
// 操作の結末（成功・失敗・失効）にかかわらず、保存が解けた時点で照合する。
watch([() => props.member, saving], ([member], [previous]) => {
  // 保存が解けただけ（親の行は同じ）なら、拒否された表示を読み直しで消さない。
  if (deniedNotified && member === previous) return
  if (member && member.userId === previous?.userId && !saving.value) reconcileMember()
})

// 親のメンバー一覧を取り直せたら、失敗したままの読み込み（残ったロックの取り直しを含む）をもう一度試す。
watch(() => props.sourceReloading === true, (now) => {
  if (!now && visible.value && props.member && !props.sourceFailed && loadFailed.value) void load()
})

watch(() => featureFlags.closureState, () => {
  if (visible.value && props.member && disagrees(view.value)) void load()
})

onBeforeUnmount(() => {
  requestSeq++
})

const groupName = (id: number) => groups.value.find(g => g.id === id)?.name ?? String(id)
const added = computed(() => [...selected.value].filter(id => !current.value.has(id)).sort((a, b) => a - b))
const removed = computed(() => [...current.value].filter(id => !selected.value.has(id)).sort((a, b) => a - b))
/** 割当できない操作者（副管理者・SYSTEM_ADMIN 兼任者）。追加・外し・差し替えとも BE は 403 なので読み取り専用にする。 */
const lockedByAssignedAdminOnly = computed(() => !props.canGrantAdminOnly)
/**
 * 対象メンバーのロールと targetRole が一致しないグループ。BE（PermissionGroupService#validateAssignmentTarget）は
 * 不一致を 404 にして保存全体を失敗させるため、選べなくする。
 */
const isRoleMismatch = (g: TeamPermissionGroup) =>
  target.value !== null && g.targetRole !== target.value.roleName
/** 不一致のまま選択に残っているグループ（保存すると BE が 404 で保存全体を失敗させる）。 */
const mismatchedSelected = computed(() => groups.value.filter(g => selected.value.has(g.id) && isRoleMismatch(g)))
/**
 * チェックボックスの無効判定。「制約に反する選択を新規に加えられない」が、既存の違反を解消する方向（外す）は常に許す:
 * 選択済みのものは（読み取り専用時を除き）外せる。外した後は再チェックできない。
 */
const isDisabled = (g: TeamPermissionGroup) =>
  lockedByAssignedAdminOnly.value
  || (!selected.value.has(g.id) && isRoleMismatch(g))
  // 閉鎖中の範囲外を含むグループは、開いた時点で付いていなければ付けられない（BE は既存の割当を残すのは許す）。
  || (g.restrictedByExtendedScope === true && !current.value.has(g.id) && !selected.value.has(g.id))
/** 割当の前提が変わった（保存を止める）ときの案内。親の行の変化だけで分かった場合は `target`。 */
const staleMessageKey = computed(() => {
  const kind = staleness.value?.kind
  return STALE_MESSAGE_KEYS.assignment[kind === undefined || kind === 'none' ? 'target' : kind]
})
/**
 * 内容を出すグループ。不変条件: 同意を記録している（開いた時点で付いていた・付けた・外した）グループと、選び直すと
 * 同意になるグループは、今の内容を画面で見られる。
 */
const showsContent = (group: TeamPermissionGroup) => consent.fingerprint(group.id) !== undefined
  || selected.value.has(group.id) || current.value.has(group.id)
  || (unconfirmed.value.has(group.id) && !isDisabled(group))
/** 利用者がいま操作できるグループか。 */
const operable = (id: number) => groups.value.some(g => g.id === id && !isDisabled(g))
/**
 * 内容が変わったグループのうち、選び直しを待って保存を止めるもの。操作して確かめられるものだけにする
 * (解消する操作が無い状態で保存を止めない)。
 */
const awaitingReconfirm = computed(() => [...unconfirmed.value].filter(operable))
/** 内容が変わって付けられなくなったグループ。戻したことを知らせるだけで、保存は止めない。 */
const droppedUnassignable = computed(() => [...unconfirmed.value].filter(id => !operable(id)))
/**
 * 本文に出すもの。優先順位はここだけで決める。復旧の操作がある状態(対象が無い・読み込み失敗・現在の割当が不明)を、
 * ほかの表示(空など)より先に評価する。
 */
const body = computed(() => {
  if (props.targetMissing) return 'target-missing'
  if (props.sourceFailed) return 'source-failed'
  if (loading.value) return 'loading'
  if (loadFailed.value) return 'load-failed'
  if (!currentKnown.value) return 'current-unknown'
  return groups.value.length === 0 ? 'empty' : 'list'
})
const showEmpty = computed(() => (body.value === 'empty' || body.value === 'current-unknown') && groups.value.length === 0)
const changed = computed(() => added.value.length > 0 || removed.value.length > 0)

/**
 * 選んでいる(付けたまま・付ける・外す)グループの内容が、同意した時点から変わっていたら、選んだ変更を取り消して
 * (今の割当に戻して)選び直してもらう。付けたままの分は外さない。
 * 付けようとしていたグループが閉鎖で新しく付けられなくなった場合も、内容が同じでも選択を外す。
 */
function invalidateChanged(latestGroups: TeamPermissionGroup[]) {
  const changedGroups = latestGroups.filter(g => (selected.value.has(g.id) || current.value.has(g.id))
    && (!stillAgreed(g)
      || (g.restrictedByExtendedScope === true && selected.value.has(g.id) && !current.value.has(g.id))))
  if (changedGroups.length === 0) return
  const next = new Set(selected.value)
  for (const { id } of changedGroups) {
    if (current.value.has(id)) next.add(id)
    else next.delete(id)
  }
  selected.value = next
  unconfirmed.value = new Set([...unconfirmed.value, ...changedGroups.map(g => g.id)])
}

function toggle(groupId: number, checked: boolean) {
  const group = groups.value.find(g => g.id === groupId)
  if (!group) return
  consent.agree(group)
  unconfirmed.value = new Set([...unconfirmed.value].filter(id => id !== groupId))
  const next = new Set(selected.value)
  if (checked) next.add(groupId)
  else next.delete(groupId)
  selected.value = next
}

/** 割当の送信可能条件（操作権限・対象の行・同じメンバーとロール）。 */
function assignmentSendable(): string | null {
  const { member } = props
  const currentScope = scope()
  if (!visible.value || !props.canGrantAdminOnly || props.targetMissing || props.sourceFailed || !member || currentScope === null) return null
  return `${viewTargetKeys.memberAssignment(currentScope, member.userId)}:${props.teamSlug}:${target.value!.roleName}`
}

/** 送る直前の照合で取った行を、その取得の元の一覧へ反映する。 */
function adoptVerifiedRow(context: MemberContext, row: TargetRow) {
  const value = snapshot.value
  if (value && contextKey(value.context) === contextKey(context)) {
    snapshot.value = { ...value, read: { target: { kind: 'present', row }, parentGeneration: generation.value } }
  }
  notifyIfParentStale(row, context.userId)
}

/** 同じメンバーの行を、ほかの操作（ロール変更・除名など）が書き換えている。 */
const rowBusy = computed(() => !saving.value && props.member
  ? memberWriteBusy(memberRow(props.scopeType ?? 'team', props.teamSlug, props.scopeId, props.member.userId))
  : null)
const rowWriting = computed(() => rowBusy.value !== null)

async function save() {
  if (!props.member || reloading() || loadFailed.value || saving.value || flight.busy || !currentKnown.value || !changed.value || outdated.value || listStale.value || awaitingReconfirm.value.length > 0 || lockedByAssignedAdminOnly.value || mismatchedSelected.value.length > 0 || rowWriting.value) return
  const context = listed.value?.context
  if (!context) return
  // 読み込んだ後に別の画面がこのメンバーの割当を書き換えていれば、取り直してから選び直させる。
  if (writes.rewrittenElsewhere(context.lockKey)) {
    void load()
    return
  }
  saveFailed.value = false
  const scopeApi = context.scopeType === 'organization' ? orgApi : teamApi
  const groupIds = [...selected.value].sort((a, b) => a - b)
  const savedView = view.value
  const started = baselineKey
  // 付ける・外すグループの、同意した内容。
  const consented = [...new Set([...selected.value, ...current.value])].map(id => [id, consent.fingerprint(id)] as const)
  const parentRowUnchanged = sinceParentRow()
  /** 照合で取り直した行のロールが違った（送らずに、その行を正にする）。 */
  let roleChanged: TargetRow | null = null
  await whileSaving(() => writes.run({
    target: context.lockKey,
    hold: 'refetch',
    effect: { kind: 'assignmentReplace', row: memberRow(context.scopeType, context.teamSlug, context.viewScope.id, context.userId) },
    // 送るグループは、画面の一覧に出ているものに限る。
    sendable: () => groupIds.every(id => groups.value.some(g => g.id === id)) ? assignmentSendable() : null,
    // 全置換なので、選択の前提（ロール・割当・選んだグループの属性）が編集を始めたままであることを送る直前に確かめる
    // （読めなければ送らない）。
    verify: async (isLapsed) => {
      // 片方の一時的な失敗で照合を終えると、後から届く 403・404 が失効扱いになる。両方を待つ。
      /** 片方が一時的に失敗した（後の 403・404 は、ページ全体の判定を親に任せる）。 */
      let broken = false
      const marksPage = () => !broken
      function noting<T>(work: Promise<T>): Promise<T> {
        return work.catch((error: unknown) => {
          broken ||= !isScopeNotFound(error)
          throw error
        })
      }
      const [row, list] = await joinFetches<[Awaited<ReturnType<typeof fetchMemberRow>>, Awaited<ReturnType<typeof scopeApi.getPermissionGroupsWithView>>]>([
        noting(fetchMemberRow(context, isLapsed, marksPage)),
        noting(scopeFetch<Awaited<ReturnType<typeof scopeApi.getPermissionGroupsWithView>>>(
          () => scopeApi.getPermissionGroupsWithView(context.teamSlug),
          () => isLapsed() || leftScope(context.scopeType, context.teamSlug)(),
          marksPage)),
      ])
      // 対象を切り替えた後は、今の対象の状態を書き換えない。
      if (isLapsed()) return
      if (list.view !== savedView) throw new ViewMismatchError()
      roleChanged = row && row.roleName !== context.roleName ? row : null
      const latestGroups = list.data.data as TeamPermissionGroup[]
      // 対象の行・割当が取れなければ一致も不一致も判定できない（`unknown`）。送らずに読み込み直しを案内する。
      staleness.value = classifyStaleness({
        target: gone => ({
          seen: started === null ? null : withoutGroups(started, gone),
          latest: row?.permissionGroups ? withoutGroups(baselineOf(row.roleName, row.permissionGroups), gone) : null,
        }),
        seenGroups: consented,
        latestGroups,
      })
      if (staleness.value.kind !== 'none') throw new StaleBaselineError(staleness.value.kind)
    },
    write: () => scopeApi.assignPermissionGroups(context.teamSlug, context.userId, groupIds, savedView),
    onSuccess: (current) => {
      toast.add({ severity: 'success', summary: t('teamAffiliations.member_menu.saved'), life: 3000 })
      emit('assigned')
      if (current) visible.value = false
    },
    onFailure: (current, error) => {
      // 失敗は残して示す（付与・剥奪できたように見せない）。閉じた後は、今の選択ではなく通知で知らせる。
      const stale = error instanceof StaleBaselineError
      // 失効した操作は知らせるだけで、何も書き換えない。
      if (!current) {
        notifyError(t(error instanceof StaleBaselineError ? STALE_MESSAGE_KEYS.assignment[error.kind] : 'teamAffiliations.member_menu.save_error'))
        return
      }
      if (roleChanged && parentRowUnchanged()) adoptVerifiedRow(context, roleChanged)
      if (stale) {
        outdated.value = true
        return
      }
      saveFailed.value = true
    },
  }))
}
</script>

<template>
  <Dialog
    v-model:visible="dialogVisible"
    modal
    :closable="!saving"
    :close-on-escape="!saving"
    :dismissable-mask="false"
    :header="t('teamAffiliations.member_menu.title', { name: member?.displayName ?? '' })"
    class="w-full max-w-lg"
  >
    <div class="space-y-3 text-sm">
      <p>{{ t('teamAffiliations.member_menu.hint') }}</p>

      <div v-if="body === 'target-missing'" class="space-y-2">
        <Message severity="warn" data-testid="pg-target-missing">
          {{ t('teamAffiliations.member_menu.target_missing') }}
        </Message>
        <Button :label="t('teamAffiliations.group_form.reload')" size="small" outlined data-testid="pg-target-reload" @click="emit('reloadTarget')" />
      </div>

      <div v-else-if="body === 'loading'" class="flex justify-center py-4">
        <ProgressSpinner style="width: 2rem; height: 2rem" />
      </div>

      <TeamDialogLoadError
        v-else-if="body === 'source-failed'"
        :message="t('member.loadFailed')"
        testid="pg-source-error"
        retry-testid="pg-source-retry"
        @retry="emit('reloadTarget')"
      />

      <TeamDialogLoadError
        v-else-if="body === 'load-failed'"
        :message="t('teamAffiliations.member_menu.load_error')"
        testid="pg-load-error"
        retry-testid="pg-retry"
        @retry="load()"
      />

      <div v-else-if="body === 'current-unknown'" class="space-y-2">
        <Message severity="warn" data-testid="pg-current-unknown">
          {{ t('teamAffiliations.member_menu.current_unknown') }}
        </Message>
        <Button :label="t('teamAffiliations.group_form.reload')" size="small" outlined data-testid="pg-unknown-reload" @click="reloadBoth" />
      </div>

      <ul v-else-if="body === 'list'" class="space-y-2">
        <li v-for="group in groups" :key="group.id">
          <label class="flex items-start gap-2">
            <Checkbox
              binary
              :model-value="selected.has(group.id)"
              :disabled="inputsLocked || isDisabled(group)"
              :data-testid="`pg-check-${group.id}`"
              @update:model-value="(v: boolean) => toggle(group.id, v)"
            />
            <span class="min-w-0">
              <span class="font-medium">{{ group.name }}</span>
              <span class="ml-2 text-xs text-surface-500">{{ targetRoleLabel(t, group.targetRole) }}</span>
              <span
                v-if="isRoleMismatch(group)"
                class="ml-2 text-xs text-amber-600"
                :data-testid="`pg-role-mismatch-${group.id}`"
              >{{ t('teamAffiliations.member_menu.role_mismatch', { role: roleLabel(target?.roleName) }) }}</span>
              <span
                v-if="group.restrictedByExtendedScope"
                class="block text-xs text-amber-600"
                :data-testid="`pg-restricted-${group.id}`"
              >{{ t('teamAffiliations.group_form.extended_scope_restricted') }}</span>
              <Tag
                v-if="group.permissions?.includes(MANAGE_ORG_AFFILIATION)"
                :value="t('teamAffiliations.permission_group_list.affiliation_mark')"
                severity="warn"
                class="ml-2 text-xs"
                :data-testid="`pg-affiliation-mark-${group.id}`"
              />
            </span>
          </label>
          <!-- 同意の対象は内容を見せる（選び直しを待つ分は、前に同意した内容との差分も） -->
          <PermissionGroupContent
            v-if="showsContent(group)"
            :group="group"
            :previous="consent.fingerprint(group.id)"
            :view="view"
            class="ml-7 mt-1"
          />
        </li>
      </ul>

      <!-- 一覧が空の案内は、復旧の案内（現在の割当が不明）を置き換えず、並べて出す -->
      <p v-if="showEmpty" class="text-surface-500" data-testid="pg-empty">
        {{ t('teamAffiliations.member_menu.empty') }}
      </p>

      <template v-if="!targetMissing">
        <Message v-if="mismatchedSelected.length > 0" severity="warn" data-testid="pg-role-mismatch-remove">
          {{ t('teamAffiliations.member_menu.role_mismatch_remove', { groups: mismatchedSelected.map(g => g.name).join(', ') }) }}
        </Message>

        <Message v-if="lockedByAssignedAdminOnly" severity="info" data-testid="pg-admin-only-locked">
          {{ t('teamAffiliations.member_menu.admin_only_locked') }}
        </Message>

        <Message v-if="awaitingReconfirm.length > 0" severity="warn" data-testid="pg-reconfirm">
          {{ t('teamAffiliations.member_menu.changed_groups', { groups: awaitingReconfirm.map(groupName).join(', ') }) }}
        </Message>
        <Message v-if="droppedUnassignable.length > 0" severity="warn" data-testid="pg-unassignable">
          {{ t('teamAffiliations.member_menu.unassignable_groups', { groups: droppedUnassignable.map(groupName).join(', ') }) }}
        </Message>

        <Message v-if="removedNames.length > 0" severity="warn" data-testid="pg-groups-removed">
          {{ t('teamAffiliations.member_menu.removed_groups', { groups: removedNames.join(', ') }) }}
        </Message>

        <div v-if="changed" class="space-y-1 rounded-lg bg-surface-50 p-2 dark:bg-surface-800" data-testid="pg-diff">
          <p v-if="added.length > 0" class="text-green-700 dark:text-green-400" data-testid="pg-diff-add">
            {{ t('teamAffiliations.member_menu.diff_add', { groups: added.map(groupName).join(', ') }) }}
          </p>
          <p v-if="removed.length > 0" class="text-red-700 dark:text-red-400" data-testid="pg-diff-remove">
            {{ t('teamAffiliations.member_menu.diff_remove', { groups: removed.map(groupName).join(', ') }) }}
          </p>
        </div>

        <TeamDialogLoadError
          v-if="listStale"
          severity="warn"
          :message="t('teamAffiliations.member_menu.load_error')"
          testid="pg-list-stale"
          retry-testid="pg-list-reload"
          @retry="refreshGroupList(nextLoadTick())"
        />

        <div v-if="outdated" class="space-y-2">
          <Message severity="warn" data-testid="pg-assigned-changed">
            {{ t(staleMessageKey) }}
          </Message>
          <Button :label="t('loadErrorState.retry')" size="small" outlined data-testid="pg-reload" @click="load()" />
        </div>

        <Message v-if="rowBusy" severity="info" data-testid="pg-assign-busy">
          {{ t(`teamAffiliations.member_write_busy.${rowBusy}`) }}
        </Message>

        <Message v-if="saveFailed" severity="error" data-testid="pg-assign-error">
          {{ t('teamAffiliations.member_menu.save_error') }}
        </Message>
      </template>
    </div>
    <template #footer>
      <Button :label="t('button.cancel')" text :disabled="saving" data-testid="pg-assign-cancel" @click="visible = false" />
      <Button
        v-if="body === 'list' && !lockedByAssignedAdminOnly"
        :label="t('teamAffiliations.member_menu.save')"
        :loading="saving"
        :disabled="refreshing.isActive() || sourceReloading || saving || flight.busy || !changed || outdated || listStale || awaitingReconfirm.length > 0 || mismatchedSelected.length > 0 || rowWriting"
        data-testid="pg-assign-submit"
        @click="save"
      />
    </template>
  </Dialog>
</template>
