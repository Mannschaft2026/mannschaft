import dayjs from 'dayjs'

type Translate = (key: string) => string

const STATUSES = ['DRAFT', 'PUBLISHED', 'REGISTRATION_OPEN', 'REGISTRATION_CLOSED', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'CLOSED']
const REGISTRATION_STATUSES = ['PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'WAITLISTED']
const CHECKIN_TYPES = ['STAFF_SCAN', 'SELF', 'ROLL_CALL', 'ROLL_CALL_BATCH', 'PROXY']

export function statusSeverity(status: string) {
  switch (status) {
    case 'DRAFT':
      return 'secondary'
    case 'PUBLISHED':
      return 'success'
    case 'CANCELLED':
      return 'danger'
    case 'CLOSED':
      return 'warn'
    default:
      return 'info'
  }
}

/** 開催状態の表示名。辞書に無い状態はコードのまま返す。 */
export function statusLabel(status: string, t: Translate): string {
  return STATUSES.includes(status) ? t(`event.page.status.${status}`) : status
}

/** 参加登録の状態の表示名。辞書に無い状態はコードのまま返す。 */
export function regStatusLabel(status: string, t: Translate): string {
  return REGISTRATION_STATUSES.includes(status) ? t(`event.page.registration_status.${status}`) : status
}

export function regStatusSeverity(status: string) {
  switch (status) {
    case 'PENDING':
      return 'warn'
    case 'APPROVED':
      return 'success'
    case 'REJECTED':
      return 'danger'
    case 'CANCELLED':
      return 'secondary'
    default:
      return 'info'
  }
}

/** チェックイン方法の表示名。辞書に無い種別はコードのまま返す。 */
export function checkinTypeLabel(type: string, t: Translate): string {
  return CHECKIN_TYPES.includes(type) ? t(`event.page.checkin_type.${type}`) : type
}

export function formatDateTime(dateStr: string | null, timezone = 'Asia/Tokyo'): string {
  if (!dateStr) return '—'
  return dayjs(dateStr).tz(timezone).format('YYYY/MM/DD HH:mm')
}
