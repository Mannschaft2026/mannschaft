import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import EventDetail from '~/components/event/EventDetail.vue'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 先行リリース A4-2 T4（CMP-261201-2347）: 点呼シート（範囲外 /teams/*\/events/*\/roll-call）への導線は、
 * 閉鎖中・閉鎖状態が未取得のときは点呼タブごと出さない。開放中は従来どおり出す。
 */
mockNuxtImport('useEventDetail', () => () => ({
  event: ref({ id: 9, meta: { status: 'IN_PROGRESS' }, content: { subtitle: 'E' }, registration: { attendanceMode: 'NONE' } }),
  registrations: ref([]),
  checkins: ref([]),
  timetableItems: ref([]),
  rsvpList: ref([]),
  rsvpSummary: ref(null),
  myRsvpResponse: ref(null),
  loading: ref(false),
  loadEvent: vi.fn(),
  loadRsvp: vi.fn(),
  publishEvent: vi.fn(),
  cancelEvent: vi.fn(),
  closeRegistration: vi.fn(),
  openRegistration: vi.fn(),
  approveRegistration: vi.fn(),
  rejectRegistration: vi.fn(),
  init: vi.fn().mockResolvedValue(undefined),
}))
mockNuxtImport('useDismissal', () => () => ({ status: ref(null), loadStatus: vi.fn() }))
mockNuxtImport('useEventChatChannel', () => () => ({ getEventChannel: vi.fn().mockResolvedValue(null) }))

const stubs = {
  AdvanceNoticeList: true,
  LateAbsenceNoticeBar: true,
  DismissalDialog: true,
  DismissalStatusBadge: true,
  EventDelegationAdminPanel: true,
  RsvpWidget: true,
}

function setClosure(state: ClosureState) {
  const store = useFeatureFlagStore()
  store.closureState = state
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
}

async function mountDetail() {
  const wrapper = await mountSuspended(EventDetail, {
    props: { scopeType: 'team', scopeId: 'fc', eventId: 9, canEdit: true },
    global: { stubs },
  })
  await flushPromises()
  return wrapper
}

describe('EventDetail（点呼タブ）', () => {
  let tabLabel = ''
  let timetableLabel = ''
  beforeEach(() => {
    const { $i18n } = useNuxtApp()
    tabLabel = $i18n.t('event.rollCall.tab')
    expect(tabLabel).not.toBe('event.rollCall.tab')
    timetableLabel = $i18n.t('event.page.tab.timetable')
    expect(timetableLabel).not.toBe('event.page.tab.timetable')
  })

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では点呼タブを出さない', async (state) => {
    setClosure(state)
    const wrapper = await mountDetail()
    expect(wrapper.text()).toContain(timetableLabel)
    expect(wrapper.text()).not.toContain(tabLabel)
  })

  it('閉鎖が開なら点呼タブを出す', async () => {
    setClosure('open')
    const wrapper = await mountDetail()
    expect(wrapper.text()).toContain(tabLabel)
  })
})
