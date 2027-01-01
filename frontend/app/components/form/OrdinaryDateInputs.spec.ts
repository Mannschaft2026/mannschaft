import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { nextTick, ref } from 'vue'
import DatePicker from 'primevue/datepicker'
import FormSubmissionForm from './FormSubmissionForm.vue'
import FormTemplateEditor from './FormTemplateEditor.vue'
import JobPostingForm from '../jobs/JobPostingForm.vue'
import JobNewPage from '~/pages/teams/[slug]/jobs/new.vue'
import JobEditPage from '~/pages/teams/[slug]/jobs/[jobId]/edit.vue'
import SurveyCreateDialog from '../survey/SurveyCreateDialog.vue'
import SurveyResponseForm from '../survey/SurveyResponseForm.vue'
import TimelinePostForm from '../timeline/TimelinePostForm.vue'
import TimelinePollForm from '../timeline/TimelinePollForm.vue'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import type { JobPostingFormState } from '~/components/jobs/JobPostingForm.vue'
import type { SurveyDetailResponse } from '~/types/survey'

const api = vi.hoisted(() => ({
  getTemplate: vi.fn(), getSubmission: vi.fn(), createSubmission: vi.fn(), updateSubmission: vi.fn(), listMySubmissions: vi.fn(),
  createTemplate: vi.fn(), updateTemplate: vi.fn(), createJob: vi.fn(), updateJob: vi.fn(), getJob: vi.fn(),
  createSurvey: vi.fn(), publishSurvey: vi.fn(), submitResponse: vi.fn(), getMyResponse: vi.fn(), createPost: vi.fn(),
}))
mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useJobPostingApi', () => () => api)
mockNuxtImport('useSurveyApi', () => () => api)
mockNuxtImport('useTimelineApi', () => () => api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), showSuccess: vi.fn(), showError: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}), resolveMessage: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-one', jobId: '10' } }))
// 求人 new/edit は useTeamAccessGate が先にチーム詳細を引くため、200 を返して本文の処理へ進ませる（F2a と同じ手当て）。
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'team-one', numericId: 1 } }) }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(false), loadPermissions: vi.fn() }))
mockNuxtImport('useFormDraft', () => () => ({ clear: vi.fn(), restore: () => null, savedFlash: ref(false) }))
applyDatePickerManualInputFix(DatePicker)

const stubs = {
  Dialog: { props: ['visible'], template: '<section v-if="visible" role="dialog"><slot /><slot name="footer" /></section>' },
  FeePreviewPanel: true, SurveyQuestionEditor: true, PageHeader: true, TimelineVideoUpload: true, teleport: true,
}
const fields = [1, 2].map(id => ({ id, fieldKey: `date${id}`, fieldLabel: `日付${id}`, fieldType: 'DATE', isRequired: false }))
const jobForm = (): JobPostingFormState => ({
  title: '求人', description: '業務説明', category: '', workLocationType: 'ONLINE', workAddress: '',
  workStartAt: new Date(2027, 8, 30, 17, 30), workEndAt: new Date(2027, 9, 2, 17, 30),
  applicationDeadlineAt: new Date(2027, 8, 15, 17, 30), rewardType: 'LUMP_SUM', baseRewardJpy: 1000, capacity: 1, visibilityScope: 'TEAM_MEMBERS',
})

beforeEach(() => {
  for (const fn of Object.values(api)) fn.mockReset()
  api.getTemplate.mockResolvedValue({ data: { editPolicy: { allowEditAfterSubmit: false }, fields } })
  api.createSubmission.mockResolvedValue({ data: {} })
  api.listMySubmissions.mockResolvedValue({ data: [] })
  api.createTemplate.mockResolvedValue({ data: {} })
  api.updateJob.mockResolvedValue({ data: {} })
  api.createJob.mockResolvedValue({ data: { id: 10 } })
  const j = jobForm()
  api.getJob.mockResolvedValue({ data: { ...j, id: 10, workStartAt: j.workStartAt!.toISOString(), workEndAt: j.workEndAt!.toISOString(), applicationDeadlineAt: j.applicationDeadlineAt!.toISOString() } })
  api.createSurvey.mockResolvedValue({ data: { id: 99 } })
  api.publishSurvey.mockResolvedValue({ data: {} })
  api.submitResponse.mockResolvedValue({ data: {} })
  api.createPost.mockResolvedValue({ data: { id: 1 } })
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-10-11T03:00:00Z'))
})
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks() })

