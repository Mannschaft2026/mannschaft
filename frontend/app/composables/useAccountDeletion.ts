export function useAccountDeletion() {
  const authStore = useAuthStore()
  const { t } = useI18n()
  const showDeletionPreviewDialog = ref(false)
  const deletionPreviewDialogRef = ref<{ reloadPreview: () => Promise<void> } | null>(null)
  const api = useApi()
  const notification = useNotification()

  let deletionInProgress = false
  let deletionAccepted = false

  async function handleDeleteAccount(currentPassword: string | null) {
    if (deletionInProgress) return
    deletionInProgress = true

    try {
      await api('/api/v1/users/me', {
        method: 'DELETE',
        body: { currentPassword: currentPassword ?? null },
      })
      // 受付後はログイン画面への遷移が終わるまで再送信しない。
      deletionAccepted = true
      notification.success(t('settings.delete_account.delete_success'))
      authStore.logout()
      setTimeout(() => navigateTo('/login'), 2000)
    } catch (err) {
      // 柱①「ADMINゼロ根治」§14: 唯一ADMINスコープが残っている場合、BE は 409 GDPR_011 を返す。
      // 握りつぶさず、退会プレビューダイアログを開き直して後任指名・アーカイブの導線を再提示する。
      const code = (err as { data?: { error?: { code?: string } } })?.data?.error?.code
      if (code === 'GDPR_011') {
        notification.error(t('settings.delete_account.gdpr_011_error'))
        showDeletionPreviewDialog.value = true
        await deletionPreviewDialogRef.value?.reloadPreview()
        return
      }
      notification.error(t('settings.delete_account.delete_error'))
    } finally {
      if (!deletionAccepted) deletionInProgress = false
    }
  }

  return { handleDeleteAccount, showDeletionPreviewDialog, deletionPreviewDialogRef }
}
