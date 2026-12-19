// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { computed, defineComponent, ref, nextTick } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { EXTENDED_SCOPE_PROFILE_COMPONENTS } from '~/utils/extendedScopeWidgets'
import PersonReportDialog from './PersonReportDialog.vue'
const { api, state } = vi.hoisted(() => ({ api: vi.fn(), state: { open: true } }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => state.open))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const stubs = { Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' }, Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } }
const page = (content: unknown[]) => ({ data: { content, number: 0, totalPages: 1 } })
const dialogOptions = {
  props: { targetType: 'USER' as const, targetKey: '123' },
  global: { stubs, mocks: { $t: (key: string) => key } },
}
const mountDialog = () => mount(PersonReportDialog, dialogOptions)
describe('person reports', () => {
  beforeEach(() => { api.mockReset(); state.open = true })
  it('loads the registered dialog and prevents submission without shared scopes', async () => {
    api.mockResolvedValue(page([]))
    const RegisteredPersonReportDialog = EXTENDED_SCOPE_PROFILE_COMPONENTS['person-report-dialog']
    const host = defineComponent({
      components: { RegisteredPersonReportDialog },
      template: '<RegisteredPersonReportDialog target-type="USER" target-key="123" />',
    })
    const wrapper = mount(host, { global: dialogOptions.global })
    await vi.dynamicImportSettled()
    await flushPromises()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('adminConsole.personReports.emptyScopes')
    expect(wrapper.get('[data-testid="person-report-submit"]').attributes('disabled')).toBeDefined()
    expect(api).toHaveBeenCalledTimes(1)
  })
  it('preserves string IDs and reports a lost membership', async () => {
    api.mockResolvedValueOnce(page([{ scopeType: 'TEAM', scopeId: '123456789012345678', name: 'Team' }])).mockRejectedValueOnce({ response: { status: 404 } })
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-destination"]').setValue('SCOPE')
    await wrapper.get('[data-testid="person-report-scope"]').setValue('TEAM:123456789012345678')
    await wrapper.get('[data-testid="person-report-reason"]').setValue('HARASSMENT')
    await wrapper.get('[data-testid="person-report-submit"]').trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('adminConsole.personReports.unavailable')
    expect(api).toHaveBeenNthCalledWith(2, '/api/v1/person-reports', expect.objectContaining({
      body: expect.objectContaining({ scopeId: '123456789012345678' }),
    }))
  })
  it('rejects details longer than 1000 characters', async () => {
    api.mockResolvedValueOnce(page([{ scopeType: 'TEAM', scopeId: '1', name: 'Team' }]))
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-destination"]').setValue('SCOPE')
    await wrapper.get('[data-testid="person-report-scope"]').setValue('TEAM:1')
    await wrapper.get('[data-testid="person-report-reason"]').setValue('OTHER')
    await wrapper.get('[data-testid="person-report-description"]').setValue('x'.repeat(1001))
    expect(wrapper.get('[data-testid="person-report-submit"]').attributes('disabled')).toBeDefined()
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('loads and permits selecting later candidate pages', async () => {
    api.mockResolvedValueOnce({ data: { content: [{ scopeType: 'TEAM', scopeId: '1', name: 'First' }], number: 0, totalPages: 2 } })
      .mockResolvedValueOnce({ data: { content: [{ scopeType: 'ORGANIZATION', scopeId: '2', name: 'Second' }], number: 1, totalPages: 2 } })
      .mockResolvedValueOnce({ data: { id: 'r', status: 'PENDING' } })
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    const next = wrapper.findAll('button').find(button => button.text() === '›')!
    await next.trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-destination"]').setValue('SCOPE')
    await wrapper.get('[data-testid="person-report-scope"]').setValue('ORGANIZATION:2')
    await wrapper.get('[data-testid="person-report-reason"]').setValue('OTHER')
    await wrapper.get('[data-testid="person-report-submit"]').trigger('click'); await flushPromises()
    expect(api).toHaveBeenNthCalledWith(3, '/api/v1/person-reports', expect.objectContaining({
      body: expect.objectContaining({ scopeId: '2', scopeType: 'ORGANIZATION' }),
    }))
  })

  it('discards candidate responses from an earlier target on keyed navigation', async () => {
    let finish!: (value: unknown) => void
    api.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    const target = ref('first')
    const host = defineComponent({ components: { PersonReportDialog }, setup: () => ({ target }), template: '<PersonReportDialog :key="target" target-type="USER" :target-key="target" />' })
    const wrapper = mount(host, { global: { stubs, mocks: { $t: (key: string) => key } } })
    await wrapper.get('[data-testid="person-report-open"]').trigger('click')
    target.value = 'second'; await nextTick()
    finish(page([{ scopeType: 'TEAM', scopeId: '1', name: 'Old Scope' }])); await flushPromises()
    expect(wrapper.text()).not.toContain('Old Scope')
  })

  it('hides the entry and makes no report request while scope is closed', async () => {
    state.open = false
    const wrapper = mountDialog()
    await flushPromises()
    expect(wrapper.find('[data-testid="person-report-open"]').exists()).toBe(false)
    expect(api).not.toHaveBeenCalled()
  })

})
describe('運営への通報', () => {
  beforeEach(() => { api.mockReset(); state.open = true })
  it('明示選択を必須とし、上限の再試行目安を表示する', async () => {
    api.mockResolvedValueOnce(page([])).mockRejectedValueOnce({ response: { status: 429, headers: new Headers({ 'Retry-After': '42' }) } })
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="person-report-reason"]').setValue('OTHER')
    expect(wrapper.get('[data-testid="person-report-submit"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="person-report-destination"]').setValue('PLATFORM')
    await wrapper.get('[data-testid="person-report-submit"]').trigger('click'); await flushPromises()
    expect(api).toHaveBeenLastCalledWith('/api/v1/person-reports/platform', expect.objectContaining({ body: expect.objectContaining({ targetKey: '123', reason: 'OTHER' }) }))
    expect(wrapper.text()).toContain('adminConsole.personReports.rateLimitedSeconds')
  })
  it('候補取得中とエラーと空を区別し、再取得できる', async () => {
    let reject!: (reason: unknown) => void
    api.mockImplementationOnce(() => new Promise((_, r) => { reject = r }))
    const wrapper = mountDialog()
    await wrapper.get('[data-testid="person-report-open"]').trigger('click')
    expect(wrapper.text()).toContain('adminConsole.personReports.loading')
    reject(new Error('network')); await flushPromises()
    expect(wrapper.text()).toContain('adminConsole.personReports.error')
    expect(wrapper.text()).not.toContain('adminConsole.personReports.emptyScopes')
    expect((wrapper.get('[data-testid="person-report-destination"]').element as HTMLSelectElement).value).toBe('')
    await wrapper.get('[data-testid="person-report-destination"]').setValue('PLATFORM')
    await wrapper.get('[data-testid="person-report-reason"]').setValue('OTHER')
    api.mockResolvedValueOnce({ data: { id: 'report' } })
    await wrapper.get('[data-testid="person-report-submit"]').trigger('click'); await flushPromises()
    expect(api).toHaveBeenLastCalledWith('/api/v1/person-reports/platform', expect.anything())
    api.mockResolvedValueOnce(page([]))
    await wrapper.findAll('button').find(b => b.text() === 'adminConsole.personReports.retry')!.trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('adminConsole.personReports.emptyScopes')
  })
})
