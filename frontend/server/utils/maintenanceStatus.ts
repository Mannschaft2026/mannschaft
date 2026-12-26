import type { components } from '../../app/types/generated'
import { parseMaintenanceStatus } from '../../app/utils/maintenance'

export type PublicMaintenanceStatus = components['schemas']['PublicMaintenanceStatusResponse']

export interface MaintenanceStatusReaderDeps {
  fetchStatus: () => Promise<PublicMaintenanceStatus | undefined>
  now: () => number
  ttlMs: number
  logFailure: (error: unknown) => void
}

/** これより古い値は、直近の取得が成功していれば取り直しを待ってから返す。 */
const MAX_STALE_MS = 30_000

/**
 * SSR 用のメンテナンス状態の読み取り（短時間キャッシュ）。
 *
 * 全利用者の SSR は Nitro の少数の IP から公開 API を呼ぶため、呼び出しを `ttlMs` に1回へ束ねて
 * レート制限に当てない。期限切れは古い値を返して裏で取り直し、SSR を待たせない。取得に失敗したら
 * 直前の値を保ち、失敗が続く間は待たない。一度も取れていなければ null（描画は止めない）。
 */
export function createMaintenanceStatusReader(
  deps: MaintenanceStatusReaderDeps,
): () => Promise<PublicMaintenanceStatus | null> {
  let value: PublicMaintenanceStatus | null = null
  let valueAt = 0
  let attemptedAt: number | null = null
  let failed = false
  let inFlight: Promise<PublicMaintenanceStatus | null> | null = null

  function refresh(): Promise<PublicMaintenanceStatus | null> {
    if (inFlight) return inFlight
    attemptedAt = deps.now()
    inFlight = (async () => {
      try {
        const next = parseMaintenanceStatus(await deps.fetchStatus())
        if (!next) throw new Error('メンテナンス状態の応答を解釈できません')
        value = next
        valueAt = deps.now()
        failed = false
      } catch (error) {
        failed = true
        deps.logFailure(error)
      } finally {
        inFlight = null
      }
      return value
    })()
    return inFlight
  }

  return async () => {
    if (attemptedAt === null) return refresh()
    if (deps.now() - attemptedAt >= deps.ttlMs) {
      const wait = !failed && deps.now() - valueAt >= MAX_STALE_MS
      const pending = refresh()
      return wait ? pending : value
    }
    // 初回の取得中に来た要求は、同じ取得を待つ
    if (inFlight && value === null && !failed) return inFlight
    return value
  }
}
