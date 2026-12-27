/**
 * 表示版を添える書き込みの、応答の受け取り方（陣 A4-7 T8a。CMP-261217-2355）。権限グループの 3 画面と割当で共有する。
 *
 * - 画面の書き込みはすべて `run` で行う（開始・成功・拒否・失敗の後始末をここにまとめ、呼び忘れをなくす）。同じ対象の
 *   応答を待つ間は、もう一度送らない（ボタンは `isWriting` で止める）。
 * - 対象キーは `viewTargetKeys` だけで作る（型 `ViewTargetKey`。文字列の手組みは番人 spec が禁止する）。メンバーの割当は、
 *   どの画面からの書き換え（置き換え・1 件の追加）も `memberAssignment`（スコープ種別・スコープ ID・userId）で直列化する。
 * - 書き込みの間にスコープが切り替わったら、成功も失敗も切替先に出さない（`run` がまとめて判定する）。ダイアログを
 *   閉じただけ・対象を切り替えただけの失敗は知らせる。
 * - 全置換する書き込み（メンバーの割当・グループの更新）は、送る直前に対象の今の値を取り直し、利用者が編集を始めた値と
 *   違えば `StaleBaselineError` を投げて送らない。古い画面の状態による上書きは、出どころを問わずここで止める
 *   （ロックは書き込み中の再送と、書き込み後の古い値の表示を防ぐためのもの）。
 * - ダイアログの開閉・対象の切替で `invalidate()` する。応答が届いた時点で操作が古ければ、呼び出し側は今のフォーム・
 *   選択を書き換えない（FRONTEND_CODING_CONVENTION.md §5）。
 * - 対象キーのロック: 書き込みが終わり、最新の値を取り直すまで、同じ対象を開いたダイアログは保存させない
 *   （`isLocked` の間は `settle`／`written` で待ち、取り直した値で初期化する）。ロックはダイアログや画面を作り直しても
 *   残るよう、モジュールで持つ。別の対象は妨げない。
 * - ロックには持ち主(取り直しを担う実体)があり、持ち主が破棄されれば、どの段階でも解除する(`sweep`)。持ち主の無い印
 *   (割当画面・`foreign`)は、値を持つ画面が取り直すまで残す。
 * - ロックは、書き込みより後に取った最新の値が得られた時点で解除する（`settle`・`fetchLatest`）。取れなければ残して次に
 *   もう一度取り直す。取り直しの間に同じ対象の次の書き込みが始まっていれば、解除せず完了を待って取り直す。
 * - 書き込み・取り直しは開始時の文脈（スコープ・対象）だけで行う。待っている間に切り替わったら、今の画面も
 *   そのロックも書き換えない（切替先の値で旧い対象のロックを解除しない）。
 * - 一覧の取り直しは、画面のどれかの入力ダイアログが開いている間（`useInputRegistration`）は閉じた後に回す。
 * - 一覧を書き換える書き込みの完了は、同じスコープでマウント中の一覧へ知らせる（`subscribeScopeWrites`）。保存中に画面を
 *   離れて戻ると、古い画面は取り直せず、新しい画面の初回取得は完了前の内容でありうるため。
 * - 取り直しは「書き込みの完了より後に始まった取得」があればそれを待ち、無ければ始める（`reloadSince`）。開閉の監視が
 *   先に取り直していれば、同じ GET を重ねない。
 */
import { LAPSED, useGenerationActivity } from '~/composables/useGenerationActivity'
import { beginMemberRowWrite, beginMemberScopeWrite, memberWriteBusy, resetMemberRowWrites } from '~/composables/useMemberRowWrites'
import { WRITE_CREATES, WRITE_RESYNC, type PermissionWrite } from '~/composables/writeResync'
import { claimCreatedGroup, confirmUnknownCreations, dismissUnknownCreation, knownGroupIds, recordUnknownCreation, resetUnknownCreations, unknownCreationSession, unknownCreationsOf, type UnknownCreation } from '~/composables/unknownCreations'
import { isUnknownWriteOutcome } from '~/utils/loadError'
import type { StaleKind } from '~/utils/classifyStaleBaseline'
import { computed, inject, provide, ref, type InjectionKey, type Ref } from 'vue'
import { extendedScopeRejection, useExtendedScopeView } from '~/composables/useExtendedScopeView'
import { isClientRuntime } from '~/utils/isClientRuntime'

/** 取得と書き込みの前後を比べる通し番号。 */
let loadTick = 0
export const nextLoadTick = (): number => ++loadTick

export interface ViewScope {
  type: 'team' | 'organization'
  id: number
}

/** 同一対象ロックのキー。`viewTargetKeys` で作る。 */
export type ViewTargetKey = string & { readonly viewTargetKey: unique symbol }

const viewScopeKey = ({ type, id }: ViewScope): string => `${type}:${id}`
const targetKey = (scope: ViewScope, ...parts: (string | number)[]) =>
  [viewScopeKey(scope), ...parts].join(':') as ViewTargetKey

export const viewTargetKeys = {
  group: (scope: ViewScope, groupId: number) => targetKey(scope, 'group', groupId),
  /** 新規作成はスコープで 1 件。 */
  groupCreate: (scope: ViewScope) => targetKey(scope, 'create'),
  duplicate: (scope: ViewScope, groupId: number) => targetKey(scope, 'duplicate', groupId),
  /** あるスコープのあるメンバーの割当。 */
  memberAssignment: (scope: ViewScope, userId: number) => targetKey(scope, 'member', userId),
}

/** 送る直前の照合で、対象が編集を始めた値から変わっていた（送っていない）。 */
/** 照合の間に画面が破棄された・対象が無効になったので、送らなかった。 */
class AbandonedWriteError extends Error {}

export class StaleBaselineError extends Error {
  /** `kind` は照合の分類（案内文は `STALE_MESSAGE_KEYS`）。 */
  constructor(readonly kind: StaleKind = 'target') {
    super('the target changed since editing started')
    this.name = 'StaleBaselineError'
  }
}

