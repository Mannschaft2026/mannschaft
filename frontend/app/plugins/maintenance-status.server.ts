import { MAINTENANCE_STATUS_STATE_KEY } from '~/composables/useMaintenanceStatus'
import type { MaintenanceStatus } from '~/utils/maintenance'

/**
 * SSR でメンテナンス状態を画面に渡す（公開ページでも案内を出すため）。取得は Nitro の
 * `server/middleware/maintenance-status.ts` が短時間キャッシュ付きで行い、ここでは読むだけ。
 */
export default defineNuxtPlugin(() => {
  const status = useRequestEvent()?.context.maintenanceStatus as MaintenanceStatus | null | undefined
  if (status) useState<MaintenanceStatus | null>(MAINTENANCE_STATUS_STATE_KEY).value = status
})
