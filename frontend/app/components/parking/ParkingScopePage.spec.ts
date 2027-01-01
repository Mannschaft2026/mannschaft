import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'
import { flushPromises } from '@vue/test-utils'
import ParkingScopePage from './ParkingScopePage.vue'

const mockApi = vi.fn()
let confirmAction: (() => Promise<void>) | undefined
vi.mock('~/composables/useApi', () => ({ useApi: () => mockApi }))

const access = {
  roleName: 'SYSTEM_ADMIN',
  isScopeAdmin: false,
  isAdmin: true,
  isMember: true,
  permissions: [] as string[],
}

mockNuxtImport('useI18n', () => () => ({ t: (k: string, params?: { space?: string }) => params?.space ? `${k} ${params.space}` : k, te: () => true }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: (options: { accept: () => Promise<void> }) => { confirmAction = options.accept } }))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 1 } }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (v: string) => v }))
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: vi.fn(),
  roleName: ref(access.roleName),
  isScopeAdmin: computed(() => access.isScopeAdmin),
  isAdmin: computed(() => access.isAdmin),
  isMember: computed(() => access.isMember),
  can: (p: string) => access.permissions.includes(p),
}))

const stubs = { Paginator: true, ParkingApplicationForm: true, ParkingSpaceGrid: true, ParkingSettingsForm: true }

async function mountPage() {
  return mountSuspended(ParkingScopePage, {
    props: { scopeType: 'team', scopeId: '5' },
    global: { stubs },
  })
}

