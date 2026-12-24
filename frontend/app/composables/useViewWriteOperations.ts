/**
 * 表示版を添える書き込みの、応答の受け取り方（陣 A4-7 T8a。CMP-261217-2355）。権限グループの 3 画面と割当で共有する。
 *
 * - 書き込みの開始時に `begin(対象キー)` で操作を取り、ダイアログの開閉・対象の切替で `invalidate()` する。応答が届いた
 *   時点で操作が古ければ、呼び出し側は今のフォーム・選択を書き換えない（FRONTEND_CODING_CONVENTION.md §5）。
 * - 対象キーのロック: 書き込みが終わり、最新の値を取り直すまで、同じ対象を開いたダイアログは保存させない
 *   （`isLocked` の間は `settle`／`written` で待ち、取り直した値で初期化する）。ロックはダイアログや画面を作り直しても
 *   残るよう、モジュールで持つ。別の対象は妨げない。
 * - ロックは、書き込みより後に取った最新の値が得られた時点で解除する（`settle`・`fetchLatest`）。取れなければ残して次に
 *   もう一度取り直す。取り直しの間に同じ対象の次の書き込みが始まっていれば、解除せず完了を待って取り直す。
 * - 取り直しは「書き込みの完了より後に始まった取得」があればそれを待ち、無ければ始める（`reloadSince`）。開閉の監視が
 *   先に取り直していれば、同じ GET を重ねない。
 */
import { extendedScopeRejection, useExtendedScopeView } from '~/composables/useExtendedScopeView'

/** 取得と書き込みの前後を比べる通し番号。 */
let loadTick = 0
export const nextLoadTick = (): number => ++loadTick

interface WriteLock {
  /** 書き込みが終わると解決する。 */
  written: Promise<void>
  release: () => void
  /** 書き込みが終わった時点の通し番号。これより後に始まった取得が最新。 */
  mark: number
  /** 画面の手元の値が、保存後の値より古いかもしれない。 */
  stale: boolean
  settling?: Promise<boolean>
}
const locks = new Map<string, WriteLock>()
/**
 * 書き込みで古くなった親の値（参照）→ 取り直した最新の値。ロックを解除した後も、親の一覧がまだ更新されず
 * 同じ古い値を渡してきたら、最新の値を使う。
 */
let latestValues = new WeakMap<object, unknown>()

/** テストで、前の試行のロックを持ち越さないためのもの。 */
export function resetViewWriteLocks(): void {
  locks.clear()
  latestValues = new WeakMap()
}

export interface ViewWriteOptions {
  /** `mark` より後に始まった取得があれば待ち、無ければ取り直す。取得できたら true。 */
  reloadSince: (mark: number) => Promise<boolean>
  /** 対象を開いている（入力がある）か。開いている間は、古い操作の反映を閉じるまで待つ。 */
  isOpen?: () => boolean
  /**
   * 成功の後に一覧を取り直すか。false の画面（割当）は一覧に割当が無いので、ロックを残して次に開いたときに
   * 最新の値を取りに行かせる。
   */
  reloadOnSuccess?: boolean
}

