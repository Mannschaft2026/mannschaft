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
 * - 進行中の表示と結果の採用は、同じ要求に結びつける。`begin` の返り値の `isCurrent()` が false（後の操作が代わった・
 *   失効した）なら、その結果も反映しない。
 * - 同じ役割の取得を引き継ぎ合う場合は `useLatestRequest`。待つ側は最後の要求だけを待ち、引き継がれた古い要求の
 *   完了は待たない（古い要求が遅くても、進行中の表示は残らない）。
 */
export const LAPSED: unique symbol = Symbol('lapsed')

/** 失効した要求の打ち切り。呼び出し側は失敗として示さない（要求が失効しているので、状態を書き換えない）。 */
export class SupersededError extends Error {
  constructor() {
    super('失効した要求です')
    this.name = 'SupersededError'
  }
}

/**
 * 「待ってから次を取る」連鎖の待ち口。不変条件: 失効した要求は、新しい通信を始めない。連鎖の各段は
 * `await live(() => 取得)` で書く（始める前と終わった後に失効を確かめ、失効していれば `SupersededError` で打ち切る）。
 * 番人 `tests/unit/pages/permission-groups.chain.spec.ts`。
 */
export function liveRequest(isSuperseded: () => boolean) {
  return async function live<T>(start: () => PromiseLike<T> | T): Promise<T> {
    if (isSuperseded()) throw new SupersededError()
    const value = await start()
    if (isSuperseded()) throw new SupersededError()
    return value
  }
}

export function useGenerationActivity() {
  const running = shallowReactive(new Map<string | number, symbol>())
  const waiting = new Set<() => void>()
  return {
    isActive: (key: string | number = ''): boolean => running.has(key),
    /** 進行を始める。返した関数で終える。 */
    begin(key: string | number = ''): (() => void) & { isCurrent: () => boolean } {
      const token = Symbol('activity')
      running.set(key, token)
      const isCurrent = () => running.get(key) === token
      return Object.assign(() => {
        if (isCurrent()) running.delete(key)
      }, { isCurrent })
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

/**
 * 同じ役割を引き継ぎ合う取得（画面の一覧の読み込みなど）の、最後の要求を持つ。`result` は最後の要求の完了だけを待つ。
 * 待っている間に次の要求が始まれば、前の要求の完了を待たずに次の要求へ移る。
 */
export function useLatestRequest<T>(initial: T) {
  const activity = useGenerationActivity()
  let latest: Promise<T> = Promise.resolve(initial)
  return {
    /** 次の要求を始める（前の要求を失効させる）。 */
    start(request: () => Promise<T>): Promise<T> {
      activity.cancel()
      latest = request()
      return latest
    },
    async result(): Promise<T> {
      for (;;) {
        const awaited = latest
        const value = await activity.until(awaited)
        if (value !== LAPSED && awaited === latest) return value
      }
    },
  }
}
