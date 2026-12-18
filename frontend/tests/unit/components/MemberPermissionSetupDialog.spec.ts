/**
 * 陣 A4-7 T3a（CMP-261217-2355）: 初期設定ダイアログは既定権限の件数を固定しない。
 *
 * 先行リリースの閉鎖中は GET `/api/v1/admin/member-permissions` が範囲外の MANAGE_FILES を除いた 2 件、
 * 開放中は 3 件を返す。どちらでもダイアログを表示し、保存は受け取った件数のまま PUT する。
 */
import { defineComponent } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import MemberPermissionSetupDialog from '~/components/MemberPermissionSetupDialog.vue'

const { mockApi, notifySuccess, notifyError } = vi.hoisted(() => ({
  mockApi: vi.fn(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
}))

mockNuxtImport('useApi', () => () => mockApi)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({
  success: notifySuccess,
  error: notifyError,
  warn: vi.fn(),
  info: vi.fn(),
}))

/** PrimeVue Dialog のテレポートを避ける外枠（スロットはそのまま描画）。 */
const DialogStub = defineComponent({
  props: { visible: { type: Boolean, default: false }, header: { type: String, default: '' } },
  emits: ['update:visible'],
  template: '<section v-if="visible" data-testid="member-permission-setup"><slot /><slot name="footer" /></section>',
})

const CLOSED_SETTINGS = [
  { name: 'MANAGE_SCHEDULES', enabled: false, inherited: true },
  { name: 'MANAGE_POSTS', enabled: true, inherited: true },
]
const OPEN_SETTINGS = [...CLOSED_SETTINGS, { name: 'MANAGE_FILES', enabled: false, inherited: true }]

async function mountDialog() {
  return mountSuspended(MemberPermissionSetupDialog, {
    props: { scopeType: 'TEAM', scopeId: 10, slug: 'team-a', roleName: 'ADMIN' },
    global: { stubs: { Dialog: DialogStub, NuxtLink: true } },
  })
}

describe('MemberPermissionSetupDialog の件数', () => {
  beforeEach(() => {
    mockApi.mockReset()
    notifySuccess.mockReset()
    notifyError.mockReset()
    sessionStorage.clear()
  })

  it.each([
    ['閉鎖中の 2 件', CLOSED_SETTINGS],
    ['開放中の 3 件', OPEN_SETTINGS],
  ])('%s を表示し、そのまま保存する', async (_label, settings) => {
    mockApi.mockImplementation((_url: string, options?: { method?: string }) =>
      Promise.resolve(options?.method === 'PUT' ? {} : { data: { permissions: settings.map(s => ({ ...s })) } }),
    )
    const wrapper = await mountDialog()
    await flushPromises()

    expect(wrapper.find('[data-testid="member-permission-setup"]').exists()).toBe(true)
    const switches = wrapper.findAllComponents({ name: 'ToggleSwitch' })
    expect(switches).toHaveLength(settings.length)

    const saveButton = wrapper.findAllComponents({ name: 'Button' })
      .find(button => button.props('label') === 'scopeGuide.setup.save')
    expect(saveButton).toBeDefined()
    await saveButton!.trigger('click')
    await flushPromises()

    const putCall = mockApi.mock.calls.find(([, options]) => options?.method === 'PUT')
    expect(putCall).toBeDefined()
    expect(putCall![1].query).toEqual({ scopeType: 'TEAM', scopeId: 10 })
    expect(putCall![1].body).toEqual({
      permissions: settings.map(({ name, enabled }) => ({ name, enabled })),
    })
    expect(notifySuccess).toHaveBeenCalledWith('scopeGuide.setup.saved')
    expect(wrapper.find('[data-testid="member-permission-setup"]').exists()).toBe(false)
  })

  it('既定権限が空なら表示しない', async () => {
    mockApi.mockResolvedValue({ data: { permissions: [] } })
    const wrapper = await mountDialog()
    await flushPromises()
    expect(wrapper.find('[data-testid="member-permission-setup"]').exists()).toBe(false)
  })
})
