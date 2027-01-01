// @vitest-environment nuxt
/**
 * CMP-261231-0025: 利用者が押すログアウト（ヘッダー・サイドメニュー）は、ログアウトの前に未保存の確認を出し、
 * 取り消されたらログアウトしない（API も送らない）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import AppHeader from '~/components/shell/AppHeader.vue'
import GlobalSidebar from '~/components/shell/GlobalSidebar.vue'

const mocks = vi.hoisted(() => ({
  serverLogout: vi.fn(async () => undefined),
  confirmUnsaved: vi.fn<() => boolean>(),
}))
vi.mock('~/composables/useUnsavedChangesGuard', async importOriginal => ({
  ...await importOriginal<typeof import('~/composables/useUnsavedChangesGuard')>(),
  confirmUnsavedBeforeLogout: mocks.confirmUnsaved,
}))
mockNuxtImport('useAuthStore', () => () => ({
  serverLogout: mocks.serverLogout,
  isAuthenticated: true,
  isSystemAdmin: false,
  currentUser: { id: 1, displayName: 'テスト', avatarUrl: null },
  loadFromStorage: vi.fn(),
}))

const ENTRIES = [
  { name: 'ヘッダー', component: AppHeader, props: {} },
  // サイドメニューのログアウトはモバイルのドロワー（forceWide）にだけ出る
  { name: 'サイドメニュー', component: GlobalSidebar, props: { forceWide: true } },
] as const

async function pressLogout({ component, props }: (typeof ENTRIES)[number]) {
  const wrapper = await mountSuspended(component as typeof AppHeader, {
    props,
    global: { stubs: { Popover: { template: '<div><slot /></div>' }, NotificationBell: true } },
  })
  const label = useNuxtApp().$i18n.t('button.logout')
  const button = wrapper.findAll('button').find(b => b.text().includes(label) || b.attributes('aria-label') === label)
  expect(button, 'ログアウトのボタン').toBeTruthy()
  await button!.trigger('click')
  await flushPromises()
  wrapper.unmount()
}

beforeEach(() => {
  mocks.serverLogout.mockClear()
  mocks.confirmUnsaved.mockReset()
})

describe.each(ENTRIES)('CMP-261231-0025 $name のログアウト', (entry) => {
  it('未保存の確認を取り消すとログアウトしない', async () => {
    mocks.confirmUnsaved.mockReturnValue(false)
    await pressLogout(entry)
    expect(mocks.confirmUnsaved).toHaveBeenCalledTimes(1)
    expect(mocks.serverLogout).not.toHaveBeenCalled()
  })

  it('確認を通ればログアウトする', async () => {
    mocks.confirmUnsaved.mockReturnValue(true)
    await pressLogout(entry)
    expect(mocks.serverLogout).toHaveBeenCalledTimes(1)
  })
})
