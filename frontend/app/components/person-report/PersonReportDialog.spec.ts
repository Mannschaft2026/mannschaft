// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import PersonReportDialog from './PersonReportDialog.vue'
const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const stubs = { Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' }, Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } }
const page = (content: unknown[]) => ({ data: { content, number: 0, totalPages: 1 } })
const mountDialog = () => mount(PersonReportDialog, { props: { targetType: 'USER', targetKey: '123' }, global: { stubs, mocks: { $t: (key: string) => key } } })
describe('person reports', () => {
  beforeEach(() => api.mockReset())
  it('does not allow submission without shared scopes', async () => {
    api.mockResolvedValue(page([]))
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('adminConsole.personReports.emptyScopes')
    expect(wrapper.get('[data-testid="person-report-submit"]').attributes('disabled')).toBeDefined()
    expect(api).toHaveBeenCalledTimes(1)
  })
  it('preserves string IDs and reports a lost membership', async () => {
    api.mockResolvedValueOnce(page([{ scopeType: 'TEAM', scopeId: '123456789012345678', name: 'Team' }])).mockRejectedValueOnce({ response: { status: 404 } })
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-scope"]').setValue('TEAM:123456789012345678')
    await wrapper.get('[data-testid="person-report-reason"]').setValue('HARASSMENT')
    await wrapper.get('[data-testid="person-report-submit"]').trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('adminConsole.personReports.unavailable')
    expect(api.mock.calls[1][1].body.scopeId).toBe('123456789012345678')
  })
  it('rejects details longer than 1000 characters', async () => {
    api.mockResolvedValueOnce(page([{ scopeType: 'TEAM', scopeId: '1', name: 'Team' }]))
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-scope"]').setValue('TEAM:1')
    await wrapper.get('[data-testid="person-report-reason"]').setValue('OTHER')
    await wrapper.get('[data-testid="person-report-description"]').setValue('x'.repeat(1001))
    expect(wrapper.get('[data-testid="person-report-submit"]').attributes('disabled')).toBeDefined()
    expect(api).toHaveBeenCalledTimes(1)
  })

})
