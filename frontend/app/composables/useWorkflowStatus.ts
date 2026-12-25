import dayjs from 'dayjs'

export function useWorkflowStatus() {
  const { t } = useI18n()
  const { userTimezone } = useDatetime()
  function statusSeverity(status: string) {
    switch (status) {
      case 'DRAFT':
        return 'secondary'
      case 'SUBMITTED':
        return 'info'
      case 'APPROVED':
        return 'success'
      case 'REJECTED':
        return 'danger'
      case 'WITHDRAWN':
        return 'warn'
      default:
        return 'info'
    }
  }

  function statusLabel(status: string) {
    switch (status) {
      case 'DRAFT':
        return t('workflow.common.status_draft')
      case 'SUBMITTED':
        return t('workflow.common.status_submitted')
      case 'APPROVED':
        return t('workflow.common.status_approved')
      case 'REJECTED':
        return t('workflow.common.status_rejected')
      case 'WITHDRAWN':
        return t('workflow.common.status_withdrawn')
      case 'PENDING':
        return t('workflow.common.status_pending')
      case 'COMPLETED':
        return t('workflow.common.status_completed')
      default:
        return status
    }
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
