// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, reactive } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import PlatformPersonReportAdmin from './PlatformPersonReportAdmin.vue'
const { api, state } = vi.hoisted(() => ({ api: vi.fn(), state: { open: true } }))
const gate = reactive(state)
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => gate.open))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string | null) => value || '—' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const item = { id: 'abc', status: 'OPEN', targetDisplayName: 'Test', reason: 'OTHER', createdAt: '2026', reviewedAt: null }
const list = { data: { content: [item], number: 0, totalPages: 1 } }
const mountAdmin = () => mount(PlatformPersonReportAdmin, { global: { stubs: { Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' } }, mocks: { $t: (key: string) => key } } })
describe('運営向け人通報', () => {
  beforeEach(() => { api.mockReset(); gate.open = true })
  it('専用APIの詳細と結果を扱い、ブロック操作を表示しない', async () => {
    api.mockResolvedValueOnce(list).mockResolvedValueOnce({ data: { ...item, description: 'detail' } }).mockResolvedValueOnce({ data: { id: 'abc', status: 'RESOLVED', reviewedAt: '2026' } }).mockResolvedValueOnce(list)
    const wrapper = mountAdmin(); await flushPromises()
    await wrapper.get('[data-testid="platform-person-report-row-abc"]').trigger('click'); await flushPromises()
    expect(wrapper.get('[data-testid="platform-person-report-detail"]').text()).toContain('detail')
    expect(wrapper.find('[data-testid="person-report-block"]').exists()).toBe(false)
    await wrapper.get('[data-testid="platform-person-report-resolve"]').trigger('click'); await flushPromises()
    expect(api).toHaveBeenNthCalledWith(3, '/api/v1/admin/moderation/person-reports/abc/outcome', { method: 'PATCH', body: { status: 'RESOLVED' } })
    expect(wrapper.find('[data-testid="platform-person-report-detail"]').exists()).toBe(false)
  })
  it('閉鎖中は取得しない', async () => {
    gate.open = false; const wrapper = mountAdmin(); await flushPromises()
    expect(api).not.toHaveBeenCalled(); expect(wrapper.find('[data-testid="platform-person-report-list"]').exists()).toBe(false)
  })
  it('閉鎖前の更新応答が再開後の一覧を上書きしない', async () => {
    let finish!: (value: unknown) => void
    api.mockResolvedValueOnce(list).mockResolvedValueOnce({ data: item })
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ data: { content: [], number: 0, totalPages: 0 } })
    const wrapper = mountAdmin(); await flushPromises()
    await wrapper.get('[data-testid="platform-person-report-row-abc"]').trigger('click'); await flushPromises()
    await wrapper.get('[data-testid="platform-person-report-resolve"]').trigger('click')
    gate.open = false; await flushPromises()
    gate.open = true; await flushPromises()
    finish({ data: { id: 'abc', status: 'RESOLVED' } }); await flushPromises()
    expect(api).toHaveBeenCalledTimes(4)
    expect(wrapper.text()).toContain('adminConsole.personReports.empty')
  })

})
