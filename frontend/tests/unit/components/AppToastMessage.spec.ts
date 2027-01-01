import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import AppToastMessage from '~/components/AppToastMessage.vue'

const remove = vi.hoisted(() => vi.fn())
vi.mock('primevue/usetoast', async original => ({ ...await original<typeof import('primevue/usetoast')>(), useToast: () => ({ add: vi.fn(), remove }) }))

describe('AppToastMessage', () => {
  beforeEach(() => remove.mockReset())

  it('CMP-261227-0843: 通知が消えるまでの間に「元に戻す」を二度押ししても、コールバックは1回だけ', async () => {
    const onUndo = vi.fn()
    const message = { summary: '削除しました', detail: '牛乳を買う', data: { undoAction: true, undoLabel: '元に戻す', onUndo } }
    const wrapper = mount(AppToastMessage, { props: { message } })
    expect(wrapper.text()).toContain('牛乳を買う')
    const button = wrapper.get('[data-testid="undo-toast-button"]')
    await button.trigger('click')
    await button.trigger('click')
    expect(onUndo).toHaveBeenCalledTimes(1)
    expect(remove).toHaveBeenCalledWith(message)
  })

  it('CMP-261230-1248: ボタンのアイコンは指定できる。無ければ「元に戻す」のもの', () => {
    const icon = (data: object) => mount(AppToastMessage, { props: { message: { data: { undoAction: true, undoLabel: 'x', onUndo: vi.fn(), ...data } } } }).get('button i').classes()
    expect(icon({ undoIcon: 'pi pi-arrow-right' })).toContain('pi-arrow-right')
    expect(icon({ undoIcon: 'pi pi-arrow-right' })).not.toContain('pi-undo')
    expect(icon({})).toContain('pi-undo')
  })
})
