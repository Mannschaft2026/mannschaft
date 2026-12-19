import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { describe, expect, it, vi } from 'vitest'
import PurchaseReauthDialog from './PurchaseReauthDialog.vue'

async function mountDialog(passkeyAvailable: boolean, authenticatePasskey = vi.fn().mockResolvedValue(false)) {
  return mountSuspended(PurchaseReauthDialog, {
    props: {
      open: true,
      item: '会費',
      amount: '1,000円',
      passkeyAvailable,
      emailAvailable: true,
      authenticatePasskey,
      sendEmailCode: vi.fn().mockResolvedValue(undefined),
      authenticateEmail: vi.fn().mockResolvedValue(true),
    },
    global: { stubs: { Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' } } },
  })
}

describe('PurchaseReauthDialog', () => {
  it('パスキーを先に提示し、確認できなければ登録メールを使える', async () => {
    const dialog = await mountDialog(true)
    expect(dialog.find('[data-testid="email"]').exists()).toBe(false)
    await dialog.get('[data-testid="passkey"]').trigger('click')
    await flushPromises()
    await dialog.get('[data-testid="email"]').trigger('click')
    await flushPromises()
    await dialog.get('#purchase-reauth-code').setValue('123456')
    await dialog.get('form').trigger('submit')
    await flushPromises()
    expect(dialog.emitted('authenticated')).toHaveLength(1)
    await dialog.setProps({ item: '別の会費' })
    expect(dialog.find('[data-testid="email"]').exists()).toBe(false)
  })

  it('パスキー非対応の環境では最初から登録メールを使える', async () => {
    const dialog = await mountDialog(false)
    expect(dialog.find('[data-testid="passkey"]').exists()).toBe(false)
    expect(dialog.find('[data-testid="email"]').exists()).toBe(true)
  })

  it('パスキーが成立した場合は登録メールを提示せず本人確認を終了する', async () => {
    const dialog = await mountDialog(true, vi.fn().mockResolvedValue(true))
    await dialog.get('[data-testid="passkey"]').trigger('click')
    await flushPromises()
    expect(dialog.find('[data-testid="email"]').exists()).toBe(false)
    expect(dialog.emitted('authenticated')).toHaveLength(1)
  })
})