/**
 * 送る直前の照合で、表示版が編集を始めたときと違った（送っていない）。BE の表示版の拒否と同じ扱い
 * （知らせて取り直し、入力を初期化する）にするため、同じコードを持たせる。
 */
export class ViewMismatchError extends Error {
  readonly data = { error: { code: 'FEATURE_GATE_002' } }
  constructor() {
    super('the view changed since editing started')
    this.name = 'ViewMismatchError'
  }
}

/**
 * 利用者が今いるスコープ（URL のチーム・組織、管理画面の選択、どちらでもないページ）。定義は plugins/view-scope.client の 1 か所。
 * `run` は開始時と完了時の値が違えば、結果を移った先に出さない。
 */
let pageScope: () => string = () => ''
export function setPageScopeResolver(resolver: () => string): void {
  pageScope = resolver
}

/**
 * ページ単位の単一進行。ページの中でどれか 1 つの書き込み（照合・取り直しを含む）が進行中の間は、ほかの書き込みを
 * 始めさせない（開始ボタンを無効にし、保存中のダイアログは閉じさせない）。同一対象のロック・照合・文脈の固定は、
 * 画面をまたぐ場合の安全網として別に持つ。
 */
export interface PageFlight {
  readonly busy: boolean
  /** 進行を始める。ほかが進行中なら null。返した関数で終える。 */
  start: () => (() => void) | null
}
const PAGE_FLIGHT: InjectionKey<PageFlight> = Symbol('page-flight')

function createPageFlight(): PageFlight {
  const running = ref(false)
  return {
    get busy() {
      return running.value
    },
    start() {
      if (running.value) return null
      running.value = true
      return () => {
        running.value = false
      }
    },
  }
}

/** ページが呼ぶ。配下のダイアログは同じ進行を使う。 */
export function providePageFlight(): PageFlight {
  const flight = createPageFlight()
  provide(PAGE_FLIGHT, flight)
  return flight
}

/** 配下の部品が呼ぶ。ページが無ければ（単体で使う場合）自分だけの進行になる。 */
export function usePageFlight(): PageFlight {
  return inject(PAGE_FLIGHT, createPageFlight, true)
}

/**
 * 書き込みを持つダイアログの保存状態。保存中は入力欄を無効にし、利用者の操作（× ボタン・Esc・外側クリック）で閉じさせない。
 * 保存状態を解くのは書き込みの完了（成功・拒否・失敗）だけで、入力や監視対象の変化では解かない。送る前の照合は、
 * 失効すれば `run` が待たずに終える。応答が届いた後の取り直しは、スコープの離脱・破棄で `run` が待たずに終えるので、
 * ここも解ける。
 * 親が `open` を直接閉じる場合（対象や権限が無くなった等）は別。
 */
export function useSavingDialog(flight: PageFlight, open: Ref<boolean>) {
  const saving = ref(false)
  return {
    saving,
    /** 入力欄を無効にする間（このページの書き込みの進行中を含む）。 */
    inputsLocked: computed(() => saving.value || flight.busy),
    dialogVisible: computed({
      get: () => open.value,
      set: (value: boolean) => {
        if (value || !saving.value) open.value = value
      },
    }),
    /** 保存を進行として扱う。画面の操作でなくなった書き込みも、完了すれば解ける。 */
    async whileSaving(write: () => Promise<void>): Promise<void> {
      saving.value = true
      try {
        await write()
      }
      finally {
        saving.value = false
      }
    },
  }
}

/**
 * 一覧・対象の取り直しの結果。`applied` は画面に反映できた。`discarded` は画面の破棄・スコープの切替などで応答を捨てた
 * （画面の値は古いまま）。`applied` 以外を最新とみなして、照合・ロックの解除・書き込みをしない。
 */
export type ReloadResult = 'applied' | 'discarded' | 'failed'

/** ロックの持ち主(取り直しを担う画面・部品の実体)。 */
interface LockOwner {
  disposed: boolean
  /** 対象のスコープをもう表示していない。 */
  left: (key: string) => boolean
}

/** 書き込みの結末。`outdated` は送る直前の照合で対象の値そのものが違うと分かって送らなかった場合。 */
type WriteOutcome = 'success' | 'unknown' | 'outdated' | 'rejected' | 'notSent'

/**
 * 「結末 × hold → 印の扱い」。不変条件: 持ち主のいない引き継ぎの印を新しく作るのは、BE の状態が変わった可能性がある
 * とき（成功・結果不明・照合の食い違い）だけ。確定した拒否は前からある印を保つだけにする（存在しない対象への失敗が
 * 印を溜めない）。
 * `mark`: 取り直すまでの印を残す。`clear`: 取り直すものが無いので解く。`keep`: 何も変えていないので、前からある印へ戻す
 * （無ければ残さない）。`reread`: 拒否の後に取り直しが要る（閉じた後・開閉の拒否）場合に、持ち主がいるロック（画面の
 * 破棄で消える）だけ残し、ほかは `keep`。
 */
const MARKS: Record<'refetch' | 'write' | 'foreign', Record<WriteOutcome, 'mark' | 'clear' | 'keep' | 'reread'>> = {
  refetch: { success: 'mark', unknown: 'mark', outdated: 'mark', rejected: 'reread', notSent: 'keep' },
  write: { success: 'clear', unknown: 'mark', outdated: 'keep', rejected: 'keep', notSent: 'keep' },
  foreign: { success: 'mark', unknown: 'mark', outdated: 'keep', rejected: 'keep', notSent: 'keep' },
}

