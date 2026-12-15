// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import PersonReportAdmin from './PersonReportAdmin.vue'
const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const stubs = { Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' }, Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } }
const item = { id: 'report', status: 'PENDING', targetUserId: '123456789012345678', targetDisplayName: 'Target', createdAt: '2026-01-01', targetAlreadyBlocked: false }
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
    expect(api.mock.calls[2][1].body.userId).toBe(item.targetUserId)
  })
})
