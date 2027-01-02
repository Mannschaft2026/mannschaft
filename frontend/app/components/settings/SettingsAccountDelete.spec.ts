import { mount, flushPromises } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import SettingsAccountDelete from './SettingsAccountDelete.vue'

const { api, logout, error, navigate } = vi.hoisted(() => ({
  api: vi.fn(), logout: vi.fn(), error: vi.fn(), navigate: vi.fn(),
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useAuthStore', () => () => ({ logout }))
mockNuxtImport('useNotification', () => () => ({ error }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('navigateTo', () => navigate)
const Button = defineComponent({
  props: { label: String, disabled: Boolean, loading: Boolean },
  template: '<button :disabled="disabled || loading">{{ label }}</button>',
})
const Dialog = defineComponent({
  props: { visible: Boolean },
  template: '<section v-if="visible"><slot /></section>',
})
function render() {
  return mount(SettingsAccountDelete, {
    global: { stubs: { Button, Dialog }, mocks: { $t: (key: string) => key } },
  })
}
describe('プロフィール画面の退会確認', () => {
  beforeEach(() => vi.resetAllMocks())
  it('最終確認文を表示する', async () => {
    const wrapper = render()
    await wrapper.get('button').trigger('click')
    expect(wrapper.get('section').text()).toContain('deletion_preview.confirm_message')
  })
  it('処理中と受付後の連打で再送信しない', async () => {
    let resolve!: () => void
    api.mockImplementation(() => new Promise<void>((done) => { resolve = done }))
    const wrapper = render()
    await wrapper.get('button').trigger('click')
    const confirm = wrapper.findAll('button').at(-1)!
    // DOMのdisabled反映前の同一フレームの連打も防止する。
    confirm.element.click()
    confirm.element.click()
    await flushPromises()
    expect(api).toHaveBeenCalledTimes(1)
    expect(api).toHaveBeenCalledWith('/api/v1/users/me', { method: 'DELETE' })
    expect(confirm.attributes('disabled')).toBeDefined()
    resolve()
    await flushPromises()
    expect(logout).toHaveBeenCalledTimes(1)
    expect(navigate).toHaveBeenCalledWith('/login')
    confirm.element.click()
    await flushPromises()
    expect(api).toHaveBeenCalledTimes(1)
  })
  it('失敗を通知して再試行できる', async () => {
    api.mockRejectedValueOnce(new Error('通信失敗')).mockResolvedValueOnce(undefined)
    const wrapper = render()
    await wrapper.get('button').trigger('click')
    const confirm = wrapper.findAll('button').at(-1)!
    await confirm.trigger('click')
    await flushPromises()
    expect(error).toHaveBeenCalledWith('settings.delete_account.delete_error')
    expect(logout).not.toHaveBeenCalled()
    expect(confirm.attributes('disabled')).toBeUndefined()
    await confirm.trigger('click')
    await flushPromises()
    expect(api).toHaveBeenCalledTimes(2)
    expect(logout).toHaveBeenCalledTimes(1)
  })
})