interface WriteLock {
  /**
   * このロックを取り直して解く持ち主。取り直す者が別にいる印(割当画面・`foreign`)には無い。持ち主が破棄されたら残さない
   * (`sweep`)。
   */
  owner: LockOwner | null
  /** 書き込みが終わると解決する。 */
  written: Promise<void>
  release: () => void
  /** 書き込みが終わった時点の通し番号。これより後に始まった取得が最新。 */
  mark: number
  /** 再取得待ち（画面の手元の値が古い、または書き込みの結果を確かめていない）。 */
  stale: boolean
  /** 対象の値を持つ画面がある。無い（`write`）ロックは、一覧の再取得の反映かスコープの離脱で役目を終える。 */
  holdsValue: boolean
  /** 値を持たない画面からの書き換え（`foreign`）があり、まだ取り直していない。 */
  foreign: boolean
  /** 対象の値を権限グループの一覧が持つ（グループの更新・削除・新規作成）。一覧の応答を採用すれば取り直せたことになる。 */
  listHeld: boolean
  /** 一覧の応答の採用で解消した（その間に待っていた取り直しは、取った値を採用してよい）。 */
  adopted?: boolean
  /** 送信を始めずに中止した（待っていた取り直しは、このロックを残し直さない）。 */
  aborted?: boolean
  /** この書き込みが内容を変える一覧のスコープ（`groupListScopes`）。 */
  lists: string[]
}
const locks = shallowReactive(new Map<string, WriteLock>())
/** 応答を待っている対象（ボタンの可否に使うのでリアクティブにする）。 */
const writingKeys = shallowReactive(new Set<string>())
/** 書き込みに成功し、一覧の取り直し（入力中なら保留）がまだの対象。 */
const unsettledKeys = shallowReactive(new Set<string>())
/** 送った書き込みの結果が分からず、まだ取り直せていない対象。取り直せるまで次の書き込みを送らない。 */
const unconfirmedKeys = shallowReactive(new Set<string>())
function unlock(key: string): void {
  locks.delete(key)
  unsettledKeys.delete(key)
  unconfirmedKeys.delete(key)
}
/**
 * ロックの解放の唯一の出口。応答を待っていないロックは、次のどれかで解除する: 再取得を待っていない（結末が確定した）／
 * 持ち主が破棄された／値を持たないロックの持ち主がスコープを離れた。書き込み・取り直しがどの段階で終わっても、ロックを
 * 書き換えた後・持ち主の破棄・スコープの切替でこれを通す（段階ごとの分岐を持たない）。値を持つロックの再取得の反映は
 * `fetchLatest` が解除する。
 */
function sweep(key: string): void {
  const lock = locks.get(key)
  if (!lock || writingKeys.has(key)) return
  if (!lock.stale || lock.owner?.disposed || (!lock.holdsValue && lock.owner?.left(key))) unlock(key)
}
/**
 * 画面が権限グループの一覧の応答を採用した（要求番号・世代・表示版の検査をすべて通して表示に反映した）ときにだけ呼ぶ。
 * 同じ一覧を変えた書き込みのうち、その応答の取得を始める（`started`。`nextLoadTick`）前に終わったものの、残っている印を
 * すべて解消する。取得に成功しただけの応答（捨てた応答・送る直前の照合）では呼ばない。
 *
 * 一時的な失敗で残ったロックは、ここ（次の取得の成功）で必ず解ける。画面ごとの値の変化の監視に解消を頼らない。
 * 一覧が値を持たないロック（メンバーの割当）と `foreign` のロックは、値を持つ画面の `fetchLatest` が解く（`hold` の契約）。
 */
export function confirmAdopted(scopes: string[], started: number, groups: Parameters<typeof confirmUnknownCreations>[2]): void {
  confirmUnknownCreations(scopes, started, groups)
  for (const [key, lock] of [...locks]) {
    if (writingKeys.has(key) || started <= lock.mark || !lock.lists.some(scope => scopes.includes(scope))) continue
    if (lock.listHeld && !lock.foreign) {
      lock.adopted = true
      unlock(key)
    }
    else if (unconfirmedKeys.has(key)) confirmReloaded(key)
  }
}
/** 書き込みより後の内容を読めた。結果待ちの印を外し、値を持たないロックは役目を終える。 */
function confirmReloaded(key: string): void {
  unconfirmedKeys.delete(key)
  const lock = locks.get(key)
  if (!lock || lock.holdsValue || writingKeys.has(key)) return
  lock.stale = false
  sweep(key)
}
/** 同じスコープの一覧を変える書き込み（作成・複製など）が進行中なら、その完了を返す。無ければ null。 */
export function pendingScopeWrites(scopes: string[]): Promise<unknown> | null {
  const pending = [...locks]
    .filter(([key, lock]) => writingKeys.has(key) && lock.lists.some(scope => scopes.includes(scope)))
    .map(([, lock]) => lock.written)
  return pending.length > 0 ? Promise.all(pending) : null
}

/** 入力中のダイアログ。画面の中のどれかが入力中なら、一覧の取り直しは閉じるまで待つ。 */
const openInputs = new Set<symbol>()
const idleTasks: (() => void)[] = []

function flushIdle(): void {
  if (openInputs.size > 0) return
  for (const task of idleTasks.splice(0)) task()
}

/** 入力中でなければ実行し、入力中ならすべて閉じた後に実行する。 */
function whenInputIdle(task: () => void): void {
  idleTasks.push(task)
  flushIdle()
}

/** 一覧のスコープの呼び名。画面によって数値 ID と slug の持ち方が違うので、分かるものをすべて挙げる。 */
export function groupListScopes(scopeType: 'team' | 'organization', id: number | null | undefined, slug?: string): string[] {
  return [
    ...(id === null || id === undefined ? [] : [`${scopeType}#${id}:groups`]),
    ...(slug ? [`${scopeType}@${slug}:groups`] : []),
  ]
}

interface ScopeWriteSubscriber {
  scopes: () => string[]
  written: (mark: number) => void
}
const subscribers = new Set<ScopeWriteSubscriber>()

