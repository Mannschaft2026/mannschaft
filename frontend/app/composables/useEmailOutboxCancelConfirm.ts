/** 送信待ちメールの取り消しは本文も消去され元に戻せないため、実行前に確認を挟む。 */
export function useEmailOutboxCancelConfirm() {
  const { t } = useI18n()
  const { confirmAction } = useConfirmDialog()

  return (onAccept: () => Promise<void>) =>
    confirmAction({
      header: t('email_outbox.cancel_confirm.header'),
      message: t('email_outbox.cancel_confirm.message'),
      acceptLabel: t('email_outbox.cancel_confirm.accept'),
      rejectLabel: t('email_outbox.cancel_confirm.reject'),
      onAccept,
    })
}
