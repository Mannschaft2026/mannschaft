/**
 * 「進行中」の状態の共通部品（陣 A4-7 T8a。CMP-261217-2355）。
 *
 * 不変条件: 進行中・無効化などの UI の状態は、現在の世代（対象・要求番号・スコープ）の操作にだけ紐付ける。失効した
 * 通信は、現在の操作を止めない。共有の件数や真偽値を「通信が終わったら戻す」形で持たず、ここを使う。
 *
 * - 対象を切り替えた・閉じた・取り直しを始めたら `cancel()` する。前の世代の進行中はすべて消え、`until` で待っている
 *   側は `LAPSED` で先に進む（通信そのものは止めない。遅れて届く結果は呼び出し側が使わない）。
 * - 同じ世代の中では、後から `begin` した操作が前の操作に代わる（前の操作の終了は、後の操作の状態を消さない）。
 * - `key` は、行ごとのように同じ世代で並行する操作を分けるときに使う。
 */
export const LAPSED: unique symbol = Symbol('lapsed')

export function useGenerationActivity() {
  const running = shallowReactive(new Map<string | number, symbol>())
  const waiting = new Set<() => void>()
  return {
    isActive: (key: string | number = ''): boolean => running.has(key),
    /** 進行を始める。返した関数で終える。 */
    begin(key: string | number = ''): () => void {
      const token = Symbol('activity')
      running.set(key, token)
      return () => {
        if (running.get(key) === token) running.delete(key)
      }
    },
    /** `work` の完了か世代の失効の、早い方を待つ。 */
    until<T>(work: PromiseLike<T>): Promise<T | typeof LAPSED> {
      return new Promise((resolve, reject) => {
        const lapse = () => resolve(LAPSED)
        waiting.add(lapse)
        work.then(
          (value) => {
            waiting.delete(lapse)
            resolve(value)
          },
          (error: unknown) => {
            waiting.delete(lapse)
            reject(error)
          },
        )
      })
    },
    /** 世代を進める。 */
    cancel(): void {
      running.clear()
      const lapsed = [...waiting]
      waiting.clear()
      for (const lapse of lapsed) lapse()
    },
  }
}
