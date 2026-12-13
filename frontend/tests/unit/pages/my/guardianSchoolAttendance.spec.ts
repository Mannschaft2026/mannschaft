import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Select from 'primevue/select'
import { nextTick, reactive, ref } from 'vue'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import GuardianSchoolAttendance from '~/pages/my/school-attendance/[studentUserId].vue'
import FamilyAbsenceNoticeForm from '~/components/school/FamilyAbsenceNoticeForm.vue'

const route = reactive({ params: { studentUserId: '101' } })
mockNuxtImport('useRoute', () => () => route)

const classes = [
  { teamId: 11, teamName: 'Class A' },
  { teamId: 22, teamName: 'Class B' },
]

function timeline(studentUserId: number, attendanceDate: string, availableClasses = classes) {
  return {
    studentUserId,
    attendanceDate,
    classes: availableClasses,
    periods: availableClasses.map(({ teamId }) => ({
      teamId, periodNumber: 1, status: 'PARTIAL', subjectName: `Lesson ${studentUserId}/${teamId}`, lateMinutes: 5,
    })),
  }
}

const getChildTimeline = vi.fn<(id: number, date: string, signal: AbortSignal) => Promise<ReturnType<typeof timeline>>>()
mockNuxtImport('usePeriodAttendanceApi', () => () => ({ getChildTimeline }))

const recipients = [
  { careRecipientUserId: 101, careRecipientDisplayName: 'Child A', status: 'ACTIVE', careCategory: 'MINOR' },
  { careRecipientUserId: 202, careRecipientDisplayName: 'Child B', status: 'ACTIVE', careCategory: 'MINOR' },
]
const getMyRecipients = vi.fn(async () => ({ data: recipients }))
mockNuxtImport('useCareLinkApi', () => () => ({ getMyRecipients }))

const submitNotice = vi.fn(async () => true)
mockNuxtImport('useFamilyAttendanceNoticeForm', () => () => ({ submitting: ref(false), submitNotice }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn(), captureError: vi.fn() }))

async function mountPage() {
  const wrapper = await mountSuspended(GuardianSchoolAttendance)
  await flushPromises()
  return wrapper
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((complete) => { resolve = complete })
  return { promise, resolve }
}

