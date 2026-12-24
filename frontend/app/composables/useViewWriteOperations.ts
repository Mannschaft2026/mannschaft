/**
 * 表示版を添える書き込みの、応答の受け取り方（陣 A4-7 T8a。CMP-261217-2355）。権限グループの 3 画面と割当で共有する。
 *
 * 書き込みの開始時に `begin()` で操作を取り、ダイアログの開閉・対象の切替で `invalidate()` する。応答が届いた時点で
 * 操作が古ければ、呼び出し側は今のフォーム・選択を書き換えない（FRONTEND_CODING_CONVENTION.md §5）。
 *
 * 開閉に由来する拒否の取り直しは、開閉が変われば一覧側の監視が行う。監視が取り直しを始めなかったときだけ
 * （開閉が変わらない・取り直せない）ここから取り直し、同じ GET を重ねない。
 */
import { extendedScopeRejection, useExtendedScopeView } from '~/composables/useExtendedScopeView'

export interface ViewWriteOptions {
  /** 一覧の取得を始めた回数。監視が取り直しを始めたかを判定する。 */
  requestCount: () => number
  /** 一覧を取り直す。 */
  reload: () => unknown
  /** 対象を開いている（入力がある）か。開いている間は、古い操作の反映を閉じるまで待つ。 */
  isOpen?: () => boolean
}

export function useViewWriteOperations(options: ViewWriteOptions) {
  const { refreshClosure } = useExtendedScopeView()
  const { warn } = useNotification()
  const { t } = useI18n()

  let session = 0
  let deferred: (() => unknown) | null = null

  function invalidate(): void {
    session++
    if (!deferred || options.isOpen?.()) return
    const run = deferred
    deferred = null
    void run()
  }

  function begin() {
    const started = session
    const requests = options.requestCount()
    const isCurrent = () => started === session

    return {
      isCurrent,
      /** 古い操作の成功を反映する。別の対象を開いていれば、入力を消さないよう閉じた後に回す。 */
      applyWhenIdle(apply: () => unknown): void {
        if (isCurrent() || !options.isOpen?.()) void apply()
        else deferred = apply
      },
      /**
       * 失敗が開閉に由来すれば、公開フラグを取り直す。操作が今も有効なら知らせて一覧を取り直し true を返す。
       * 古い操作・開閉に由来しない失敗は false（呼び出し側が失敗を示す）。
       */
      async recover(error: unknown): Promise<boolean> {
        if (!extendedScopeRejection(error)) return false
        await refreshClosure()
        // 監視（pre）と親から子への反映を待ってから、取り直しが始まったかを見る。
        await nextTick()
        if (!isCurrent()) return false
        warn(t('extended_scope.reloaded'))
        if (options.requestCount() === requests) await options.reload()
        return true
      },
    }
  }

  onScopeDispose(() => {
    session++
    deferred = null
  })

  return { begin, invalidate }
}
