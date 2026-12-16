import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import StudentTimelineCard from '~/components/school/StudentTimelineCard.vue'
import type { components } from '~/types/generated'

const realResponse = {
  studentUserId: 24,
  attendanceDate: '2026-10-01',
  periods: [{ periodNumber: 1, status: 'ATTENDING', comment: '時限の記録' }],
} satisfies components['schemas']['StudentTimelineResponse']

function mountTimeline(payload: components['schemas']['StudentTimelineResponse']) {
  return mountSuspended(StudentTimelineCard, { props: { timeline: payload } })
}

describe('StudentTimelineCard の本人タイムライン契約（CMP-261001-0632）', () => {
  it('対象日としてAPIの attendanceDate を表示する', async () => {
    const wrapper = await mountTimeline(realResponse)

    expect(wrapper.text()).toContain('2026-10-01')
  })

  it('日次情報を推測せず時限の状態・コメントを表示する', async () => {
    const wrapper = await mountTimeline(realResponse)

    expect(wrapper.text()).not.toContain('school.attendance.status.undefined')
    expect(wrapper.text()).not.toContain('Daily Status')
    expect(wrapper.text()).toContain('Present')
    expect(wrapper.text()).toContain('時限の記録')
  })

  it('時限0件は空表示となり日次状態の有無を推測しない', async () => {
    const wrapper = await mountTimeline({ ...realResponse, periods: [] })

    expect(wrapper.text()).toContain('No period data available')
    expect(wrapper.text()).not.toContain('school.attendance.status.undefined')
  })
})
