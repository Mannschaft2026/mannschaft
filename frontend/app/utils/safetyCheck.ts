import type { SafetyResponseStatus } from '~/types/safety'

/** 回答の選択肢（画面の並び順）。 */
export const SAFETY_RESPONSE_STATUSES: readonly SafetyResponseStatus[] = ['SAFE', 'NEED_SUPPORT', 'OTHER']

/** 回答率（0〜100 の整数）。対象が 0 人なら 0、発動後の退会などで回答が対象を超えても 100 を上限にする。 */
export function safetyResponseRate(respondedCount: number, totalTargetCount: number): number {
  if (totalTargetCount <= 0) return 0
  return Math.min(100, Math.round((respondedCount / totalTargetCount) * 100))
}

export function safetyStatusSeverity(status: string): 'success' | 'danger' | 'warn' {
  if (status === 'SAFE') return 'success'
  return status === 'NEED_SUPPORT' ? 'danger' : 'warn'
}

export function isSafetyResponseStatus(status: string): status is SafetyResponseStatus {
  return (SAFETY_RESPONSE_STATUSES as readonly string[]).includes(status)
}
