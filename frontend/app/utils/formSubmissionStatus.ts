import type { SubmissionStatus } from '~/types/form'

/** BE の SubmissionStatus と同じ並び。文言は forms.submission_status.{状態}。 */
export const SUBMISSION_STATUSES: readonly SubmissionStatus[] = [
  'DRAFT',
  'SUBMITTED',
  'APPROVED',
  'REJECTED',
  'RETURNED',
]

/** PrimeVue の Tag の severity。辞書に無い状態は info。 */
export function submissionStatusSeverity(status: string) {
  switch (status) {
    case 'DRAFT':
      return 'secondary'
    case 'APPROVED':
      return 'success'
    case 'REJECTED':
      return 'danger'
    case 'RETURNED':
      return 'warn'
    default:
      return 'info'
  }
}
