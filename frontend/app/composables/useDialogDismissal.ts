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
 * `heldShown`: 隠れていた持ち分が表示されたので選択に加えた。
 */
export type DismissReason = 'gone' | 'changed' | 'refreshed' | 'reloaded' | 'forbidden' | 'pruned' | 'roleReverted' | 'inputRestored' | 'heldShown'

/**
 * 閉じる・初期化する理由の対応表（この 1 か所だけ）。入力を捨ててよい根拠（`discards`）は、対象が変わった（`target`）か
 * 操作権限を失った（`permission`）の確定だけ。`nothing` は入力を捨てない（空の入力で閉じる・一部を直して残す）。
 * 取得の一時的な失敗・判定できない照合は理由にならないので、表に無い（`useDialogRetention` が入力を保つ）。
 */
export const DISMISSALS: Record<DismissReason, { key: string, severity: 'error' | 'warn', discards: 'target' | 'permission' | 'nothing' }> = {
  gone: { key: 'teamAffiliations.group_form.closed_deleted', severity: 'error', discards: 'target' },
  changed: { key: 'teamAffiliations.group_form.changed_elsewhere', severity: 'error', discards: 'target' },
  refreshed: { key: 'teamAffiliations.group_form.refreshed_changed', severity: 'warn', discards: 'target' },
  forbidden: { key: 'teamAffiliations.group_form.closed_not_editable', severity: 'warn', discards: 'permission' },
  reloaded: { key: 'teamAffiliations.group_form.closed_reloaded', severity: 'warn', discards: 'nothing' },
  pruned: { key: 'teamAffiliations.group_form.pruned_selection', severity: 'warn', discards: 'nothing' },
  roleReverted: { key: 'teamAffiliations.group_form.role_reverted', severity: 'warn', discards: 'nothing' },
  inputRestored: { key: 'teamAffiliations.group_form.input_restored', severity: 'warn', discards: 'nothing' },
  heldShown: { key: 'teamAffiliations.group_form.held_shown', severity: 'warn', discards: 'nothing' },
}

export function useDialogDismissal() {
  const notification = useNotification()
  const { t } = useI18n()
  /** `isOpen` でなければ何もしない（同じ出来事を複数の監視が見ても、知らせるのは 1 回）。 */
  return (reason: DismissReason, isOpen: boolean, close?: () => void): void => {
    if (!isOpen) return
    close?.()
    const { key, severity } = DISMISSALS[reason]
    notification[severity](t(key))
  }
}
