import { afterEach, describe, expect, it, vi } from 'vitest'
import type { VueWrapper } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ConfirmDialog from 'primevue/confirmdialog'

/** 実物の PrimeVue ConfirmDialog を通して、承諾の回数と「自分の確認だけを閉じる」ことを確かめる（CMP-261225-2346）。 */
type Confirm = ReturnType<typeof useConfirmDialog>
let wrapper: VueWrapper | undefined
async function setup() {
  let first!: Confirm
  let second!: Confirm
  const user = (receive: (confirm: Confirm) => void) =>
    defineComponent({ setup: () => { receive(useConfirmDialog()); return () => null } })
  const First = user((c) => { first = c })
  const Second = user((c) => { second = c })
  wrapper = await mountSuspended(defineComponent({
    setup: () => () => h('div', [h(ConfirmDialog), h(First), h(Second)]),
  }))
  return { first, second }
}
const dialog = () => document.querySelector('.p-confirmdialog')
const button = (part: 'accept' | 'reject') =>
  document.querySelector<HTMLButtonElement>(`.p-confirmdialog-${part}-button`)!
async function show(confirm: Confirm, options: Partial<Parameters<Confirm['confirmAction']>[0]> = {}) {
  confirm.confirmAction({ message: '削除しますか', onAccept: vi.fn(), ...options })
  await nextTick()
  await nextTick()
  expect(dialog()).not.toBeNull()
}
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('useConfirmDialog', () => {
  it('閉じ終わる前にもう一度押されても、承諾は1回だけ。次の確認では改めて承諾できる', async () => {
    const { first } = await setup()
    const onAccept = vi.fn()
    for (const times of [1, 2]) {
      await show(first, { onAccept })
      const accept = button('accept')
      accept.click()
      accept.click()
      expect(onAccept).toHaveBeenCalledTimes(times)
      await nextTick()
    }
  })

  it('キャンセルした確認は、閉じ終わる前に承諾を押しても実行しない', async () => {
    const { first } = await setup()
    const onAccept = vi.fn()
    const onReject = vi.fn()
    await show(first, { onAccept, onReject })
    const accept = button('accept')
    button('reject').click()
    accept.click()
    expect(onReject).toHaveBeenCalledTimes(1)
    expect(onAccept).not.toHaveBeenCalled()
  })

  it('onAccept の戻り値をそのまま返す', async () => {
    const { first } = await setup()
    const result = Promise.resolve()
    await show(first, { onAccept: () => result })
    const options = wrapper!.getComponent(ConfirmDialog).vm.$data as unknown as { confirmation: { accept: () => unknown } }
    expect(options.confirmation.accept()).toBe(result)
  })

  it('closeConfirm は自分の確認を閉じ、承諾もキャンセルも実行しない', async () => {
    const { first } = await setup()
    const onAccept = vi.fn()
    const onReject = vi.fn()
    await show(first, { onAccept, onReject })
    first.closeConfirm()
    await nextTick()
    await nextTick()
    expect(dialog()).toBeNull()
    expect(onAccept).not.toHaveBeenCalled()
    expect(onReject).not.toHaveBeenCalled()
  })

  it.each(['確認を出していない', '承諾した', 'キャンセルした', '×で閉じた', '別の確認に置き換わった'])(
    '%sときの closeConfirm は、他の部品の確認を閉じない',
    async (state) => {
      const { first, second } = await setup()
      if (state !== '確認を出していない') await show(first)
      if (state === '承諾した') button('accept').click()
      if (state === 'キャンセルした') button('reject').click()
      if (state === '×で閉じた') document.querySelector<HTMLButtonElement>('.p-dialog-close-button')!.click()
      await nextTick()
      const onAccept = vi.fn()
      await show(second, { onAccept })
      first.closeConfirm()
      await nextTick()
      await nextTick()
      expect(dialog()).not.toBeNull()
      button('accept').click()
      expect(onAccept).toHaveBeenCalledTimes(1)
    },
  )
})
