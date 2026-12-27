import { isScopeNotFound } from '~/utils/loadError'

/** 操作できないことが確定し、同じ取得のほかの GET は失敗した。一覧の失敗の原因（`cause`）より、喪失を優先する。 */
export class AccessLostError extends Error {
  constructor(cause: unknown) {
    super('操作できないことが確定しました', { cause })
    this.name = 'AccessLostError'
  }
}

/**
 * 同じ取得の並行する GET を束ねる（`Promise.all` の代わり）。
 *
 * 不変条件: どれか 1 つでも権限喪失・操作不可・対象消失が確定したら、ほかの一時的な失敗より必ず優先する。全部の結果を
 * 集めてから判定するので、完了の順によらない。
 * - 403・404 の失敗があれば、それを投げる。
 * - 応答の値が操作不可（`isLost`）で、ほかが失敗していれば `AccessLostError` を投げる。
 * - ほかは `Promise.all` と同じ（失敗があれば並びの先頭の失敗、無ければ値の組）。
 *
 * `onLost` は、喪失が確定したその応答の時点で呼ぶ（残りの GET を待たない）。呼び出し元は確定を取得の世代の状態に残し、
 * 再試行・照合・後の取得で消さない。
 */
export async function joinFetches<T extends readonly unknown[]>(
  fetches: { [K in keyof T]: Promise<T[K]> },
  isLost: (value: T[number]) => boolean = () => false,
  onLost: () => void = () => {},
): Promise<T> {
  const results = await Promise.allSettled((fetches as readonly Promise<T[number]>[]).map(fetch => fetch.then(
    (value) => {
      if (isLost(value)) onLost()
      return value
    },
    (error: unknown) => {
      if (isScopeNotFound(error)) onLost()
      throw error
    },
  )))
  const errors = results.flatMap(result => result.status === 'rejected' ? [result.reason as unknown] : [])
  const denied = errors.find(isScopeNotFound)
  if (denied !== undefined) throw denied
  const values = results.flatMap(result => result.status === 'fulfilled' ? [result.value] : [])
  if (errors.length > 0) throw values.some(isLost) ? new AccessLostError(errors[0]) : errors[0]
  return values as unknown as T
}
