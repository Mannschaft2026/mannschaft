import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref, type Component } from 'vue'
import LineManager from '~/components/reservation/LineManager.vue'
import MenuManager from '~/components/reservation/MenuManager.vue'
import SlotManager from '~/components/reservation/SlotManager.vue'
import WeeklyScheduleManager from '~/components/reservation/WeeklyScheduleManager.vue'
import EmergencyClosureForm from '~/components/reservation/EmergencyClosureForm.vue'

/**
 * 予約の子部品の管理ボタンの出し分け（CMP-261225-0240 AC-10）。
 *
 * 子部品は親とは別に useReservationPermission で判定する。ADMIN・MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN には
 * 管理ボタン（追加・送信）を出し、権限のない DEPUTY_ADMIN と、権限の取得に失敗したときには出さないことを固定する。
 * 管理ボタンは各部品で `pi-plus`（追加）/ `pi-send`（一括送信）のアイコンを持つ。
 */

type Role = 'ADMIN' | 'DEPUTY_ADMIN' | 'MEMBER'
const roleState = {
  roleName: 'ADMIN' as Role | null,
  permissions: [] as string[],
  roleLoadFailed: false,
}

mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref(roleState.roleName),
  isScopeAdmin: computed(() => roleState.roleName === 'ADMIN' && !roleState.roleLoadFailed),
  permissions: ref([...roleState.permissions]),
  roleResolved: ref(true),
  roleLoadFailed: ref(roleState.roleLoadFailed),
  canManageReservationsFromApi: ref(null),
  isMember: ref(true),
  loading: ref(false),
  loadPermissions: vi.fn().mockResolvedValue(
    roleState.roleLoadFailed ? { ok: false, error: new Error('load failed') } : { ok: true },
  ),
}))

/** どの取得も空で返す（空状態でも管理できる人には「追加」ボタンが出る）。 */
const emptyReservationApi = new Proxy({} as Record<string, unknown>, {
  get: (_target, name: string) => {
    if (name === 'getSlotTemplates') {
      return vi.fn().mockResolvedValue({ data: { templates: [], meta: { totalTemplates: 0, limit: 500 } } })
    }
    return vi.fn().mockResolvedValue({ data: [] })
  },
})
vi.mock('~/composables/useReservationApi', () => ({
  useReservationApi: () => emptyReservationApi,
}))
mockNuxtImport('useResourceName', () => () => ({
  resourceName: computed(() => 'Bookable Item'),
  load: vi.fn().mockResolvedValue(undefined),
}))
const mockApi = vi.fn()
mockNuxtImport('useApi', () => () => mockApi)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), info: vi.fn(), warn: vi.fn(), error: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn(), close: vi.fn() }))

beforeEach(() => {
  roleState.roleName = 'ADMIN'
  roleState.permissions = []
  roleState.roleLoadFailed = false
  mockApi.mockReset().mockResolvedValue({ data: [] })
})

const cases: Array<[string, Component, string]> = [
  ['LineManager', LineManager, '.pi-plus'],
  ['MenuManager', MenuManager, '.pi-plus'],
  ['SlotManager', SlotManager, '.pi-plus'],
  ['WeeklyScheduleManager', WeeklyScheduleManager, '.pi-plus'],
  ['EmergencyClosureForm', EmergencyClosureForm, '.pi-send'],
]

async function mountPart(component: Component) {
  const wrapper = await mountSuspended(component, { props: { teamId: 'team-slug' } })
  await flushPromises()
  return wrapper
}

describe.each(cases)('%s の管理ボタン（CMP-261225-0240）', (_name, component, selector) => {
  it('ADMIN には出す（対照）', async () => {
    const wrapper = await mountPart(component)
    expect(wrapper.findAll(selector).length).toBeGreaterThan(0)
  }, 60000)

  it('MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN には出す', async () => {
    roleState.roleName = 'DEPUTY_ADMIN'
    roleState.permissions = ['MANAGE_RESERVATIONS']
    const wrapper = await mountPart(component)
    expect(wrapper.findAll(selector).length).toBeGreaterThan(0)
  }, 60000)

  it('MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN には出さない', async () => {
    roleState.roleName = 'DEPUTY_ADMIN'
    roleState.permissions = []
    const wrapper = await mountPart(component)
    expect(wrapper.findAll(selector)).toHaveLength(0)
  }, 60000)

  it('権限の取得に失敗したら出さない', async () => {
    roleState.roleName = 'DEPUTY_ADMIN'
    roleState.permissions = ['MANAGE_RESERVATIONS']
    roleState.roleLoadFailed = true
    const wrapper = await mountPart(component)
    expect(wrapper.findAll(selector)).toHaveLength(0)
  }, 60000)
})
