import type { IncidentStatus } from '~/types/incident'

/** インシデントの状態（仕様の遷移順）。 */
export const INCIDENT_STATUSES: readonly IncidentStatus[] = [
  'REPORTED',
  'ACKNOWLEDGED',
  'IN_PROGRESS',
  'RESOLVED',
  'CONFIRMED',
  'REOPENED',
  'CLOSED',
]

const STATUS_CLASSES: Record<IncidentStatus, string> = {
  REPORTED: 'bg-blue-100 text-blue-700 dark:bg-blue-900 dark:text-blue-300',
  ACKNOWLEDGED: 'bg-indigo-100 text-indigo-700 dark:bg-indigo-900 dark:text-indigo-300',
  IN_PROGRESS: 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300',
  RESOLVED: 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300',
  CONFIRMED: 'bg-teal-100 text-teal-700 dark:bg-teal-900 dark:text-teal-300',
  REOPENED: 'bg-orange-100 text-orange-700 dark:bg-orange-900 dark:text-orange-300',
  CLOSED: 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-400',
}

/** インシデントの状態の表示名と色（一覧と詳細で共用する）。 */
export function useIncidentStatus() {
  const { t } = useI18n()
  return {
    getStatusLabel: (status: IncidentStatus): string =>
      t(`incident.page.status_${status.toLowerCase()}`),
    getStatusClass: (status: IncidentStatus): string => STATUS_CLASSES[status],
  }
}
