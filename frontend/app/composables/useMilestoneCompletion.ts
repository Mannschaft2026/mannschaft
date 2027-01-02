import type { MilestoneResponse } from '~/types/project'

/**
 * プロジェクト詳細（チーム・組織・個人）のマイルストーンの完了。
 *
 * 完了を取り消す API は無い。続けて押しても1度だけ送り、成功でも失敗でも読み直して、
 * 押した時点で変わったチェックの見た目をサーバーの状態に合わせる。
 *
 * @param complete 完了を送る
 * @param reload   画面を読み直す（失敗しても投げないこと）
 */
export function useMilestoneCompletion(
  complete: (milestoneId: number) => Promise<unknown>,
  reload: () => Promise<void>,
) {
  const { t } = useI18n()
  const { showError } = useNotification()
  const completing = ref(false)

  async function completeMilestone(milestone: MilestoneResponse) {
    if (completing.value) return
    completing.value = true
    try {
      await complete(milestone.id)
    } catch {
      showError(t('project.error.update_failed'))
    }
    await reload()
    completing.value = false
  }

  return { completing, completeMilestone }
}
