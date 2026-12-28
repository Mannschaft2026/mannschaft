import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises, enableAutoUnmount } from '@vue/test-utils'
import { ref } from 'vue'
import ShiftListShortcut from '~/components/ShiftListShortcut.vue'

const state = vi.hoisted(() => ({ get: vi.fn(), available: true }))
vi.mock('~/composables/useModuleApi', () => ({ useModuleApi: () => ({ getTeamModules: state.get }) }))
vi.mock('~/composables/useRouteAvailability', () => ({ useRouteAvailability: () => ({ isRouteAvailable: () => state.available }) }))
vi.mock('~/composables/useIsDesktop', () => ({ useIsDesktop: () => ({ isDesktop: desktop }) }))

const desktop = ref(false)
enableAutoUnmount(afterEach)
const options = { global: { stubs: { GuardedLink: { props: ['to'], template: '<a :href="to"><slot /></a>' }, DashboardErrorState: { props: ['error'], emits: ['retry'], template: '<button data-testid="retry" @click="$emit(\'retry\')">retry</button>' } }, mocks: { $t: (key: string) => key } } }
describe('シフト一覧ショートカット', () => {
  beforeEach(() => {
    state.get.mockReset().mockResolvedValue({ data: [{ moduleSlug: 'shift', isEnabled: true }] })
    state.available = true
    desktop.value = false
  })
  it('取得失敗から同じチームで再試行でき、対象変更でエラーを消す', async () => {
    state.get.mockRejectedValueOnce(new Error('failed'))
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'MEMBER', visible: true } })
    await flushPromises()
    await w.get('[data-testid="retry"]').trigger('click')
    await flushPromises()
    expect(state.get).toHaveBeenLastCalledWith('alpha')
    expect(w.get('a').attributes('href')).toBe('/teams/alpha/shifts')
    state.get.mockRejectedValueOnce(new Error('failed again'))
    await w.setProps({ slug: 'beta' })
    await flushPromises()
    expect(w.find('[data-testid="retry"]').exists()).toBe(true)
    await w.setProps({ slug: 'gamma' })
    await flushPromises()
    expect(w.find('[data-testid="retry"]').exists()).toBe(false)
    state.get.mockRejectedValueOnce(new Error('failed once more'))
    await w.setProps({ slug: 'delta' })
    await flushPromises()
    expect(w.find('[data-testid="retry"]').exists()).toBe(true)
    await w.setProps({ visible: false })
    expect(w.find('[data-testid="retry"]').exists()).toBe(false)
    await w.setProps({ slug: 'gamma', visible: true })
    await flushPromises()
    expect(w.find('[data-testid="retry"]').exists()).toBe(false)
  })
  it('PC幅では取得せず、幅の変更に追従する', async () => {
    desktop.value = true
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'MEMBER', visible: true } })
    await flushPromises()
    expect(state.get).not.toHaveBeenCalled()
    expect(w.find('a').exists()).toBe(false)
    desktop.value = false
    await flushPromises()
    expect(w.find('a').exists()).toBe(true)
    desktop.value = true
    await flushPromises()
    expect(w.find('a').exists()).toBe(false)
  })
  it('メンバーに有効な導線を表示する', async () => {
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'MEMBER', visible: true } })
    await flushPromises()
    expect(w.get('a').attributes('href')).toBe('/teams/alpha/shifts')
  })
  it('対象外ロールや非表示では取得しない', async () => {
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'GUEST', visible: true } })
    await flushPromises()
    expect(state.get).not.toHaveBeenCalled()
    expect(w.find('a').exists()).toBe(false)
    await w.setProps({ role: 'MEMBER', visible: false })
    await flushPromises()
    expect(state.get).not.toHaveBeenCalled()
  })
  it('無効なモジュールや閉鎖経路を表示しない', async () => {
    state.get.mockResolvedValue({ data: [{ moduleSlug: 'shift', isEnabled: false }] })
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'ADMIN', visible: true } })
    await flushPromises()
    expect(w.find('a').exists()).toBe(false)
    state.available = false
    state.get.mockResolvedValue({ data: [{ moduleSlug: 'shift', isEnabled: true }] })
    await w.setProps({ slug: 'beta' })
    await flushPromises()
    expect(w.find('a').exists()).toBe(false)
  })
  it('副管理者も表示し、切替と取得失敗で旧表示を消す', async () => {
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'DEPUTY_ADMIN', visible: true } })
    await flushPromises()
    expect(w.get('a').attributes('href')).toBe('/teams/alpha/shifts')
    state.get.mockRejectedValueOnce(new Error('failed'))
    const log = vi.spyOn(console, 'error').mockImplementation(() => {})
    await w.setProps({ slug: 'beta' })
    await flushPromises()
    expect(w.find('a').exists()).toBe(false)
    await w.setProps({ slug: 'alpha' })
    await flushPromises()
    expect(w.find('a').exists()).toBe(true)
    await w.setProps({ visible: false })
    expect(w.find('a').exists()).toBe(false)
    log.mockRestore()
  })
  it('スコープ切替後の遅延応答を混入させない', async () => {
    let finish!: (v: unknown) => void
    state.get.mockImplementationOnce(() => new Promise(resolve => { finish = resolve })).mockResolvedValueOnce({ data: [] })
    const w = mount(ShiftListShortcut, { ...options, props: { slug: 'alpha', role: 'DEPUTY_ADMIN', visible: true } })
    await w.setProps({ slug: 'beta' })
    await flushPromises()
    finish({ data: [{ moduleSlug: 'shift', isEnabled: true }] })
    await flushPromises()
    expect(w.find('a').exists()).toBe(false)
  })
})
