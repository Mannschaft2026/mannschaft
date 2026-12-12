import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import BackButton from '~/components/BackButton.vue'
import AttendanceNotices from '~/pages/teams/[slug]/school-attendance/notices.vue'

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'class-blue' } }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'),
  error: ref(null),
  load: vi.fn(),
  onOk: vi.fn(),
}))
mockNuxtImport('useFamilyAttendanceNotice', () => () => ({
  noticeList: ref(null),
  loading: ref(false),
  processing: ref(false),
  loadTeamNotices: vi.fn(),
  acknowledge: vi.fn(),
  apply: vi.fn(),
}))

describe('教員の欠席連絡の戻り先（CMP-261001-0632）', () => {
  it('現在のチームのトップへ戻る', async () => {
    const wrapper = await mountSuspended(AttendanceNotices)
    const back = wrapper.getComponent(BackButton)

    expect(back.props('to')).toBe('/teams/class-blue')
    expect(back.get('a').attributes('href')).toBe('/teams/class-blue')
  })
})