/**
 * 同じスコープの一覧として、書き込みの完了を受け取る。`written` の `mark` より後に始まった取得が最新。
 * 既定では入力中のダイアログがあれば閉じるまで待つ。`whileInput` は入力中でもすぐ知らせる（入力を保って反映できる側だけが使う）。
 */
export function subscribeScopeWrites(
  scopes: () => string[],
  written: (mark: number) => void,
  { whileInput = false }: { whileInput?: boolean } = {},
): void {
  // SSR では破棄が走らないので、モジュールで持つ状態へ登録しない。
  if (!isClientRuntime()) return
  let disposed = false
  const subscriber: ScopeWriteSubscriber = {
    scopes,
    written: (mark) => {
      const deliver = () => {
        if (!disposed) written(mark)
      }
      if (whileInput) deliver()
      else whenInputIdle(deliver)
    },
  }
  subscribers.add(subscriber)
  onScopeDispose(() => {
    disposed = true
    subscribers.delete(subscriber)
  })
}

function notifyScopeWritten(scopes: string[], mark: number): void {
  for (const subscriber of [...subscribers]) {
    if (subscriber.scopes().some(scope => scopes.includes(scope))) subscriber.written(mark)
  }
}

/** 入力を持つダイアログを「入力中」として登録する（作成編集・割当など、すべての入力ダイアログで呼ぶ）。 */
export function useInputRegistration(isOpen: () => boolean): void {
  if (!isClientRuntime()) return
  const id = Symbol('input')
  function set(open: boolean): void {
    if (open) openInputs.add(id)
    else if (openInputs.delete(id)) flushIdle()
  }
  watch(isOpen, set, { immediate: true, flush: 'sync' })
  onScopeDispose(() => set(false))
}

/** テストで、前の試行のロックと入力中の登録を持ち越さないためのもの。 */
export function resetViewWriteLocks(): void {
  unconfirmedKeys.clear()
  resetMemberRowWrites()
  locks.clear()
  resetUnknownCreations()
  writingKeys.clear()
  unsettledKeys.clear()
  openInputs.clear()
  idleTasks.length = 0
  subscribers.clear()
}

export interface ViewWriteOptions {
  /**
   * 画面が表示している情報（一覧・対象・権限）を取り直している間は true。全書き込みの送信可能条件に `run` が足すので、
   * その間は送らず、照合の途中で取り直しが始まっても送らない。
   */
  reloading: () => boolean
  /** `mark` より後に始まった取得があれば待ち、無ければ取り直す。 */
  reloadSince: (mark: number) => Promise<ReloadResult>
  /** このページの単一進行。`providePageFlight` を呼んだページ自身は渡す（配下の部品は省略する）。 */
  flight?: PageFlight
  /**
   * 今の画面のスコープ（分からなければ null）。一覧の取り直しは今のスコープを読むので、別のスコープの対象は
   * 取り直さず、ロックも解除しない。
   */
  scope: () => ViewScope | null
  /** この書き込みが内容を変える一覧のスコープ（`groupListScopes`）。成功の完了を知らせる。 */
  listScopes?: () => string[]
  /**
   * 成功の後に一覧を取り直すか。false の画面（割当）は一覧に割当が無いので、ロックを残して次に開いたときに
   * 最新の値を取りに行かせる。
   */
  reloadOnSuccess?: boolean
}

export interface ViewWriteRequest {
  /** 同一対象ロックのキー（`viewTargetKeys`）。 */
  target: ViewTargetKey
  /**
   * `refetch`: 画面が対象の値を持つ（編集・割当の置き換え・削除）。応答の後、最新の値を取り直すまで同じ対象を保存させない。
   * `write`: 対象の値がどこにも無い追加の操作（複製）。応答までの二重送信だけを止める。
   * `foreign`: この画面が値を持たない対象を書き換える（グループ側からのメンバーへの割当追加）。結果にかかわらず、値を持つ
   * 画面が取り直す（`fetchLatest`）までロックを残す。
   */
  hold: 'refetch' | 'write' | 'foreign'
  /**
   * 送信可能条件。画面の生存のほかの前提（対象の行がある・同じ対象・操作権限がある）を満たす間は対象を表す文字列、
   * 満たさなければ null。`run` だけが監視し、送るまでに値が変われば操作を無効にして送らない。画面は条件を渡すだけにする。
   */
  sendable: () => string | null
  /** 送る直前の照合（不一致は `StaleBaselineError` などを投げる）。終わった時点で画面の破棄か `invalidate` があれば送らない。 */
  /**
   * `isLapsed` は、この照合の結果を使わなくなったか（対象の切り替えでやめた・照合が成功か失敗で終わった）。
   * その後は画面の状態を書き換えない。並行して取る場合、片方の失敗で照合が終われば、残りの失敗は副作用を起こさない。
   */
  verify?: (isLapsed: () => boolean) => Promise<void>
  /** 送る内容は呼び出し時の文脈で固定する（待った後の画面の値を読まない）。 */
  write: () => Promise<unknown>
  /** 成功。`current` が false なら、今の入力・選択は書き換えない。 */
  onSuccess: (current: boolean) => void
  /** 開閉に由来せず示すべき失敗（古い操作の拒否を含む）。照合の不一致は `StaleBaselineError`。 */
  onFailure: (current: boolean, error: unknown) => void
  /** 作成・複製が反映されたか分からず、記録した（`onFailure` より先に呼ぶ）。 */
  onUnknown?: (record: UnknownCreation) => void
  /** 操作が今も有効なときだけ、最後に呼ぶ（送信中の表示を戻す）。 */
  onFinish?: () => void
  /**
   * 書き込みの種類と影響範囲。どの一覧を再同期するかは `WRITE_RESYNC` が決める。行に書き込む種類は、進行中の行へは
   * 送らない。成功と結果不明は、表の一覧へ知らせる。
   */
  effect: PermissionWrite
}

