import dayjs from 'dayjs'

/** 申請の状態（DRAFT〜WITHDRAWN）とステップの状態（WAITING〜SKIPPED）の文言と色。BE の値が正。 */
const STATUS_STYLES = {
  DRAFT: { key: 'workflow.common.status_draft', severity: 'secondary' },
  PENDING: { key: 'workflow.common.status_pending', severity: 'info' },
  IN_PROGRESS: { key: 'workflow.common.status_in_progress', severity: 'info' },
  APPROVED: { key: 'workflow.common.status_approved', severity: 'success' },
  REJECTED: { key: 'workflow.common.status_rejected', severity: 'danger' },
  CANCELLED: { key: 'workflow.common.status_cancelled', severity: 'secondary' },
  WITHDRAWN: { key: 'workflow.common.status_withdrawn', severity: 'warn' },
  WAITING: { key: 'workflow.common.status_waiting', severity: 'secondary' },
  SKIPPED: { key: 'workflow.common.status_skipped', severity: 'secondary' },
} as const

type WorkflowStatusValue = keyof typeof STATUS_STYLES

/** 申請一覧の絞り込みに出す状態（ステップ専用の WAITING・SKIPPED は含めない）。 */
export const WORKFLOW_REQUEST_STATUSES = [
  'DRAFT', 'PENDING', 'IN_PROGRESS', 'APPROVED', 'REJECTED', 'CANCELLED', 'WITHDRAWN',
] as const

export function useWorkflowStatus() {
  const { t } = useI18n()
  const { userTimezone } = useDatetime()
  function statusSeverity(status: string) {
    return STATUS_STYLES[status as WorkflowStatusValue]?.severity ?? 'info'
  }

  function statusLabel(status: string) {
    const style = STATUS_STYLES[status as WorkflowStatusValue]
    return style ? t(style.key) : status
  }

  function decisionLabel(decision: string | null) {
    switch (decision) {
      case 'APPROVED':
        return t('workflow.common.decision_approved')
      case 'REJECTED':
        return t('workflow.common.decision_rejected')
      default:
        return t('workflow.common.decision_none')
    }
  }

  function formatDateTime(dateStr: string | null): string {
    if (!dateStr) return '—'
    return dayjs(dateStr).tz(userTimezone.value).format('YYYY/MM/DD HH:mm')
  }

  return { statusSeverity, statusLabel, decisionLabel, formatDateTime }
}
