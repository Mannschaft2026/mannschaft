import { defineEventHandler } from 'h3'
import { applyMaintenanceResponse, maintenancePagePath } from '../utils/maintenancePage'
import { createMaintenanceStatusReader, type PublicMaintenanceStatus } from '../utils/maintenanceStatus'

/**
 * ページ要求ごとに、メンテナンス状態を `event.context` に置く（F10.1。CMP-261224-2207）。
 * 完全メンテナンス中の覆う画面は 503 で返す（`/__nuxt_error` の描画を含む）。
 * 公開 API が遅い・止まっているときも SSR を長く待たせない（タイムアウト 2 秒。失敗しても描画は続ける）。
 */
const TTL_MS = 5_000
const TIMEOUT_MS = 2_000
const DEADLINE_MS = TIMEOUT_MS + 500

const read = createMaintenanceStatusReader({
  fetchStatus: async () => {
    const config = useRuntimeConfig()
    const base = (config.internalApiBase as string | undefined) || (config.public.apiBase as string)
    const res = await $fetch<{ data?: PublicMaintenanceStatus }>(
      '/api/v1/public/maintenance-status',
      { baseURL: base, timeout: TIMEOUT_MS, retry: 0 },
    )
    return res.data
  },
  now: () => Date.now(),
  ttlMs: TTL_MS,
  deadlineMs: DEADLINE_MS,
  logFailure: (error) => {
    console.error('[maintenance-status] SSR でメンテナンス状態を取得できませんでした', error)
  },
})

export default defineEventHandler(async (event) => {
  const pagePath = maintenancePagePath(event.method, event.path)
  if (pagePath === null) return
  // 裏の取り直しは、応答後も動けるよう実行環境に預ける（Nitro は waitUntil を持つ環境へそのまま渡す）
  event.context.maintenanceStatus = await read((pending) => event.waitUntil?.(pending))
  applyMaintenanceResponse(event, event.context.maintenanceStatus ?? null, pagePath, Date.now())
})