/** メンバー行の排他が取れない理由（取る必要が無ければ null）。 */
function memberBusyOf(effect: PermissionWrite) {
  if ('row' in effect) return memberWriteBusy(effect.row)
  if ('members' in effect) return memberWriteBusy({ ...effect.members, userId: null })
  return null
}

/** メンバー行の書き込み中の印を始める。行が進行中で始められなければ null。 */
function beginMemberWrite(effect: PermissionWrite): ((changed: boolean) => void) | null {
  switch (WRITE_RESYNC[effect.kind].memberRows) {
    case 'row':
      return beginMemberRowWrite((effect as Extract<PermissionWrite, { row: unknown }>).row)
    case 'scope': {
      const { members } = effect as Extract<PermissionWrite, { members: unknown }>
      return beginMemberScopeWrite(members.scopeType, members.scopeIds)
    }
    default:
      return () => {}
  }
}

export function useViewWriteOperations(options: ViewWriteOptions) {
  const { refreshClosure } = useExtendedScopeView()
  const { warn } = useNotification()
  const { t } = useI18n()
  const reloadOnSuccess = options.reloadOnSuccess !== false
  const flight = options.flight ?? usePageFlight()

  let session = 0
  let disposed = false
  const self: LockOwner = { disposed: false, left: key => !inCurrentScope(key) }

  /** 送る前の待機。`expire` で解く。 */
  const beforeSend = useGenerationActivity()
  /** 対象の切り替え・スコープの離脱・破棄のたびに進む（待たずに続ける処理が、知らせる相手が残っているかを見る）。 */
  let targetGeneration = 0
  /** スコープの切り替えと破棄で失効する待機。 */
  const scopeGeneration = useGenerationActivity()
  /** スコープの離脱・破棄の回数。 */
  let departures = 0
  function depart(): void {
    departures++
    scopeGeneration.cancel()
  }
  /**
   * `run` の下の待機の失効。不変条件: `run` の下で待つもの（照合・公開フラグや一覧の取り直し・再同期）は、すべて
   * スコープの離脱・破棄で解除し、共有の進行（ページ内の排他・知らせ中）を切替先へ持ち越さない。`run` は操作の全体を
   * ここで待つので、操作の中の待機はまとめて解除される。操作そのものは続き、ロックと行の印は結末が確定した時点で
   * 後始末する。例外は送った書き込みの応答だけで、届くまでは離脱しても進行を持つ（`run`）。
   * `left` は開始より後の離脱（離脱した後に始まる待機も解除する）。
   */
  function departureSince() {
    const started = departures
    const left = () => departures !== started
    return {
      left,
      until<T>(work: Promise<T>): Promise<T | typeof LAPSED> {
        const waited = scopeGeneration.until(work)
        if (!left()) return waited
        // 失効済み。待たないが、失敗は記録する。
        waited.catch((error: unknown) => console.error('[view-write] 離脱した後の処理に失敗しました', error))
        return Promise.resolve(LAPSED)
      },
    }
  }
  type Departure = ReturnType<typeof departureSince>

  /**
   * 送る前の操作を失効させる唯一の出口。送信の条件が崩れた・対象を切り替えた・閉じた・スコープを離れた・破棄の、
   * どれもここを通し、送る前の待機を応答を待たずに解く。「保存中」が操作を止めてよいのは、送った書き込みが
   * 応答待ちの間だけ。
   */
  function expire(): void {
    session++
    beforeSend.cancel()
  }
  /** 対象を切り替えた・閉じた。 */
  function invalidate(): void {
    targetGeneration++
    expire()
  }

  /**
   * 進行中の書き込みの段階。`unsent`: 送る前（照合中を含む）／`sent`: 送って応答待ち／`settled`: 結末が確定した。
   * 利用者の未保存の入力を初期化してよいのは `settled` だけ（送らずに中止した書き込みと、結果が分からない
   * `unknown` は `settled` にならない）。
   */
  let phase: 'idle' | 'unsent' | 'sent' | 'unknown' | 'settled' = 'idle'
  const outcomeSettled = (): boolean => phase === 'settled'
  /** 直近の書き込みの結末が、開閉に由来する取り直しを知らせるか（画面は同じ取り直しを重ねて知らせない）。 */
  let reloadNotified = false
  const notifiedReload = (): boolean => reloadNotified
  /** 送らずに止めた書き込みの、知らせ付きの取り直しが進行中か（保存状態は解いているので、別に持つ）。 */
  let announcing = 0
  const announcingReload = (): boolean => announcing > 0

  /** 古い操作の成功を反映する。どれかの入力中は、入力を消さないよう閉じた後に回す。 */
  function applyWhenIdle(apply: () => unknown, skipped: () => void): void {
    whenInputIdle(() => {
      if (disposed) skipped()
      else void apply()
    })
  }

  const currentScope = (): string | null => {
    const scope = options.scope()
    return scope === null ? null : viewScopeKey(scope)
  }
  const inCurrentScope = (key: string): boolean => {
    const scope = currentScope()
    return scope !== null && key.startsWith(`${scope}:`)
  }

  if (isClientRuntime()) {
    watch(currentScope, () => {
      depart()
      invalidate()
      for (const key of [...locks.keys()]) sweep(key)
    })
  }

  const isLocked = (key: string): boolean => locks.has(key)
  const isWriting = (key: string): boolean => writingKeys.has(key)
  /** 応答待ちか、成功後の取り直しがまだ。対象の内容を使う別の操作を始めさせない。 */
  const isBusy = (key: string): boolean => writingKeys.has(key) || unsettledKeys.has(key)
  const rewrittenElsewhere = (key: string): boolean => locks.get(key)?.foreign ?? false

  /** 対象の書き込みが終わるまで待つ。 */
  async function written(key: string): Promise<void> {
    for (let lock = locks.get(key); lock; lock = locks.get(key)) {
      await lock.written
      if (locks.get(key) === lock) return
    }
  }

  /**
   * ロックのある対象の値を使う操作（作成・編集・複製・削除・割当）が、使う前に通す唯一の入口。書き込みの完了を待って
   * 最新の値を取り、取れたらロックを解除する。呼んだ時点のロックは、待つ間に書き込んだ画面が後始末して消えても引き継ぎ、
   * 「ロックが無い」を「親の値が最新」とはみなさない。取れない（null）・失敗はロックを残し、次の操作が取り直す。
   * 失効した取得は、成否にかかわらず共有ロックを書き換えない（解除済みのロックを作り直さない）。
   * `fetcher` は呼び出し側が固定した文脈だけを読み、`mark` より後の内容を返す。
   * `isSuperseded`（対象の切替・閉じた）なら undefined を返し、取りに行かず、取った値も反映しない。
   * null 以外を返すとロックを解除するので、`fetcher` は画面が採用しない応答には null を返す。
   */
  async function fetchLatest<T extends object>(
    key: string,
    fetcher: (mark: number) => Promise<T | null>,
    isSuperseded: () => boolean,
  ): Promise<T | null | undefined> {
    let held = locks.get(key)
    /** 有効な取得の失敗。待つ間に消えたロックを残し直す。 */
    const keep = () => {
      if (!held || held.aborted || locks.has(key)) return
      held.stale = true
      // 取り直せる画面が、持ち主のいなくなった印を引き継ぐ。
      if (held.owner?.disposed && reloadOnSuccess) held.owner = self
      locks.set(key, held)
      sweep(key)
    }
    for (;;) {
      await written(key)
      const lock = locks.get(key)
      held = lock ?? held
      if (isSuperseded()) return undefined
      let value: T | null
      try {
        value = await fetcher(held?.mark ?? 0)
      }
      catch (error) {
        if (!isSuperseded()) keep()
        throw error
      }
      if (isSuperseded()) return undefined
      // 取得の間に次の書き込みが始まった（または別の取り直しが解除した）なら、取り直す。一覧の応答の採用で解消した
      // 場合は、取った値も書き込みより後のものなので採用する。
      const now = locks.get(key)
      if (now !== lock && !(now === undefined && lock?.adopted && value !== null)) continue
      if (value === null) keep()
      else unlock(key)
      return value
    }
  }

  /**
   * `fetchLatest` を、画面の一覧の取り直し（`reloadSince`）で通す。反映できなければ false。画面の破棄・別のスコープへの
   * 切替の後は取り直さない。
   */
  async function settle(key: string, isSuperseded: () => boolean = () => false): Promise<boolean> {
    const done = await fetchLatest<ReloadResult[]>(
      key,
      async mark => await options.reloadSince(mark) === 'applied' ? [] : null,
      () => isSuperseded() || disposed || !inCurrentScope(key),
    )
    return Array.isArray(done)
  }

  function begin(key: string, hold: ViewWriteRequest['hold'], effect: PermissionWrite, departure: Departure) {
    const started = session
    const isCurrent = () => started === session
    const scope = currentScope()
    const listScopes = options.listScopes?.() ?? []
    /** 完了・結果不明を知らせるグループ一覧。 */
    const notified = WRITE_RESYNC[effect.kind].groupLists ? listScopes : []
    /** 何も変えなかった場合に戻す、前の書き込みが残した印。 */
    const previous = locks.get(key)

    let release = () => {}
    // 持ち主の無いロックは、値を持つ画面の `fetchLatest` が解除する（`foreign`・取り直さない画面の `refetch`）。
    const ownsReload = hold === 'write' || (hold === 'refetch' && reloadOnSuccess)
    const lock: WriteLock = {
      owner: ownsReload ? self : null,
      holdsValue: hold !== 'write',
      written: new Promise<void>((resolve) => { release = resolve }),
      release: () => release(),
      mark: 0,
      stale: hold !== 'write' && (locks.get(key)?.stale ?? false),
      foreign: hold === 'foreign' || (locks.get(key)?.foreign ?? false),
      listHeld: /:(group:\d+|create)$/.test(key),
      lists: listScopes,
    }
    locks.set(key, lock)
    writingKeys.add(key)

    let mark = 0
    /** 応答待ちを終える唯一の出口。印の扱いは `MARKS` だけで決める。 */
    function conclude(outcome: WriteOutcome, reread = false): void {
      const listed = MARKS[hold][outcome]
      const action = listed !== 'reread' ? listed : reread && lock.owner ? 'mark' : 'keep'
      if (action === 'keep') lock.aborted = true
      else {
        lock.mark = outcome === 'outdated' ? loadTick : mark
        lock.stale = action === 'mark'
      }
      if (locks.get(key) === lock) {
        writingKeys.delete(key)
        if (action === 'keep') {
          if (previous) locks.set(key, previous)
          else unlock(key)
        }
        // 残ったロックは、持ち主(無ければ値を持つ画面)が取り直すための印。
        sweep(key)
      }
      lock.release()
    }
    // ロックを残す画面（割当）と値を持たない書き込みは、ロックの解除を介さず取り直す。
    // 切り替え前のスコープの取り直しは、遅れても進行を止めない（ロックの解除は取り直し側が続ける）。
    const refresh = async (): Promise<ReloadResult> => {
      const result = await scopeGeneration.until(reload())
      return result === LAPSED ? 'discarded' : result
    }
    const reload = () => {
      if (hold === 'refetch' && reloadOnSuccess) return settle(key).then((done): ReloadResult => done ? 'applied' : 'failed')
      // 別のスコープへ切り替えた後は、今の一覧を取り直す理由が無い。
      if (currentScope() !== scope) return Promise.resolve<ReloadResult>('discarded')
      return options.reloadSince(mark)
    }

    /**
     * 結果が分からない書き込みの後始末。ロックを古い印のまま残して取り直し、同じ一覧を表示する画面へ知らせる。
     * 取り直せるまで（`unconfirmedKeys`）次の書き込みは送らない。
     */
    async function unknownOutcome(): Promise<void> {
      unconfirmedKeys.add(key)
      conclude('unknown')
      const resync = async () => {
        if (await refresh() === 'applied') confirmReloaded(key)
      }
      if (isCurrent()) await resync()
      else if (reloadOnSuccess) applyWhenIdle(resync, () => {})
      notifyScopeWritten(notified, mark)
    }

    return {
      isCurrent,
      /** `notify` は親への成功の通知。親がそこで取り直しを始めれば、重ねて取り直さない。 */
      succeeded(notify: () => void): Promise<unknown> | undefined {
        let refreshing: Promise<unknown> | undefined
        const current = isCurrent()
        mark = loadTick
        notify()
        if (reloadOnSuccess && hold === 'refetch') unsettledKeys.add(key)
        conclude('success')
        if (reloadOnSuccess) {
          // 取り直せなかった・見送った場合も止めたままにしない（ロックは残り、次に使う画面が取り直す）。
          const settled = () => {
            unsettledKeys.delete(key)
          }
          const apply = () => refresh().finally(settled)
          if (current) refreshing = apply()
          else applyWhenIdle(apply, settled)
        }
        notifyScopeWritten(notified, mark)
        return refreshing
      },
      /**
       * 送信前の中止（照合の失敗・不一致、前提の変化、画面の破棄）。開閉に由来すれば公開フラグと一覧を取り直し、
       * 操作が今も有効なら知らせて true を返す。
       */
      notSent(error: unknown, sameScope: () => boolean, onSuperseded: () => void): boolean {
        conclude(error instanceof StaleBaselineError ? 'outdated' : 'notSent')
        if (!extendedScopeRejection(error)) return false
        if (!isCurrent()) return false
        if (!departure.left()) reloadNotified = true
        // 公開フラグの取り直しで始まる一覧の取り直しを、下の `reloadSince` が共有できる印（`failed` と同じ）。
        const since = loadTick
        const failedFor = targetGeneration
        // 何も送っていないので、取り直しは待たせない（待つ間も閉じられ、一覧が揃えば保存し直せる）。
        const reload = async () => {
          announcing++
          try {
            // 別のスコープに「知らせ中」を持ち越さない。
            if (await departure.until(refreshClosure()) === LAPSED) return false
            await nextTick()
            if (disposed || targetGeneration !== failedFor) return false
            warn(t('extended_scope.reloaded'))
            if (currentScope() === scope) await departure.until(options.reloadSince(since))
            return true
          }
          finally {
            announcing--
          }
        }
        void reload().then((announced) => {
          // 知らせる前に対象を切り替えた・閉じた場合も、送らなかったことは知らせる。
          if (!announced && sameScope()) onSuperseded()
        }, (reason: unknown) => console.error('[view-write] 取り直しに失敗しました', reason))
        return true
      },
      /**
       * 送った後の失敗（拒否・結果不明）。失敗が開閉に由来すれば、公開フラグを取り直す。操作が今も有効なら知らせて取り直し true を返す。
       * 古い操作・開閉に由来しない失敗は false（呼び出し側が失敗を示す）。
       */
      async failed(error: unknown): Promise<boolean> {
        mark = loadTick
        if (!extendedScopeRejection(error)) {
          // 結果が分からない失敗は、成功と同じく対象と一覧を古いものとして取り直す。
          if (isUnknownWriteOutcome(error)) {
            await unknownOutcome()
            return false
          }
          // 今の操作は入力を残して再試行する。閉じた後は、次の読み込みで最新を取り直す。
          conclude('rejected', !isCurrent())
          // 画面が無ければ取り直す者がいないので、同じ一覧を表示している画面へ知らせる（結果は分からない）。
          if (disposed) notifyScopeWritten(notified, mark)
          return false
        }
        if (!departure.left()) reloadNotified = true
        // 離脱した操作は待たずにロックを解く（公開フラグの取り直しは続く）。
        await departure.until(refreshClosure())
        // 監視（pre）と親から子への反映を待つ。
        await nextTick()
        const current = isCurrent()
        conclude('rejected', !current || reloadOnSuccess)
        if (disposed) notifyScopeWritten(notified, mark)
        if (!current) return false
        warn(t('extended_scope.reloaded'))
        await refresh()
        return true
      },
    }
  }

  /**
   * 結果が分からなかった対象を取り直す。反映できたら次の書き込みを許す。押した操作は送らないので、理由を知らせる
   * （別のスコープへの切替・画面の破棄で反映しなかった場合を除く）。
   */
  async function resync(key: string): Promise<void> {
    const startedFor = targetGeneration
    let result: ReloadResult = 'failed'
    try {
      result = await options.reloadSince(loadTick)
    }
    catch (error) {
      console.error('[view-write] 取り直しに失敗しました', error)
    }
    if (result === 'applied') confirmReloaded(key)
    if (disposed || targetGeneration !== startedFor || result === 'discarded') return
    warn(t(result === 'applied' ? 'extended_scope.resynced_retry' : 'extended_scope.resync_failed'))
  }

  /** 書き込みの唯一の入口。同じ対象の応答を待っている間と、画面の破棄の後は送らない。 */
  async function run(request: ViewWriteRequest): Promise<void> {
    // 表示中の情報を取り直している間は、どの書き込みも送らない。
    const sendable = () => options.reloading() ? null : request.sendable()
    // サーバーでは利用者の操作が無いので、ロックを持たない。
    const sending = sendable()
    const blocked = !isClientRuntime() || disposed || sending === null || isWriting(request.target)
    // 前の書き込みの結果をまだ確かめられていない対象は、送らずに取り直す。
    if (!blocked && unconfirmedKeys.has(request.target)) {
      // 何も送らないので、取り直しを待たせない。
      void resync(request.target)
      request.onFinish?.()
      return
    }
    // 他の書き込みと排他で送れないときは、理由を知らせる。
    const busy = blocked ? null : memberBusyOf(request.effect)
    if (busy) warn(t(`teamAffiliations.member_write_busy.${busy}`))
    const members = blocked ? null : beginMemberWrite(request.effect)
    const done = members ? flight.start() : null
    if (!members || !done) {
      members?.(false)
      request.onFinish?.()
      return
    }
    const departure = departureSince()
    /** 送った書き込みの応答が届く（成否は `perform` が扱う）まで。送っていなければ解決済み。 */
    let response: Promise<void> = Promise.resolve()
    const sent = (write: Promise<unknown>) => {
      const arrived = () => {}
      response = write.then(arrived, arrived)
    }
    // 行の印は、離脱で待つのをやめても、操作の結末が確定するまで持つ。送らなかった・確定した拒否は、行を変えていない。
    const operation = perform({ ...request, sendable }, sending!, members, departure, sent).finally(() => members(false))
    try {
      await departure.until(operation)
      // 離脱しても、送った書き込みの応答待ちの間は、次の書き込みを始めさせない。
      await response
    }
    finally {
      phase = 'idle'
      done()
    }
  }

  async function perform(
    request: ViewWriteRequest,
    sending: string,
    members: (changed: boolean) => void,
    departure: Departure,
    track: (write: Promise<unknown>) => void,
  ): Promise<void> {
    const operation = begin(request.target, request.hold, request.effect, departure)
    /** 離脱した操作は、切替先の操作の段階を書き換えない。 */
    const advance = (next: typeof phase) => {
      if (!departure.left()) phase = next
    }
    const startedPage = pageScope()
    const startedView = currentScope()
    const startedLists = options.listScopes?.() ?? []
    let sentTick = 0
    let sentKnownIds: ReturnType<typeof knownGroupIds> = null
    const startedSession = unknownCreationSession()
    /** スコープを切り替えた後の結果は、切替先の通知・入力に出さない。 */
    const sameScope = () => {
      const view = currentScope()
      return startedPage === pageScope() && (view === null || view === startedView)
    }
    // 一度でも前提が崩れたら、元に戻っても送らない。送った後の応答の扱いは変えないので、監視は送るまで。
    const stop = watch(request.sendable, (value) => {
      if (value !== sending) expire()
    }, { flush: 'sync' })
    /** 送信を始めたか。結末は「未送信・成功・失敗または不明」で、ロックと印を書き換えるのは送信した場合だけ。 */
    let sent = false
    advance('unsent')
    reloadNotified = false
    try {
      if (request.verify) {
        const verifying = session
        /** この照合 1 回が終わった（成功・失敗・中断）。 */
        let over = false
        // 待ち受けを先に始める（照合の開始と同時に失効しても取りこぼさない）。
        // 始まる前に失効したら、照合の通信を始めない。
        const verified = beforeSend.until(Promise.resolve().then(() =>
          session === verifying ? request.verify!(() => over || session !== verifying) : undefined))
        const outcome = await verified.finally(() => {
          over = true
          stop()
        })
        if (outcome === LAPSED) throw new AbandonedWriteError()
      }
      stop()
      // 送る直前の唯一の判定。照合の間に画面の破棄・`invalidate`・前提の変化があれば送らない
      // （送らなかったことは失敗として知らせる）。
      if (disposed || !operation.isCurrent() || request.sendable() !== sending) throw new AbandonedWriteError()
      sent = true
      advance('sent')
      sentTick = loadTick
      sentKnownIds = knownGroupIds()
      const writing = request.write()
      track(writing)
      const response = await writing as { data?: { id?: unknown } } | null | undefined
      // 作成・複製でできたグループは、結果が分からない別の作成の確認に使わない。
      const createdId = response?.data?.id
      if (WRITE_CREATES[request.effect.kind] && typeof createdId === 'number') claimCreatedGroup(createdId)
      advance('settled')
      members(true)
    }
    catch (error) {
      if (sent) {
        const unknown = !extendedScopeRejection(error) && isUnknownWriteOutcome(error)
        advance(unknown ? 'unknown' : 'settled')
        members(unknown)
        const startedScope = startedView
        if (unknown && startedScope !== null && (request.effect.kind === 'groupCreate' || request.effect.kind === 'groupDuplicate')) {
          const record = recordUnknownCreation({
            ...request.effect.content, kind: request.effect.kind, scope: startedScope, lists: startedLists, tick: sentTick, knownIds: sentKnownIds,
          }, startedSession)
          if (record) request.onUnknown?.(record)
        }
      }
      const handled = sent
        ? await operation.failed(error)
        : operation.notSent(error, sameScope, () => request.onFailure(false, error))
      if (!handled && sameScope()) request.onFailure(operation.isCurrent(), error)
      if (operation.isCurrent()) request.onFinish?.()
      return
    }
    const current = operation.isCurrent()
    const refreshing = operation.succeeded(() => {
      if (sameScope()) request.onSuccess(current)
    })
    if (operation.isCurrent()) request.onFinish?.()
    // 取り直しが終わるまでを 1 つの進行とする。
    await refreshing
  }

  onScopeDispose(() => {
    disposed = true
    self.disposed = true
    invalidate()
    depart()
    for (const key of [...locks.keys()]) sweep(key)
  })

  /** 今のスコープの、反映されたか分からない作成・複製（`unknownCreations`）。 */
  const unknownCreations = (kind: UnknownCreation['kind']) => unknownCreationsOf(currentScope(), kind)

  return { run, unknownCreations, dismissUnknownCreation, invalidate, outcomeSettled, notifiedReload, announcingReload, isLocked, isWriting, isBusy, rewrittenElsewhere, written, settle, fetchLatest }
}

/** テストで、モジュール共有の状態に溜まっている件数を確かめる。 */
export function viewWriteRegistrySizes() {
  return {
    subscribers: subscribers.size,
    inputs: openInputs.size,
    idleTasks: idleTasks.length,
    locks: locks.size,
    writing: writingKeys.size,
    unsettled: unsettledKeys.size,
  }
}
