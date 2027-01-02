import { ofetch } from 'ofetch'
import { resolveApiBaseUrl } from '~/composables/useApiBaseUrl'
import type { components } from '~/types/generated'

export type MaintenanceStatusEnvelope = components['schemas']['ApiResponsePublicMaintenanceStatusResponse']

/** 応答が返らないまま、次の見直しが止まり続けないようにする上限。 */
const TIMEOUT_MS = 10_000

/**
 * 公開のメンテナンス状態 API（GET /api/v1/public/maintenance-status）。
 *
 * 利用者の操作ではない定期取得なので、共通クライアント `useApi` は使わない（429・5xx でトーストを出さず、
 * 失敗は呼び出し元へ返して直前の状態を保たせる）。公開 API のため認証情報も送らない。
 */
export function useMaintenanceStatusApi() {
  const config = useRuntimeConfig()

  function fetchStatus(): Promise<MaintenanceStatusEnvelope> {
    return ofetch<MaintenanceStatusEnvelope>('/api/v1/public/maintenance-status', {
      baseURL: resolveApiBaseUrl(config),
      credentials: 'omit',
      retry: 0,
      timeout: TIMEOUT_MS,
    })
  }

  return { fetchStatus }
}
