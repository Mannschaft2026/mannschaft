import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import BackButton from '~/components/BackButton.vue'
import FamilyAbsenceNoticeForm from '~/components/school/FamilyAbsenceNoticeForm.vue'
import AttendanceNotices from '~/pages/me/attendance/notices.vue'

mockNuxtImport('useFamilyAttendanceNoticeForm', () => () => ({
  submitting: ref(false),
  myNotices: ref([]),
  historyLoading: ref(false),
  submitNotice: vi.fn(),
  loadMyNotices: vi.fn(),
}))

describe('保護者連絡の戻り先と遅刻理由（CMP-261001-0632）', () => {
  it('戻るリンクの行き先が既存のマイページである', async () => {
    const wrapper = await mountSuspended(AttendanceNotices)
    const back = wrapper.getComponent(BackButton)

    expect(back.props('to')).toBe('/my')
    expect(back.get('a').attributes('href')).toBe('/my')
  })

  it('遅刻に切り替えるとラベルと選択欄が変わり、欠席に戻すと従来表示になる', async () => {
    const wrapper = await mountSuspended(FamilyAbsenceNoticeForm, {
      props: { teamId: 'test-class', studentUserId: 1 },
    })
    const kindButtons = wrapper.get('[data-testid="family-notice-type"]').findAll('button')
    const option = (label: string) => kindButtons.find(button => button.text() === label)!
    const reasonSelect = () => wrapper.getComponent({ name: 'Select' })
    const renderedLabels = () => wrapper.findAll('label').map(label => label.text())
    const absenceText = 'Absence Reason'
    const lateText = 'Reason for late arrival'

    expect(renderedLabels()).toContain(absenceText)
    expect(reasonSelect().props('placeholder')).toBe(absenceText)

    await option('Late Arrival').trigger('click')
    expect(renderedLabels()).toContain(lateText)
    expect(renderedLabels()).not.toContain(absenceText)
    expect(reasonSelect().props('placeholder')).toBe(lateText)

    await option('Absence').trigger('click')
    expect(renderedLabels()).toContain(absenceText)
    expect(reasonSelect().props('placeholder')).toBe(absenceText)
  })
})
