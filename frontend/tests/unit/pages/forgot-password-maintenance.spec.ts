import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ForgotPasswordPage from '~/pages/forgot-password.vue'

/** CMP-261224-2207: メンテナンスで断られた再設定の依頼を「メールを送信しました」と見せない。 */
const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)

const rejection = (statusCode: number, code: string) =>
  Object.assign(new Error(code), { statusCode, data: { error: { code } } })
let unmount: (() => void) | undefined

async function submit() {
  const wrapper = await mountSuspended(ForgotPasswordPage)
  unmount = () => wrapper.unmount()
  await wrapper.get('#email').setValue('someone@example.com')
  await wrapper.get('form').trigger('submit')
  await vi.waitFor(() => expect(api).toHaveBeenCalledTimes(1))
  await flushPromises()
  return wrapper
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(() => {
  api.mockReset()
})
afterEach(() => {
  unmount?.()
  unmount = undefined
})

describe('パスワード再設定の依頼', () => {
  it.each(['ADMIN_010', 'ADMIN_011'])('メンテナンス（%s）で断られたら、入力を残してフォームのままにする', async (code) => {
    api.mockRejectedValue(rejection(503, code))
    const wrapper = await submit()
    expect(wrapper.find('form').exists()).toBe(true)
    expect((wrapper.get('#email').element as HTMLInputElement).value).toBe('someone@example.com')
  })

  it.each([
    ['成功', () => api.mockResolvedValue(undefined)],
    ['404', () => api.mockRejectedValue(rejection(404, 'AUTH_001'))],
    ['ほかの 503', () => api.mockRejectedValue(rejection(503, 'COMMON_999'))],
  ])('%s では、登録の有無が分からないよう同じ完了画面を出す', async (_label, arrange) => {
    arrange()
    const wrapper = await submit()
    expect(wrapper.find('form').exists()).toBe(false)
  })
})
