// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { computed, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import FavoriteToggleButton from './FavoriteToggleButton.vue'

// 先行リリース A4-5 T3（AC-1c・AC-1k）: お気に入りは範囲外。
// 閉鎖・未取得・取得失敗ではボタンを描かず、check・登録・解除の要求は 0 件。開放が確定したら取り直す。
const h = vi.hoisted(() => ({
  open: null as unknown as { value: boolean },
  check: vi.fn(),
  addFavorite: vi.fn(),
  removeFavorite: vi.fn(),
}))
mockNuxtImport('useExtendedScopeOpen', () => () => h.open)
vi.mock('~/composables/useFavoritesApi', () => ({
  useFavoritesApi: () => ({ check: h.check, addFavorite: h.addFavorite, removeFavorite: h.removeFavorite }),
}))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn() }) }))
vi.mock('vue-i18n', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-i18n')>()),
  useI18n: () => ({ t: (key: string) => key }),
}))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => ({ isAuthenticated: true }) }))

h.open = ref(false)
const BTN = '[data-testid="favorite-toggle-TEAM-12"]'
let wrapper: VueWrapper | undefined
function render() {
  wrapper = mount(FavoriteToggleButton, {
    props: { entityType: 'TEAM', entityId: '12', entityName: 'チーム' },
    global: { stubs: { Button: { template: '<button v-bind="$attrs" @click="$emit(\'click\')" />' } } },
  })
  return wrapper
}

beforeEach(() => {
  h.open.value = false
  h.check.mockReset().mockResolvedValue({ isFavorited: false, favoriteId: null })
  h.addFavorite.mockReset().mockResolvedValue({ favoriteId: 'f1' })
  h.removeFavorite.mockReset().mockResolvedValue(undefined)
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

describe('FavoriteToggleButton の閉鎖（AC-1c）', () => {
  it('閉鎖・未取得・取得失敗（open=false）ではボタンを描かず check も 0 件', async () => {
    const view = render()
    await flushPromises()
    expect(view.find(BTN).exists()).toBe(false)
    expect(h.check).toHaveBeenCalledTimes(0)
    expect(h.addFavorite).toHaveBeenCalledTimes(0)
    expect(h.removeFavorite).toHaveBeenCalledTimes(0)
  })

  it('開放中は check を 1 回呼んでボタンを描き、押すと登録する（対照）', async () => {
    h.open.value = true
    const view = render()
    await flushPromises()
    expect(view.find(BTN).exists()).toBe(true)
    expect(h.check).toHaveBeenCalledTimes(1)
    await view.get(BTN).trigger('click')
    await flushPromises()
    expect(h.addFavorite).toHaveBeenCalledTimes(1)
  })
})

describe('FavoriteToggleButton の状態遷移（AC-1k）', () => {
  it('未取得→開放で check を 1 回だけ取り直し、ボタンを描く', async () => {
    const view = render()
    await flushPromises()
    expect(h.check).toHaveBeenCalledTimes(0)
    h.open.value = true
    await flushPromises()
    expect(h.check).toHaveBeenCalledTimes(1)
    expect(view.find(BTN).exists()).toBe(true)
    h.open.value = false
    await flushPromises()
    expect(view.find(BTN).exists()).toBe(false)
    expect(h.check).toHaveBeenCalledTimes(1)
  })
})
