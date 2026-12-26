import type { IncidentPriority, IncidentStatus } from '~/types/incident'

/** 状態の並び（BE の IncidentStatus と同じ7値）。 */
const STATUSES: IncidentStatus[] = [
  'REPORTED', 'ACKNOWLEDGED', 'IN_PROGRESS', 'RESOLVED', 'CONFIRMED', 'REOPENED', 'CLOSED',
]
const PRIORITIES: IncidentPriority[] = ['LOW', 'MEDIUM', 'HIGH', 'CRITICAL']

const STATUS_CLASSES: Record<IncidentStatus, string> = {
  REPORTED: 'bg-blue-100 text-blue-700 dark:bg-blue-900 dark:text-blue-300',
  ACKNOWLEDGED: 'bg-purple-100 text-purple-700 dark:bg-purple-900 dark:text-purple-300',
  IN_PROGRESS: 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300',
  RESOLVED: 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300',
  CONFIRMED: 'bg-teal-100 text-teal-700 dark:bg-teal-900 dark:text-teal-300',
  REOPENED: 'bg-pink-100 text-pink-700 dark:bg-pink-900 dark:text-pink-300',
  CLOSED: 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-400',
}
const PRIORITY_CLASSES: Record<IncidentPriority, string> = {
  LOW: 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300',
  MEDIUM: 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300',
  HIGH: 'bg-orange-100 text-orange-700 dark:bg-orange-900 dark:text-orange-300',
  CRITICAL: 'bg-red-100 text-red-700 dark:bg-red-900 dark:text-red-300',
}

/** インシデントの状態・優先度の表示（一覧・詳細・フォームで共有する）。 */
export function useIncidentLabels() {
  const { t } = useI18n()

  const getStatusLabel = (status: IncidentStatus): string => t(`incident.page.status_${status.toLowerCase()}`)
  const getStatusClass = (status: IncidentStatus): string => STATUS_CLASSES[status] ?? 'bg-surface-100'
  const getPriorityLabel = (priority: IncidentPriority): string => t(`incident.page.priority_${priority.toLowerCase()}`)
  const getPriorityClass = (priority: IncidentPriority): string => PRIORITY_CLASSES[priority] ?? 'bg-surface-100'

  const statusOptions = computed(() => STATUSES.map((value) => ({ label: getStatusLabel(value), value })))
  const priorityOptions = computed(() => PRIORITIES.map((value) => ({ label: getPriorityLabel(value), value })))

  return { statusOptions, priorityOptions, getStatusLabel, getStatusClass, getPriorityLabel, getPriorityClass }
}
