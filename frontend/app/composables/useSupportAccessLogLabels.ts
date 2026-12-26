import type { SupportAccessLog } from '~/types/support-access'

/**
 * F10.9 サポート閲覧の閲覧記録の表示名（運営側・本人側の両画面で共有する）。
 * 種別（閲覧開始・閲覧・拒否された操作・閲覧終了）は必ず出す。開始・終了の行は画面（パス）も対象スコープも
 * 持たない（BE は NULL）ため、種別が無いと何の行か分からない（アリシゼーション ALIC-3）。
 */
export function useSupportAccessLogLabels() {
  const { t, te } = useI18n()

  function eventKindLabel(kind?: string | null): string {
    if (!kind) return ''
    const key = `supportAccess.eventKind.${kind}`
    return te(key) ? t(key) : kind
  }

  function scopeLabel(log: SupportAccessLog): string {
    if (!log.scopeType) return ''
    const key = `supportAccess.scopeType.${log.scopeType}`
    const base = te(key) ? t(key) : log.scopeType
    return log.scopeId == null ? base : `${base} #${log.scopeId}`
  }

  return { eventKindLabel, scopeLabel }
}
