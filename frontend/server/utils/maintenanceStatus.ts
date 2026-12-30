import type { components } from '../../app/types/generated'
import { parseMaintenanceStatus } from '../../app/utils/maintenance'

export type PublicMaintenanceStatus = components['schemas']['PublicMaintenanceStatusResponse']

type KeepAlive = (pending: Promise<unknown>) => void

export interface MaintenanceStatusReaderDeps {
  fetchStatus: () => Promise<PublicMaintenanceStatus | undefined>
  now: () => number
  ttlMs: number
  /** 取得の打ち切り時間に少し余裕を足した値。これを過ぎた取得は見限る。 */
  deadlineMs: number
  logFailure: (error: unknown) => void
}

/** これより古い値は、直近の取得が成功していれば取り直しを待ってから返す。 */
const MAX_STALE_MS = 30_000

interface Attempt {
  promise: Promise<void>
  startedAt: number
}

/**
 * SSR 用のメンテナンス状態の読み取り（短時間キャッシュ）。
 *
 * 全利用者の SSR は Nitro の少数の IP から公開 API を呼ぶため、呼び出しを `ttlMs` に1回へ束ねて
 * レート制限に当てない。期限切れは古い値を返して裏で取り直し、SSR を待たせない。取得に失敗したら
 * 直前の値を保ち、失敗が続く間は待たない。一度も取れていなければ null（描画は止めない）。
 *
 * 応答を返すと裏の処理を打ち切る実行環境では、取得が決着しないまま残りうる。`deadlineMs` を過ぎた
 * 取得は見限り（後から返っても使わない）、待つ側も期限で抜ける。裏の取り直しは `keepAlive`
 * （`event.waitUntil`）へ渡す。
 */
export function createMaintenanceStatusReader(
  deps: MaintenanceStatusReaderDeps,
): (keepAlive?: KeepAlive) => Promise<PublicMaintenanceStatus | null> {
  let value: PublicMaintenanceStatus | null = null
  let valueAt = 0
  let attemptedAt: number | null = null
  let failed = false
  /** いま有効な取得。見限った取得はここから外れるので、結果を反映しない。 */
  let current: Attempt | null = null

  function fail(error: unknown): void {
    failed = true
    deps.logFailure(error)
  }

  function start(): Attempt {
    const attempt: Attempt = { promise: Promise.resolve(), startedAt: deps.now() }
    current = attempt
    attemptedAt = attempt.startedAt
    attempt.promise = (async () => {
      try {
        const next = parseMaintenanceStatus(await deps.fetchStatus())
        if (!next) throw new Error('メンテナンス状態の応答を解釈できません')
        if (current !== attempt) return
        current = null
        value = next
        valueAt = deps.now()
        failed = false
      } catch (error) {
        if (current !== attempt) return
        current = null
        fail(error)
      }
    })()
    return attempt
  }

  /** 取得の決着か期限までを待つ。タイマーは待つ要求ごとに持つ（他の要求のタイマーは打ち切られうる）。 */
  function settle(attempt: Attempt): Promise<PublicMaintenanceStatus | null> {
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        if (current === attempt) {
          current = null
          fail(new Error('メンテナンス状態の取得が期限内に返りません'))
        }
        resolve(value)
      }, Math.max(0, attempt.startedAt + deps.deadlineMs - deps.now()))
      void attempt.promise.then(() => {
        clearTimeout(timer)
        resolve(value)
      })
    })
  }

  return async (keepAlive) => {
    // タイマーが動かず残った取得は、期限を過ぎたら次の要求がここで捨てる
    if (current && deps.now() - current.startedAt >= deps.deadlineMs) current = null
    if (attemptedAt === null) return settle(start())
    if (deps.now() - attemptedAt >= deps.ttlMs) {
      const wait = !failed && deps.now() - valueAt >= MAX_STALE_MS
      const started = current === null
      const pending = settle(current ?? start())
      if (wait) return pending
      if (started) keepAlive?.(pending)
      return value
    }
    // 初回の取得中に来た要求は、同じ取得を待つ
    if (current && value === null && !failed) return settle(current)
    return value
  }
}
