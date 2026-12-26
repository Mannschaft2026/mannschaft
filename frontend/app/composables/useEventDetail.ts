import type {
  CheckinResponse,
  EventDetailResponse,
  EventRsvpResponseItem,
  EventRsvpSummary,
  RegistrationResponse,
  RsvpResponse,
  TimetableItemResponse,
} from '~/types/event'

interface UseEventDetailOptions {
  scopeType: Ref<'team' | 'organization'>
  scopeId: Ref<string>
  eventId: Ref<number>
}

export function useEventDetail({ scopeType, scopeId, eventId }: UseEventDetailOptions) {
  const eventApi = useEventApi()
  const rsvpApi = useEventRsvpApi()
  const notification = useNotification()
  const authStore = useAuthStore()
  const { t } = useI18n()

  const event = ref<EventDetailResponse | null>(null)
  const registrations = ref<RegistrationResponse[]>([])
  const checkins = ref<CheckinResponse[]>([])
  const timetableItems = ref<TimetableItemResponse[]>([])
  const rsvpList = ref<EventRsvpResponseItem[]>([])
  const rsvpSummary = ref<EventRsvpSummary | null>(null)
  // 認証ユーザーの RSVP 回答を rsvpList から派生させる
  const myRsvpResponse = computed<RsvpResponse | null>(() => {
    const currentUserId = authStore.currentUser?.id
    if (!currentUserId) return null
    const mine = rsvpList.value.find((item) => item.userId === currentUserId)
    return mine?.response ?? null
  })
  const loading = ref(true)

  async function loadEvent() {
    loading.value = true
    try {
      const res = await eventApi.getEvent(scopeType.value, scopeId.value, eventId.value)
      event.value = res.data
    } catch {
      notification.error(t('event.page.load_failed'))
    } finally {
      loading.value = false
    }
  }

  async function loadRegistrations() {
    try {
      const res = await eventApi.listRegistrations(eventId.value)
      registrations.value = res.data
    } catch {
      registrations.value = []
    }
  }

  async function loadCheckins() {
    try {
      const res = await eventApi.listCheckins(eventId.value)
      checkins.value = res.data
    } catch {
      checkins.value = []
    }
  }

  async function loadTimetable() {
    try {
      const res = await eventApi.getTimetable(eventId.value)
      timetableItems.value = res.data
    } catch {
      timetableItems.value = []
    }
  }

  async function loadRsvp() {
    if (!event.value || (event.value.registration?.attendanceMode ?? 'NONE') !== 'RSVP') return
    try {
      const [listRes, summaryRes] = await Promise.all([
        rsvpApi.fetchRsvpList(scopeType.value, scopeId.value, eventId.value),
        rsvpApi.fetchRsvpSummary(scopeType.value, scopeId.value, eventId.value),
      ])
      rsvpList.value = listRes.data
      rsvpSummary.value = summaryRes.data
    } catch {
      rsvpList.value = []
      rsvpSummary.value = null
    }
  }

  async function publishEvent() {
    if (!confirm(t('event.page.notice.publish_confirm'))) return
    try {
      await eventApi.publishEvent(scopeType.value, scopeId.value, eventId.value)
      notification.success(t('event.page.notice.published'))
      await loadEvent()
    } catch {
      notification.error(t('event.page.notice.publish_failed'))
    }
  }

  async function cancelEvent() {
    if (!confirm(t('event.page.notice.cancel_confirm'))) return
    try {
      await eventApi.cancelEvent(scopeType.value, scopeId.value, eventId.value)
      notification.success(t('event.page.notice.cancelled'))
      await loadEvent()
    } catch {
      notification.error(t('event.page.notice.cancel_failed'))
    }
  }

  async function closeRegistration() {
    try {
      await eventApi.closeRegistration(scopeType.value, scopeId.value, eventId.value)
      notification.success(t('event.page.notice.registration_closed'))
      await loadEvent()
    } catch {
      notification.error(t('event.page.notice.close_failed'))
    }
  }

  async function openRegistration() {
    try {
      await eventApi.openRegistration(scopeType.value, scopeId.value, eventId.value)
      notification.success(t('event.page.notice.registration_reopened'))
      await loadEvent()
    } catch {
      notification.error(t('event.page.notice.reopen_failed'))
    }
  }

  async function approveRegistration(regId: number) {
    try {
      await eventApi.approveRegistration(eventId.value, regId)
      notification.success(t('event.page.notice.approved'))
      await loadRegistrations()
    } catch {
      notification.error(t('event.page.notice.approve_failed'))
    }
  }

  async function rejectRegistration(regId: number) {
    try {
      await eventApi.rejectRegistration(eventId.value, regId)
      notification.success(t('event.page.notice.rejected'))
      await loadRegistrations()
    } catch {
      notification.error(t('event.page.notice.reject_failed'))
    }
  }

  async function init() {
    await loadEvent()
    await Promise.all([loadRegistrations(), loadCheckins(), loadTimetable(), loadRsvp()])
  }

  return {
    event,
    registrations,
    checkins,
    timetableItems,
    rsvpList,
    rsvpSummary,
    myRsvpResponse,
    loading,
    loadEvent,
    loadRsvp,
    publishEvent,
    cancelEvent,
    closeRegistration,
    openRegistration,
    approveRegistration,
    rejectRegistration,
    init,
  }
}
