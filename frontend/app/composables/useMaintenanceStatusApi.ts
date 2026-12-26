import type { components } from '~/types/generated'

export type MaintenanceStatusEnvelope = components['schemas']['ApiResponsePublicMaintenanceStatusResponse']

/**
 * 公開のメンテナンス状態 API（GET /api/v1/public/maintenance-status）。
 * 骨格のみ（CMP-261224-2207 第3陣の試練。実装は未着手）。
 */
export function useMaintenanceStatusApi() {
  async function fetchStatus(): Promise<MaintenanceStatusEnvelope> {
    return {}
  }
  return { fetchStatus }
}