describe('CMP-260910-1557 通常フォームの実DatePicker', () => {
  it('動的フォームは一欄だけ無効でも送信を止め、他欄を保ち、明示クリア後に保存する', async () => {
    const wrapper = await mountSuspended(FormSubmissionForm, { props: { scopeType: 'team', scopeId: 1, templateId: 1, visible: false }, global: { stubs } })
    try {
      await wrapper.setProps({ visible: true })
      await flushPromises()
      const [first, second] = wrapper.findAllComponents(DatePicker)
      await first!.get('input').setValue('2026-09-30')
      await second!.get('input').setValue('2026-10-01')
      await first!.get('input').setValue('2026-09-')
      await first!.get('input').trigger('blur')
      await nextTick()
      const vm = wrapper.vm as unknown as { submit: () => Promise<void> }
      await vm.submit()
      expect(api.createSubmission).not.toHaveBeenCalled()
      expect(second!.props('modelValue')).toEqual(new Date(2026, 9, 1))
      await first!.get('input').setValue('')
      await vm.submit()
      expect(api.createSubmission).toHaveBeenCalledWith('team', 1, expect.objectContaining({ values: expect.arrayContaining([expect.objectContaining({ fieldKey: 'date2', dateValue: '2026-10-01' })]) }))
      expect(api.createSubmission.mock.calls[0]?.[2].values[0].dateValue).toBeUndefined()
    } finally { wrapper.unmount() }
  })

  it.each(['correct', 'clear'] as const)('フォーム期限は非同期検証前から旧値保存を止め、%s後だけ保存する', async (mode) => {
    const wrapper = await mountSuspended(FormTemplateEditor, { props: { scopeType: 'team', scopeId: 1, visible: false }, global: { stubs } })
    try {
      await wrapper.setProps({ visible: true })
      const vm = wrapper.vm as unknown as { name: string; submit: () => Promise<void> }
      vm.name = '期限付きフォーム'
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue('2027/09/30 17:30')
      await input.setValue('2027/09/')
      await input.trigger('blur')
      await vm.submit()
      expect(api.createTemplate).not.toHaveBeenCalled()
      await input.setValue(mode === 'clear' ? '' : '2027/09/15 17:30')
      await vm.submit()
      expect(api.createTemplate).toHaveBeenCalledWith('team', 1, expect.objectContaining({ deadline: mode === 'clear' ? undefined : new Date(2027, 8, 15, 17, 30).toISOString() }))
    } finally { wrapper.unmount() }
  })

  it.each(['new', 'edit'] as const)('求人%sは3つのどの途中入力でも親の確定保存を止め、全訂正後に送る', async (mode) => {
    const wrapper = mode === 'new'
      ? await mountSuspended(JobNewPage, { global: { stubs } })
      : await mountSuspended(JobEditPage, { global: { stubs } })
    try {
      await flushPromises()
      vi.spyOn(wrapper.vm.$router, 'push').mockResolvedValue(undefined)
      const vm = wrapper.vm as unknown as { form: JobPostingFormState; submitDraft: () => Promise<void>; save: () => Promise<void> }
      vm.form = jobForm()
      await nextTick()
      const inputs = wrapper.getComponent(JobPostingForm).findAllComponents(DatePicker).map(p => p.get('input'))
      const valid = ['2027-09-30 17:30', '2027-10-02 17:30', '2027-09-15 17:30']
      const submit = () => mode === 'new' ? vm.submitDraft() : vm.save()
      for (let i = 0; i < 3; i++) {
        await inputs[i]!.setValue('2027-09-')
        await inputs[i]!.trigger('blur')
        await submit()
        expect(api.createJob).not.toHaveBeenCalled()
        expect(api.updateJob).not.toHaveBeenCalled()
        await inputs[i]!.setValue('')
        await submit()
        expect(api.createJob).not.toHaveBeenCalled()
        expect(api.updateJob).not.toHaveBeenCalled()
        await inputs[i]!.setValue(valid[i]!)
      }
      await submit()
      const call = mode === 'new' ? api.createJob.mock.calls[0]?.[0] : api.updateJob.mock.calls[0]?.[1]
      expect(call).toMatchObject({ workStartAt: new Date(2027, 8, 30, 17, 30).toISOString(), workEndAt: new Date(2027, 9, 2, 17, 30).toISOString(), applicationDeadlineAt: new Date(2027, 8, 15, 17, 30).toISOString() })
    } finally { wrapper.unmount() }
  })

  it.each(['correct', 'clear'] as const)('アンケート作成は途中の期限で下書きAPIを止め、%s後だけ作成する', async (mode) => {
    const wrapper = await mountSuspended(SurveyCreateDialog, { props: { scopeType: 'TEAM', scopeId: '1', visible: true }, global: { stubs } })
    try {
      const vm = wrapper.vm as unknown as { title: string; submitDraft: () => Promise<void> }
      vm.title = '締切検証'
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue('2027/09/30 17:30')
      await input.setValue('2027/09/')
      await input.trigger('blur')
      await vm.submitDraft()
      expect(api.createSurvey).not.toHaveBeenCalled()
      await wrapper.setProps({ visible: false })
      await wrapper.setProps({ visible: true })
      expect(vm.title).toBe('締切検証')
      await wrapper.getComponent(DatePicker).get('input').setValue(mode === 'clear' ? '' : '2027/09/15 17:30')
      await vm.submitDraft()
      expect(api.createSurvey).toHaveBeenCalledWith('TEAM', '1', expect.objectContaining({ expiresAt: mode === 'clear' ? undefined : new Date(2027, 8, 15, 17, 30).toISOString() }))
    } finally { wrapper.unmount() }
  })

  // BE QuestionType に DATE は無い。この合成fixtureはFE内の現契約だけを固定し、実API保存の証拠にはしない。
  it.each(['correct', 'clear'] as const)('未対応DATEのFE内契約として、任意入力を検証し%s後だけ境界へ渡す', async (mode) => {
    const survey = { id: 1, questions: [{ id: 11, questionText: '希望日', questionType: 'DATE', sortOrder: 0, isRequired: false, options: [] }] } as unknown as SurveyDetailResponse['data']
    const wrapper = await mountSuspended(SurveyResponseForm, { props: { survey, alreadyResponded: false, allowMultiple: false }, global: { stubs } })
    try {
      const vm = wrapper.vm as unknown as { onSubmit: () => Promise<void> }
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue('2026/09/30')
      await input.setValue('2026/09/')
      await input.trigger('blur')
      await vm.onSubmit()
      expect(api.submitResponse).not.toHaveBeenCalled()
      await input.setValue(mode === 'clear' ? '' : '2026/09/15')
      await vm.onSubmit()
      expect(api.submitResponse).toHaveBeenCalledWith(1, { answers: mode === 'clear' ? [] : [{ questionId: 11, dateValue: new Date(2026, 8, 15).toISOString() }] })
    } finally { wrapper.unmount() }
  })

  it.each(['correct', 'clear'] as const)('投票の既定mm/dd/yyを%sすると親の確定投稿へ妥当な期限だけ渡る', async (mode) => {
    const wrapper = await mountSuspended(TimelinePostForm, { props: { scopeType: 'TEAM', scopeId: 1 }, global: { stubs } })
    try {
      const parent = wrapper.vm as unknown as { showPollDialog: boolean; content: string; onSubmit: () => Promise<void> }
      parent.content = '投票を添えた投稿'
      parent.showPollDialog = true
      await nextTick()
      const poll = wrapper.getComponent(TimelinePollForm)
      const vm = poll.vm as unknown as { question: string; options: string[]; onSubmit: () => void }
      vm.question = '日程'
      vm.options = ['A', 'B']
      const input = poll.getComponent(DatePicker).get('input')
      await input.setValue('09/30/2027 17:30')
      await input.setValue('09/')
      await input.trigger('blur')
      vm.onSubmit()
      await parent.onSubmit()
      expect(api.createPost).not.toHaveBeenCalled()
      await input.setValue(mode === 'clear' ? '' : '09/15/2027 17:30')
      vm.onSubmit()
      await nextTick()
      await parent.onSubmit()
      expect(api.createPost).toHaveBeenCalledWith(expect.objectContaining({ poll: expect.objectContaining({ question: '日程', ...(mode === 'correct' ? { expiresAt: new Date(2027, 8, 15, 17, 30).toISOString() } : {}) }) }))
      expect(api.createPost.mock.calls[0]?.[0].poll.expiresAt).toBe(mode === 'clear' ? undefined : new Date(2027, 8, 15, 17, 30).toISOString())
    } finally { wrapper.unmount() }
  })
})
