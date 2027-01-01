// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { defineComponent, ref, nextTick } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import PersonReportAdmin from './PersonReportAdmin.vue'
const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const stubs = { Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' }, Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } }
const item = { id: 'report', status: 'OPEN', targetUserId: '123456789012345678', targetDisplayName: 'Target', createdAt: '2026-01-01', targetAlreadyBlocked: false }
const wrapperFor = () => mount(PersonReportAdmin, { props: { scope: 'teams', slug: 'team' }, global: { stubs, mocks: { $t: (key: string) => key } } })
describe('person report administration', () => {
  beforeEach(() => api.mockReset())
  it('shows an error when access is denied', async () => {
    api.mockRejectedValueOnce({ response: { status: 403 } })
    const wrapper = wrapperFor(); await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('adminConsole.personReports.error')
    expect(wrapper.find('[data-testid="person-report-detail"]').exists()).toBe(false)
  })
  it('does not record an outcome after a failed block', async () => {
    api.mockResolvedValueOnce({ data: { content: [item], number: 0, totalPages: 1 } }).mockResolvedValueOnce({ data: item }).mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ data: item })
    const wrapper = wrapperFor(); await flushPromises()
    await wrapper.get('[data-testid="person-report-list"] button').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-block"]').trigger('click')
    await wrapper.get('[data-testid="person-report-block-confirm"] button').trigger('click'); await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('adminConsole.personReports.blockFailed')
    expect(api.mock.calls.some(call => call[1]?.method === 'PATCH')).toBe(false)
    expect(api).toHaveBeenNthCalledWith(3, expect.stringMatching(/\/blocks$/), expect.objectContaining({
      body: expect.objectContaining({ userId: item.targetUserId }),
    }))
  })
  it('CMP-261211-1354: explains a block refused because the target holds permission-group assignments (ROLE_021)', async () => {
    api.mockResolvedValueOnce({ data: { content: [item], number: 0, totalPages: 1 } }).mockResolvedValueOnce({ data: item })
      .mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'ROLE_021' } } }).mockResolvedValueOnce({ data: item })
    const wrapper = wrapperFor(); await flushPromises()
    await wrapper.get('[data-testid="person-report-list"] button').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-block"]').trigger('click')
    await wrapper.get('[data-testid="person-report-block-confirm"] button').trigger('click'); await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('adminConsole.personReports.blockAssignedAdminOnly')
    expect(api.mock.calls.some(call => call[1]?.method === 'PATCH')).toBe(false)
    // 理由は画面に出し、確認ダイアログは閉じる（実機E2E: ダイアログが開いたまま残っていた）
    expect(wrapper.find('[data-testid="person-report-block-confirm"]').exists()).toBe(false)
  })
  it('CMP-261225-1332: ROLE_005（同じ立場以上の人のブロック）で拒否されたら理由を出し、確認ダイアログを閉じて詳細を取り直す', async () => {
    api.mockResolvedValueOnce({ data: { content: [item], number: 0, totalPages: 1 } }).mockResolvedValueOnce({ data: item })
      .mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'ROLE_005' } } }).mockResolvedValueOnce({ data: item })
    const wrapper = wrapperFor(); await flushPromises()
    await wrapper.get('[data-testid="person-report-list"] button').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-block"]').trigger('click')
    await wrapper.get('[data-testid="person-report-block-confirm"] button').trigger('click'); await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('adminConsole.personReports.blockHigherRole')
    expect(wrapper.get('[role="alert"]').text()).not.toContain('blockFailed')
    expect(wrapper.find('[data-testid="person-report-block-confirm"]').exists()).toBe(false)
    expect(api).toHaveBeenNthCalledWith(4, expect.stringMatching(/\/person-reports\/report$/))
  })
  it('CMP-261211-1354: keeps the generic block failure for other 403 responses', async () => {
    api.mockResolvedValueOnce({ data: { content: [item], number: 0, totalPages: 1 } }).mockResolvedValueOnce({ data: item })
      .mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'COMMON_002' } } }).mockResolvedValueOnce({ data: item })
    const wrapper = wrapperFor(); await flushPromises()
    await wrapper.get('[data-testid="person-report-list"] button').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-block"]').trigger('click')
    await wrapper.get('[data-testid="person-report-block-confirm"] button').trigger('click'); await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('adminConsole.personReports.blockFailed')
    expect(wrapper.get('[role="alert"]').text()).not.toContain('blockAssignedAdminOnly')
  })
  it('disables outcome controls for a closed report', async () => {
    const closed = { ...item, status: 'RESOLVED' }
    api.mockResolvedValueOnce({ data: { content: [closed], number: 0, totalPages: 1 } }).mockResolvedValueOnce({ data: closed })
    const wrapper = wrapperFor(); await flushPromises()
    await wrapper.get('[data-testid="person-report-list"] button').trigger('click'); await flushPromises()
    expect(wrapper.get('[data-testid="person-report-resolve"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="person-report-dismiss"]').attributes('disabled')).toBeDefined()
  })
  it('clears the previous page when access is lost', async () => {
    api.mockResolvedValueOnce({ data: { content: [item], number: 0, totalPages: 2 } }).mockRejectedValueOnce({ response: { status: 403 } })
    const wrapper = wrapperFor(); await flushPromises()
    await wrapper.get('[aria-label="adminConsole.personReports.next"]').trigger('click'); await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="person-report-list"]').text()).not.toContain('Target')
  })

  it('discards an old scope response after keyed navigation', async () => {
    let finish!: (value: unknown) => void
    api.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ data: { content: [], number: 0, totalPages: 0 } })
    const slug = ref('old')
    const host = defineComponent({ components: { PersonReportAdmin }, setup: () => ({ slug }), template: '<PersonReportAdmin :key="slug" scope="teams" :slug="slug" />' })
    const wrapper = mount(host, { global: { stubs, mocks: { $t: (key: string) => key } } })
    slug.value = 'new'; await nextTick(); await flushPromises()
    finish({ data: { content: [item], number: 0, totalPages: 1 } }); await flushPromises()
    expect(wrapper.text()).not.toContain('Target')
  })

})