describe('ParkingScopePage の権限出し分け', () => {
  beforeEach(() => {
    confirmAction = undefined
    mockApi.mockReset()
    mockApi.mockResolvedValue({ data: [], meta: { total: 0 } })
  })

  it('成功後の一覧再取得が失敗すると再取得以外の管理操作を抑止する', async () => {
    Object.assign(access, { roleName: 'ADMIN', isScopeAdmin: true, permissions: [] })
    let reads = 0
    mockApi.mockImplementation(async (path: string, options?: { method?: string }) => {
      if (options?.method === 'PATCH') return { data: {} }
      if (path.includes('/parking/applications')) {
        reads++
        if (reads === 2) throw new Error('network')
        return { data: [{ id: 1, spaceId: 2, userId: 1, status: 'PENDING' }], meta: { total: 1 } }
      }
      return { data: [], meta: { total: 0, totalPages: 0 } }
    })
    const wrapper = await mountPage()
    await flushPromises()
    await wrapper.find('[data-testid="parking-application-approve"]').trigger('click')
    expect(confirmAction).toBeDefined()
    await confirmAction!()
    await flushPromises()
    expect(mockApi.mock.calls.filter(call => call[1]?.method === 'PATCH')).toHaveLength(1)
    expect(wrapper.find('[data-testid="parking-management-refresh"]').exists()).toBe(true)
    await confirmAction!()
    expect(mockApi.mock.calls.filter(call => call[1]?.method === 'PATCH')).toHaveLength(1)
    await wrapper.find('[data-testid="parking-management-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="parking-management-refresh"]').exists()).toBe(false)
  })

  it('抽選区画は締切済みだけ選べ、更新後に候補外になった選択で再実行できない', async () => {
    Object.assign(access, { roleName: 'ADMIN', isScopeAdmin: true, permissions: [] })
    let occupied = false
    mockApi.mockImplementation(async (path: string, options?: { method?: string }) => {
      if (options?.method === 'POST') { occupied = true; return { data: [{ id: 8, userId: 7, user: { id: 7, displayName: '当選者' }, status: 'APPROVED', lotteryNumber: 2 }] } }
      if (path.includes('/parking/spaces')) return { data: [
        { id: 2, spaceNumber: 'A', status: occupied ? 'OCCUPIED' : 'VACANT', allocationMethod: 'LOTTERY', applicationStatus: 'LOTTERY_CLOSED' },
        { id: 3, spaceNumber: 'B', status: 'VACANT', allocationMethod: 'LOTTERY', applicationStatus: 'ACCEPTING', applicationDeadline: '2999-01-01T00:00:00' },
      ], meta: { total: 2, totalPages: 1 } }
      return { data: [], meta: { total: 0, totalPages: 0 } }
    })
    const wrapper = await mountPage()
    await flushPromises()
    expect(wrapper.findAll('#parking-lottery-space option')).toHaveLength(2)
    await wrapper.find('#parking-lottery-space').setValue('2')
    await wrapper.find('[data-testid="parking-application-lottery"]').trigger('click')
    await confirmAction!()
    await flushPromises()
    expect(mockApi.mock.calls.filter(call => call[1]?.method === 'POST')).toHaveLength(1)
    expect(wrapper.find('[data-testid="parking-lottery-results"]').text()).toContain('当選者')
    expect(wrapper.find('[data-testid="parking-application-lottery"]').attributes('disabled')).toBeDefined()
    await confirmAction!()
    expect(mockApi.mock.calls.filter(call => call[1]?.method === 'POST')).toHaveLength(1)
  })

  it('抽選中は区画変更を防ぎ、結果に対象区画を残し選択変更で消す', async () => {
    Object.assign(access, { roleName: 'ADMIN', isScopeAdmin: true, permissions: [] })
    let finish!: (value: unknown) => void
    let completed = false
    mockApi.mockImplementation(async (path: string, options?: { method?: string }) => {
      if (options?.method === 'POST') return new Promise(resolve => { finish = resolve })
      if (path.includes('/parking/spaces')) return { data: [
        { id: 2, spaceNumber: 'A', status: completed ? 'OCCUPIED' : 'VACANT', allocationMethod: 'LOTTERY', applicationStatus: 'LOTTERY_CLOSED' },
        { id: 3, spaceNumber: 'B', status: 'VACANT', allocationMethod: 'LOTTERY', applicationStatus: 'LOTTERY_CLOSED' },
      ], meta: { total: 2, totalPages: 1 } }
      return { data: [], meta: { total: 0, totalPages: 0 } }
    })
    const wrapper = await mountPage()
    await flushPromises()
    const select = wrapper.find('#parking-lottery-space')
    await select.setValue('2')
    await wrapper.find('[data-testid="parking-application-lottery"]').trigger('click')
    const pending = confirmAction!()
    await flushPromises()
    expect(select.attributes('disabled')).toBeDefined()
    completed = true
    finish({ data: [{ id: 1, userId: 7, status: 'APPROVED' }] })
    await pending
    await flushPromises()
    expect(wrapper.find('[data-testid="parking-lottery-results"]').text()).toContain('parking.management.lotteryResultFor A')
    await select.setValue('3')
    expect(wrapper.find('[data-testid="parking-lottery-results"]').exists()).toBe(false)
  })

  it('所属のない SYSTEM_ADMIN には申請ボタンも管理ボタンも出さない', async () => {
    Object.assign(access, { roleName: 'SYSTEM_ADMIN', isScopeAdmin: false, isAdmin: true, permissions: [] })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="parking-apply-open"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('parking.applications.titleAll')
  })

  it('スコープ ADMIN は申請ボタンが出て、申請一覧は全件表示の見出しになる', async () => {
    Object.assign(access, { roleName: 'ADMIN', isScopeAdmin: true, isAdmin: true, permissions: [] })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="parking-apply-open"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('parking.applications.titleAll')
  })

  it('MANAGE_PARKING 保有の DEPUTY_ADMIN は全件表示の見出し、権限なしの DEPUTY_ADMIN は本人分の見出し', async () => {
    Object.assign(access, { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, permissions: ['MANAGE_PARKING'] })
    expect((await mountPage()).text()).toContain('parking.applications.titleAll')
    Object.assign(access, { permissions: [] })
    expect((await mountPage()).text()).not.toContain('parking.applications.titleAll')
  })

  it('駐車場設定のカードは ADMIN・MANAGE_PARKING 保有者にだけ出す（CMP-261209-0440）', async () => {
    Object.assign(access, { roleName: 'ADMIN', isScopeAdmin: true, isAdmin: true, permissions: [] })
    expect((await mountPage()).text()).toContain('parking.settings.title')
    Object.assign(access, { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, permissions: ['MANAGE_PARKING'] })
    expect((await mountPage()).text()).toContain('parking.settings.title')
    Object.assign(access, { roleName: 'DEPUTY_ADMIN', isScopeAdmin: false, isAdmin: false, permissions: [] })
    expect((await mountPage()).text()).not.toContain('parking.settings.title')
    Object.assign(access, { roleName: 'MEMBER', isScopeAdmin: false, isAdmin: false, permissions: [] })
    expect((await mountPage()).text()).not.toContain('parking.settings.title')
  })

  it('死んだ「区画を追加」ボタンは存在しない', async () => {
    Object.assign(access, { roleName: 'ADMIN', isScopeAdmin: true, isAdmin: true, permissions: [] })
    const wrapper = await mountPage()
    expect(wrapper.text()).not.toContain('parking.spaces.add')
  })

  it('申請一覧は区画一覧より DOM 上で先に来る（モバイルで申請結果が見えるように）', async () => {
    Object.assign(access, { roleName: 'MEMBER', isScopeAdmin: false, isAdmin: false, permissions: [] })
    const wrapper = await mountPage()
    const html = wrapper.html()
    const apps = html.indexOf('parking.applications.title')
    const spaces = html.indexOf('parking.spaces.title')
    expect(apps).toBeGreaterThan(-1)
    expect(spaces).toBeGreaterThan(-1)
    expect(apps).toBeLessThan(spaces)
  })
})
