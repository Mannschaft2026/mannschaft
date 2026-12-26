/**
 * 開いているダイアログの対象や前提が、利用者の操作ではなく取り直しで失われたときの唯一の扱い（陣 A4-7 T8a。
 * CMP-261217-2355）。閉じる・理由を知らせる（入力が捨てられる理由になる）を一緒に行い、黙って閉じる経路を作らない。
 * 利用者自身の操作（キャンセル・別の画面への移動・スコープ切替）と、画面に取得失敗の表示が出る場合には使わない。
 */

/**
 * `gone`: 対象が削除された／`changed`: 見ていた内容が変わった／`refreshed`: 変わった内容で入力を初期化した（閉じない）／
 * `reloaded`: 一覧の取り直しで閉じた／`forbidden`: 操作できることを確かめられなくなった／
 * `pruned`: 取り直しで使えなくなった分を入力・選択から外した（閉じない）／
 * `roleReverted`: 保持する権限に合わせて対象ロールと選択を戻した／`inputRestored`: 開放を確認できて利用者の入力に戻した／
 * `heldShown`: 隠れていた持ち分が表示されたので選択に加えた／`unverified`: 対象の今の内容を確かめられず閉じた。
 */
export type DismissReason = 'gone' | 'changed' | 'refreshed' | 'reloaded' | 'forbidden' | 'pruned' | 'roleReverted' | 'inputRestored' | 'heldShown' | 'unverified'

const MESSAGES: Record<DismissReason, { key: string, severity: 'error' | 'warn' }> = {
  gone: { key: 'teamAffiliations.group_form.closed_deleted', severity: 'error' },
  changed: { key: 'teamAffiliations.group_form.changed_elsewhere', severity: 'error' },
  refreshed: { key: 'teamAffiliations.group_form.refreshed_changed', severity: 'warn' },
  reloaded: { key: 'teamAffiliations.group_form.closed_reloaded', severity: 'warn' },
  forbidden: { key: 'teamAffiliations.group_form.closed_not_editable', severity: 'warn' },
  pruned: { key: 'teamAffiliations.group_form.pruned_selection', severity: 'warn' },
  roleReverted: { key: 'teamAffiliations.group_form.role_reverted', severity: 'warn' },
  inputRestored: { key: 'teamAffiliations.group_form.input_restored', severity: 'warn' },
  unverified: { key: 'teamAffiliations.group_form.unverified_reload', severity: 'error' },
  heldShown: { key: 'teamAffiliations.group_form.held_shown', severity: 'warn' },
}

export function useDialogDismissal() {
  const notification = useNotification()
  const { t } = useI18n()
  /** `isOpen` でなければ何もしない（同じ出来事を複数の監視が見ても、知らせるのは 1 回）。 */
  return (reason: DismissReason, isOpen: boolean, close?: () => void): void => {
    if (!isOpen) return
    close?.()
    const { key, severity } = MESSAGES[reason]
    notification[severity](t(key))
  }
}
