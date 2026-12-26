import type { components } from '../../app/types/generated'

export type PublicMaintenanceStatus = components['schemas']['PublicMaintenanceStatusResponse']

export interface MaintenanceStatusReaderDeps {
  fetchStatus: () => Promise<PublicMaintenanceStatus | undefined>
  now: () => number
  ttlMs: number
  logFailure: (error: unknown) => void
}

/**
 * SSR 用のメンテナンス状態の読み取り（短時間キャッシュ）。
 * 骨格のみ（CMP-261224-2207 第3陣の試練。実装は未着手）。
 */
export function createMaintenanceStatusReader(
  _deps: MaintenanceStatusReaderDeps,
): () => Promise<PublicMaintenanceStatus | null> {
  return async () => null
}