describe('保護者の子ども別学校出欠', () => {
  beforeAll(async () => {
    getChildTimeline.mockImplementation(async (id, date) => timeline(id, date))
    const wrapper = await mountPage()
    wrapper.unmount()
  })

  beforeEach(() => {
    route.params.studentUserId = '101'
    getMyRecipients.mockReset().mockResolvedValue({ data: recipients })
    getChildTimeline.mockReset().mockImplementation(async (id, date) => timeline(id, date))
    submitNotice.mockClear()
  })

  it('複数クラスの同じ時限を区別し、明示したクラスと子の組で遅刻連絡を送る', async () => {
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('Child A')
    expect(wrapper.text()).toContain('Lesson 101/11')
    expect(wrapper.text()).toContain('Lesson 101/22')
    await wrapper.get('[data-testid="guardian-school-notice-open"]').trigger('click')
    expect(wrapper.findComponent(FamilyAbsenceNoticeForm).exists()).toBe(false)

    wrapper.getComponent(Select).vm.$emit('update:modelValue', 11)
    await nextTick()
    await wrapper.getComponent(FamilyAbsenceNoticeForm).get('textarea').setValue('Unsent draft for Class A')

    wrapper.getComponent(Select).vm.$emit('update:modelValue', 22)
    await nextTick()
    const form = wrapper.getComponent(FamilyAbsenceNoticeForm)
    expect(form.props('teamId')).toBe('22')
    expect(form.props('studentUserId')).toBe(101)
    expect((form.get('textarea').element as HTMLTextAreaElement).value).toBe('')
    const noticeTypes = form.get('[data-testid="family-notice-type"]').findAll('button')
    expect(noticeTypes).toHaveLength(2)
    await noticeTypes[1]!.trigger('click')
    await form.get('input[type="time"]').setValue('09:30')
    await form.get('[data-testid="family-notice-submit"]').trigger('click')

    expect(submitNotice).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      teamId: '22', studentUserId: 101, attendanceDate: getChildTimeline.mock.calls[0]![1],
      noticeType: 'LATE', expectedArrivalTime: '09:30',
    }))
    wrapper.unmount()
  })

  it('候補なしと時限記録なしを区別し、連絡フォームを提供しない', async () => {
    getChildTimeline.mockImplementation(async (id, date) => timeline(id, date, []))
    const wrapper = await mountPage()

    expect(wrapper.get('[data-testid="guardian-school-no-periods"]').text()).not.toBe('')
    expect(wrapper.get('[data-testid="guardian-school-no-classes"]').text()).not.toBe('')
    expect(wrapper.find('[data-testid="guardian-school-notice-open"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="guardian-timeline-error"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('選んだ子や日付が変わると旧レコードとフォームを消し、遅れて返る旧応答を表示しない', async () => {
    getChildTimeline.mockImplementation(async (id, date) => timeline(id, date, classes.slice(0, 1)))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="guardian-school-notice-open"]').trigger('click')
    const firstForm = wrapper.getComponent(FamilyAbsenceNoticeForm)
    expect(firstForm.props('teamId')).toBe('11')
    await firstForm.get('textarea').setValue('Do not retain this note')

    const old = deferred<ReturnType<typeof timeline>>()
    const current = deferred<ReturnType<typeof timeline>>()
    getChildTimeline.mockReturnValueOnce(old.promise).mockReturnValueOnce(current.promise)
    const date = '2031-04-08'
    await wrapper.get('[data-testid="guardian-school-timeline-date"]').setValue(date)
    route.params.studentUserId = '202'
    await flushPromises()

    expect(wrapper.findComponent(FamilyAbsenceNoticeForm).exists()).toBe(false)
    expect(wrapper.text()).not.toContain('Lesson 101/11')
    expect(wrapper.text()).not.toContain('Child A')
    expect(getChildTimeline.mock.calls.at(-2)?.[2].aborted).toBe(true)

    current.resolve(timeline(202, date, classes.slice(1)))
    old.resolve(timeline(101, date))
    await flushPromises()

    expect(wrapper.text()).toContain('Child B')
    expect(wrapper.text()).toContain('Lesson 202/22')
    expect(wrapper.text()).not.toContain('Lesson 101/11')
    await wrapper.get('[data-testid="guardian-school-notice-open"]').trigger('click')
    const nextForm = wrapper.getComponent(FamilyAbsenceNoticeForm)
    expect(nextForm.props('studentUserId')).toBe(202)
    expect(nextForm.props('teamId')).toBe('22')
    expect((nextForm.get('textarea').element as HTMLTextAreaElement).value).toBe('')
    wrapper.unmount()
  })

  it('ケアリンク解除後のAPI拒否では表示済みの子の情報と送信導線を残さない', async () => {
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('Lesson 101/11')
    getChildTimeline.mockRejectedValueOnce({ statusCode: 403 })

    await wrapper.get('[data-testid="guardian-school-timeline-date"]').setValue('2031-04-09')
    await flushPromises()

    expect(wrapper.find('[data-testid="guardian-timeline-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('Lesson 101/11')
    expect(wrapper.text()).not.toContain('Child A')
    expect(wrapper.find('[data-testid="guardian-school-notice-open"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('子どもカードの対象判定が完了するまで出欠を表示せず、対象外の直リンクを拒否する', async () => {
    const eligibility = deferred<{ data: typeof recipients }>()
    getMyRecipients.mockReturnValueOnce(eligibility.promise)
    const wrapper = await mountPage()

    expect(wrapper.text()).not.toContain('Child A')
    expect(wrapper.text()).not.toContain('Lesson 101/11')

    eligibility.resolve({ data: [{ ...recipients[0]!, careCategory: 'GENERAL_FAMILY' }] })
    await flushPromises()

    expect(wrapper.find('[data-testid="guardian-timeline-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('Child A')
    expect(wrapper.text()).not.toContain('Lesson 101/11')
    expect(wrapper.find('[data-testid="guardian-school-notice-open"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
