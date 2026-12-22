import { describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import PurchaseReauthDialog from '~/components/payment/PurchaseReauthDialog.vue'

describe('購入再認証', () => {
  const props = () => ({ open: true, organization: 'Example Org', item: 'Credit', amount: '¥1,000', passkeyAvailable: true, emailAvailable: true, authenticatePasskey: vi.fn().mockResolvedValue(true), sendEmailCode: vi.fn().mockResolvedValue(undefined), authenticateEmail: vi.fn().mockResolvedValue(true) })
  it('追加の取引条件を内容の後に表示できる', async () => {
    const w = await mountSuspended(PurchaseReauthDialog, {
      props: props(), slots: { default: '<p data-testid="extra-terms">Monthly</p>' },
      global: { stubs: { teleport: true } },
    })
    expect(w.get('[data-testid="extra-terms"]').text()).toBe('Monthly')
  })
  it('組織と金額のない操作は対象のみを表示する', async () => {
    const p = { ...props(), organization: undefined, amount: undefined }
    const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    expect(w.findAll('dt')).toHaveLength(1)
    expect(w.findAll('dd')).toHaveLength(1)
    expect(w.find('dd').text()).toBe('Credit')
  })
  it('購入内容を表示し、利用者の操作でパスキーを認証する', async () => {
    const p = props(); const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    expect(w.text()).toContain('Example Org'); expect(w.text()).toContain('Credit'); expect(w.text()).toContain('¥1,000')
    expect(p.authenticatePasskey).not.toHaveBeenCalled()
    await w.get('[data-testid="passkey"]').trigger('click'); await flushPromises()
    expect(p.authenticatePasskey).toHaveBeenCalledTimes(1); expect(w.emitted('authenticated')).toHaveLength(1)
  })
  it('メールOTPは明示選択時のみ送信し、コード照合後に成功を通知する', async () => {
    const p = { ...props(), passkeyAvailable: false }; const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    expect(p.sendEmailCode).not.toHaveBeenCalled()
    await w.get('[data-testid="email"]').trigger('click'); await flushPromises()
    expect(p.sendEmailCode).toHaveBeenCalledTimes(1)
    await w.get('input').setValue('123456'); await w.get('form').trigger('submit'); await flushPromises()
    expect(p.authenticateEmail).toHaveBeenCalledWith('123456'); expect(w.emitted('authenticated')).toHaveLength(1)
  })
  it('キャンセルは認証せず、処理中の重複操作を防ぐ', async () => {
    const p = props(); const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    await w.get('[data-testid="cancel"]').trigger('click'); expect(w.emitted('cancel')).toHaveLength(1); expect(p.authenticatePasskey).not.toHaveBeenCalled()
    let finish!: (value: boolean) => void
    p.authenticatePasskey.mockReturnValue(new Promise<boolean>(resolve => { finish = resolve }))
    await w.get('[data-testid="passkey"]').trigger('click'); await w.get('[data-testid="passkey"]').trigger('click')
    expect(p.authenticatePasskey).toHaveBeenCalledTimes(1); finish(true); await flushPromises()
  })
  it('認証待ちにキャンセルまたは購入内容を変更すると遅延成功を通知しない', async () => {
    let finish!: (value: boolean) => void
    const p = props()
    p.authenticatePasskey.mockReturnValue(new Promise<boolean>(resolve => { finish = resolve }))
    const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    await w.get('[data-testid="passkey"]').trigger('click')
    await w.get('[data-testid="cancel"]').trigger('click')
    await w.setProps({ organization: '別の組織' })
    finish(true); await flushPromises()
    expect(w.emitted('authenticated')).toBeUndefined()
  })

  it('期限切れや取引変更時には再確認を求めるサーバーの文言を表示する', async () => {
    const p = props()
    p.authenticatePasskey.mockRejectedValue({ data: { error: {
      code: 'PAYMENT_APPROVAL_001', message: 'Review the purchase details and verify your identity again.',
    } } })
    const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    await w.get('[data-testid="passkey"]').trigger('click'); await flushPromises()
    expect(w.get('[role="alert"]').text()).toBe('Review the purchase details and verify your identity again.')
    expect(w.emitted('authenticated')).toBeUndefined()
  })

  it('確認済みのメールを使えない場合は再送を止め、パスキーを案内する', async () => {
    const p = props()
    p.authenticatePasskey.mockResolvedValue(false)
    p.sendEmailCode.mockRejectedValue({ data: { error: { code: 'AUTH_081' } } })
    const w = await mountSuspended(PurchaseReauthDialog, { props: p, global: { stubs: { teleport: true } } })
    expect(w.find('[data-testid="email"]').exists()).toBe(false)
    await w.get('[data-testid="passkey"]').trigger('click')
    await flushPromises()
    await w.get('[data-testid="email"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="email"]').exists()).toBe(false)
    expect(w.find('[data-testid="passkey"]').exists()).toBe(true)
    expect(w.get('[role="alert"]').text()).toMatch(/passkey|パスキー/i)
  })

})