export function useViewWriteOperations(options: ViewWriteOptions) {
  const { refreshClosure } = useExtendedScopeView()
  const { warn } = useNotification()
  const { t } = useI18n()
  const reloadOnSuccess = options.reloadOnSuccess !== false

  let session = 0
  let disposed = false
  let deferred: (() => unknown) | null = null

  function invalidate(): void {
    session++
    if (!deferred || options.isOpen?.()) return
    const run = deferred
    deferred = null
    void run()
  }

  /** 古い操作の成功を反映する。別の対象を開いていれば、入力を消さないよう閉じた後に回す。 */
  function applyWhenIdle(apply: () => unknown): void {
    if (disposed) return
    if (!options.isOpen?.()) void apply()
    else deferred = apply
  }

  const isLocked = (key: string): boolean => locks.has(key)

  /** 対象の書き込みが終わるまで待つ。 */
  async function written(key: string): Promise<void> {
    for (let lock = locks.get(key); lock; lock = locks.get(key)) {
      await lock.written
      if (locks.get(key) === lock) return
    }
  }

  /**
   * 書き込んだ対象の最新の値を取り、取れたらロックを解除する。`source` は親が持つ書き込み前の値。
   * 取れない（null）・失敗はロックを残す。
   */
  async function fetchLatest<T extends object>(key: string, source: object | null, fetcher: () => Promise<T | null>): Promise<T | null> {
    for (;;) {
      await written(key)
      const lock = locks.get(key)
      const value = await fetcher()
      if (locks.get(key) !== lock) continue
      if (value !== null) {
        locks.delete(key)
        if (source) latestValues.set(source, value)
      }
      return value
    }
  }

  /** 親の値が書き込み前の古いものなら、取り直した最新の値を返す。 */
  const latestOf = <T extends object>(source: T): T => (latestValues.get(source) as T | undefined) ?? source

  /** 書き込みの完了を待ち、一覧を取り直してロックを外す。取り直せなければ false（次に開いたときにもう一度取り直す）。 */
  async function settle(key: string): Promise<boolean> {
    for (;;) {
      await written(key)
      const lock = locks.get(key)
      if (!lock) return true
      lock.settling ??= options.reloadSince(lock.mark).finally(() => {
        lock.settling = undefined
      })
      if (!await lock.settling) return false
      // 取り直しの間に次の書き込みが始まっていれば、その完了を待ってもう一度取り直す。
      const next = locks.get(key)
      if (next && next !== lock) continue
      locks.delete(key)
      return true
    }
  }

  function begin(key: string | null = null) {
    const started = session
    const isCurrent = () => started === session

    let release = () => {}
    const lock: WriteLock = {
      written: new Promise<void>((resolve) => { release = resolve }),
      release: () => release(),
      mark: 0,
      stale: key !== null && (locks.get(key)?.stale ?? false),
    }
    if (key !== null) locks.set(key, lock)

    let mark = 0
    function finish(stale: boolean): void {
      lock.mark = mark
      lock.stale ||= stale
      if (!lock.stale && key !== null && locks.get(key) === lock) locks.delete(key)
      lock.release()
    }
    // ロックを残す画面（割当）と対象の無い書き込みは、ロックの解除を介さず取り直す。
    const refresh = () => (key === null || !reloadOnSuccess ? options.reloadSince(mark) : settle(key))

    return {
      isCurrent,
      /** `notify` は親への成功の通知。親がそこで取り直しを始めれば、重ねて取り直さない。 */
      succeeded(notify?: () => void): void {
        mark = loadTick
        notify?.()
        finish(true)
        if (!reloadOnSuccess) return
        if (isCurrent()) void refresh()
        else applyWhenIdle(refresh)
      },
      /**
       * 失敗が開閉に由来すれば、公開フラグを取り直す。操作が今も有効なら知らせて取り直し true を返す。
       * 古い操作・開閉に由来しない失敗は false（呼び出し側が失敗を示す）。
       */
      async failed(error: unknown): Promise<boolean> {
        mark = loadTick
        if (!extendedScopeRejection(error)) {
          // 今の操作は入力を残して再試行する。閉じた後は、開き直しで最新を取り直す。
          finish(!isCurrent())
          return false
        }
        await refreshClosure()
        // 監視（pre）と親から子への反映を待つ。
        await nextTick()
        const current = isCurrent()
        finish(!current || (reloadOnSuccess && key !== null))
        if (!current) return false
        warn(t('extended_scope.reloaded'))
        await refresh()
        return true
      },
    }
  }

  onScopeDispose(() => {
    disposed = true
    session++
    deferred = null
  })

  return { begin, invalidate, applyWhenIdle, isLocked, written, settle, fetchLatest, latestOf }
}
