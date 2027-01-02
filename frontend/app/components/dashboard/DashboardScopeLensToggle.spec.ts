import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import DashboardScopeLensToggle from './DashboardScopeLensToggle.vue'

const mocks = vi.hoisted(() => ({
  useRoleAccess: vi.fn(),
  useScopeDashboardStore: vi.fn(),
  loadPermissions: vi.fn().mockResolvedValue(undefined),
  setAdminLens: vi.fn(),
}))

mockNuxtImport('useRoleAccess', () => mocks.useRoleAccess)
mockNuxtImport('useScopeDashboardStore', () => mocks.useScopeDashboardStore)

const STORAGE_KEY = 'admin-lens-onboarding-seen'
let isAdminOrDeputy = ref(true)
let lensOn = ref(false)

function mountToggle(scopeType: 'TEAM' | 'ORGANIZATION' = 'TEAM') {
  return mountSuspended(DashboardScopeLensToggle, {
    props: { scopeType, slug: 'test-scope' },
    global: { mocks: { $t: (key: string) => key } },
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  isAdminOrDeputy = ref(true)
  lensOn = ref(false)
  mocks.useRoleAccess.mockReturnValue({ isAdminOrDeputy, loadPermissions: mocks.loadPermissions })
  mocks.useScopeDashboardStore.mockReturnValue({
    isAdminLensOn: () => lensOn.value,
    setAdminLens: mocks.setAdminLens.mockImplementation((_type: string, _slug: string, on: boolean) => {
      lensOn.value = on
    }),
  })
})

describe('管理者レンズの初回ヒント', () => {
  // happy-dom は座標を計算しないため、実際の重なり・折り返しはブラウザでも確認する。
  it('ヒントを通常フローに置き、隣のタブの幅をヒントの長文で奪わない', async () => {
    const wrapper = await mountToggle()
    const hint = wrapper.get('[role="status"]')

    expect([...hint.element.parentElement!.classList]).toEqual(expect.arrayContaining(['flex-col', 'shrink-0']))
    expect(hint.classes()).not.toContain('absolute')
    expect(hint.classes()).toEqual(expect.arrayContaining(['w-0', 'min-w-full']))
    expect(hint.get('span').classes()).toEqual(expect.arrayContaining(['min-w-0', 'flex-1', 'break-words']))
  })

  it('閉じるボタンは44×44px以上のタップ領域を持つ', async () => {
    const wrapper = await mountToggle()

    expect(wrapper.get('[role="status"] button').classes()).toEqual(
      expect.arrayContaining(['min-h-11', 'min-w-11', 'shrink-0']),
    )
  })

  it.each(['TEAM', 'ORGANIZATION'] as const)('%sでヒントを閉じると既読を保存し、再表示しない', async (scopeType) => {
    const wrapper = await mountToggle(scopeType)
    expect(wrapper.find('[role="status"]').exists()).toBe(true)
    expect(mocks.loadPermissions).toHaveBeenCalledTimes(1)

    await wrapper.get('[role="status"] button').trigger('click')

    expect(wrapper.find('[role="status"]').exists()).toBe(false)
    expect(localStorage.getItem(STORAGE_KEY)).toBe('1')
    expect(mocks.setAdminLens).not.toHaveBeenCalled()
    wrapper.unmount()
    const remounted = await mountToggle(scopeType)
    expect(remounted.find('[role="status"]').exists()).toBe(false)
  })

  it('レンズを切り替えるとヒントも閉じ、管理者からメンバーに戻れる', async () => {
    const wrapper = await mountToggle()

    await wrapper.get('[data-lens="admin"]').trigger('click')

    expect(mocks.setAdminLens).toHaveBeenLastCalledWith('TEAM', 'test-scope', true)
    expect(wrapper.get('[data-lens="admin"]').attributes('aria-pressed')).toBe('true')
    expect(wrapper.find('[role="status"]').exists()).toBe(false)
    expect(localStorage.getItem(STORAGE_KEY)).toBe('1')

    await wrapper.get('[data-lens="member"]').trigger('click')

    expect(mocks.setAdminLens).toHaveBeenLastCalledWith('TEAM', 'test-scope', false)
    expect(wrapper.get('[data-lens="member"]').attributes('aria-pressed')).toBe('true')
  })

  it('非管理者にはトグルもヒントも描画しない', async () => {
    isAdminOrDeputy.value = false

    const wrapper = await mountToggle()

    expect(wrapper.find('[role="group"]').exists()).toBe(false)
    expect(wrapper.find('[role="status"]').exists()).toBe(false)
    expect(mocks.setAdminLens).not.toHaveBeenCalled()
  })

  it('実コンポーネントのタップは1回だけ切り替え、後続clickを無視する', async () => {
    const wrapper = await mountToggle()
    const admin = wrapper.get('[data-lens="admin"]')

    await admin.trigger('touchstart', { touches: [{ clientX: 100, clientY: 200 }] })
    await admin.trigger('touchend')
    await admin.trigger('click')

    expect(mocks.setAdminLens).toHaveBeenCalledExactlyOnceWith('TEAM', 'test-scope', true)
    expect(wrapper.find('[role="status"]').exists()).toBe(false)
  })

  it('実コンポーネントの横スワイプと後続clickは切り替えず、ヒントを維持する', async () => {
    const wrapper = await mountToggle()
    const admin = wrapper.get('[data-lens="admin"]')

    await admin.trigger('touchstart', { touches: [{ clientX: 100, clientY: 200 }] })
    await admin.trigger('touchmove', { touches: [{ clientX: 120, clientY: 202 }] })
    await admin.trigger('touchend')
    await admin.trigger('click')

    expect(mocks.setAdminLens).not.toHaveBeenCalled()
    expect(wrapper.find('[role="status"]').exists()).toBe(true)
    expect(localStorage.getItem(STORAGE_KEY)).toBeNull()
  })
})
