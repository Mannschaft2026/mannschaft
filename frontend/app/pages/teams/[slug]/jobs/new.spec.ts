import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import JobPostingForm from '~/components/jobs/JobPostingForm.vue'
import JobNewPage from './new.vue'

const { getTeam, createJob, error } = vi.hoisted(() => ({
  getTeam: vi.fn(),
  createJob: vi.fn(),
  error: vi.fn(),
}))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-one' } }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useJobPostingApi', () => () => ({ createJob }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error }))

async function prepareDraft() {
  const wrapper = await mountSuspended(JobNewPage, {
    global: {
      stubs: {
        PageHeader: true,
        FeePreviewPanel: true,
        Button: { props: ['label'], template: '<button type="button" :data-label="label" />' },
      },
    },
  })
  await flushPromises()
  const push = vi.spyOn(wrapper.vm.$router, 'push').mockResolvedValue(undefined)
  const form = wrapper.getComponent(JobPostingForm)
  form.vm.$emit('update:modelValue', {
    ...form.props('modelValue'),
    title: '会場設営',
    description: '受付の準備',
    workAddress: '体育館',
    baseRewardJpy: 1000,
  })
  await flushPromises()
  const save = wrapper.get<HTMLButtonElement>('[data-label="jobmatching.create.saveDraft"]')
  return { save, push }
}

describe('求人の下書き保存（CMP-261127-1119）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    getTeam.mockResolvedValue({ data: { id: 'team-one', numericId: 42 } })
    createJob.mockResolvedValue({ data: { id: 13, status: 'DRAFT' } })
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('連打してもチームの数値 ID で一度だけ作成し、元の slug で詳細へ進む', async () => {
    const { save, push } = await prepareDraft()
    // disabled が DOM に反映される前の再入も防ぐ。
    save.element.click()
    save.element.click()
    await flushPromises()

    expect(getTeam).toHaveBeenCalledWith('team-one')
    expect(createJob).toHaveBeenCalledTimes(1)
    expect(createJob).toHaveBeenCalledWith(expect.objectContaining({ teamId: 42 }))
    expect(push).toHaveBeenCalledWith('/teams/team-one/jobs/13')
  })

  it.each([undefined, 0])('数値 ID が不正な場合（%s）は送信せずエラーを表示する', async (numericId) => {
    getTeam.mockResolvedValue({ data: { id: 'team-one', numericId } })
    const { save, push } = await prepareDraft()
    await save.trigger('click')
    await flushPromises()

    expect(createJob).not.toHaveBeenCalled()
    expect(error).toHaveBeenCalled()
    expect(push).not.toHaveBeenCalled()
  })

  it('保存に失敗した後は再試行できる', async () => {
    createJob.mockRejectedValueOnce(new Error('通信失敗'))
    const { save, push } = await prepareDraft()
    await save.trigger('click')
    await flushPromises()
    expect(push).not.toHaveBeenCalled()

    await save.trigger('click')
    await flushPromises()
    expect(createJob).toHaveBeenCalledTimes(2)
    expect(push).toHaveBeenCalledWith('/teams/team-one/jobs/13')
  })
})
