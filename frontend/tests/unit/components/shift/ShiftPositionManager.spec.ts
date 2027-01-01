import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftPositionManager from '../../../../app/components/shift/ShiftPositionManager.vue'

const { getPositions, deletePosition, success } = vi.hoisted(() => ({ getPositions: vi.fn(), deletePosition: vi.fn(), success: vi.fn() }))

mockNuxtImport('useShiftApi', () => () => ({ getPositions, deletePosition }))
mockNuxtImport('useNotification', () => () => ({ success, error: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => { resolve = res })
  return { promise, resolve }
}

beforeEach(() => {
  vi.clearAllMocks()
  getPositions.mockResolvedValue({ data: [{ id: 7, name: '受付', displayOrder: 1 }] })
  vi.stubGlobal('confirm', vi.fn(() => true))
})

afterEach(() => { vi.unstubAllGlobals() })

const ButtonStub = defineComponent({ props: ['icon', 'disabled'], template: '<button :data-icon="icon" :disabled="disabled"><slot /></button>' })
async function setup() {
  const wrapper = mount(ShiftPositionManager, { props: { teamId: 3 }, global: { stubs: { Button: ButtonStub, Skeleton: true, DashboardEmptyState: true, Dialog: true, InputText: true, InputNumber: true } } })
  await flushPromises()
  return wrapper
}

describe('ポジション削除', () => {
  it('削除と再読込が終わるまで連打を抑え、完了後は再操作できる', async () => {
    const deletion = deferred<undefined>()
    const reload = deferred<{ data: never[] }>()
    deletePosition.mockReturnValueOnce(deletion.promise).mockResolvedValue(undefined)
    getPositions.mockResolvedValueOnce({ data: [{ id: 7, name: '受付', displayOrder: 1 }] }).mockReturnValueOnce(reload.promise).mockResolvedValue({ data: [] })
    const wrapper = await setup()
    const vm = wrapper.vm as unknown as { remove: (id: number) => Promise<void> }
    const first = vm.remove(7)
    void vm.remove(7)
    expect(deletePosition).toHaveBeenCalledTimes(1)
    expect(confirm).toHaveBeenCalledTimes(1)
    deletion.resolve(undefined)
    await flushPromises()
    void vm.remove(7)
    expect(deletePosition).toHaveBeenCalledTimes(1)
    reload.resolve({ data: [] })
    await first
    await vm.remove(7)
    expect(deletePosition).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('削除ボタンを連打しても削除要求は1回だけ送る', async () => {
    const deletion = deferred<undefined>()
    deletePosition.mockReturnValue(deletion.promise)
    const wrapper = await setup()
    const button = wrapper.get('[data-icon="pi pi-trash"]')
    button.element.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    button.element.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    expect(deletePosition).toHaveBeenCalledTimes(1)
    deletion.resolve(undefined)
    await flushPromises()
    wrapper.unmount()
  })

  it('削除失敗後は再試行できる', async () => {
    deletePosition.mockRejectedValueOnce(new Error('failed')).mockResolvedValueOnce(undefined)
    const wrapper = await setup()
    const vm = wrapper.vm as unknown as { remove: (id: number) => Promise<void> }
    await expect(vm.remove(7)).rejects.toThrow('failed')
    await vm.remove(7)
    expect(deletePosition).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })
})
