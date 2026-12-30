import type { components } from '~/types/generated'

/** メンテナンスモードの画面側で共有する定義（F10.1。CMP-261224-2207）。 */

export type MaintenanceOperationMode = 'NORMAL' | 'READ_ONLY' | 'MAINTENANCE'
export type MaintenanceNotice = components['schemas']['PublicMaintenanceNoticeResponse']
export interface MaintenanceStatus {
  mode: MaintenanceOperationMode
  endsAt?: string
  upcoming: MaintenanceNotice[]
}

/** 閲覧のみ（ADMIN_010）・完全メンテナンス（ADMIN_011）の 503 のエラーコード。 */
export const SERVICE_READ_ONLY_CODE = 'ADMIN_010'
export const SERVICE_UNDER_MAINTENANCE_CODE = 'ADMIN_011'

export function isMaintenanceErrorCode(code: unknown): boolean {
  return code === SERVICE_READ_ONLY_CODE || code === SERVICE_UNDER_MAINTENANCE_CODE
}

/** メンテナンスで止められた要求の失敗か（不具合ではないので、エラー報告の対象にしない）。 */
export function isMaintenanceRejection(error: unknown): boolean {
  const e = error as { statusCode?: unknown; data?: { error?: { code?: unknown } } } | null | undefined
  return e?.statusCode === 503 && isMaintenanceErrorCode(e.data?.error?.code)
}

/** 公開 API の `data` を検査する。壊れた応答は null（呼び出し側は直前の状態を保つ）。 */
export function parseMaintenanceStatus(data: unknown): MaintenanceStatus | null {
  if (typeof data !== 'object' || data === null) return null
  const { mode, endsAt, upcoming } = data as components['schemas']['PublicMaintenanceStatusResponse']
  if (mode !== 'NORMAL' && mode !== 'READ_ONLY' && mode !== 'MAINTENANCE') return null
  if (!Array.isArray(upcoming)) return null
  return { mode, endsAt: typeof endsAt === 'string' ? endsAt : undefined, upcoming }
}

/**
 * 完全メンテナンスの案内で覆わない画面。運営者が入り直して通常稼働へ戻すための経路
 * （ログイン・2段階認証・管理画面）。区切りの単位で判定する。
 */
export function isMaintenanceExemptPath(path: string): boolean {
  const normalized = path.replace(/\/+$/, '') || '/'
  if (normalized === '/login' || normalized === '/2fa-verify') return true
  return ['/admin', '/system-admin'].some((p) => normalized === p || normalized.startsWith(`${p}/`))
}

/**
 * 利用者の保存操作ではない書き込み（画面を開いた・通知を押しただけで走る既読化や計上）の指定。
 * `useApi` の要求に展開すると、閲覧のみ・停止中に断られても何も知らせない（通常時の失敗の扱いは変えない）。
 */
export const AUTOMATIC_WRITE = { userInitiated: false } as const
