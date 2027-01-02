import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, nextTick } from 'vue'

const loadMocks = vi.hoisted(() => ({
  getScopedCirculation: vi.fn().mockResolvedValue({ data: { id: 100, title: '回覧テスト', body: '本文', status: 'ACTIVE' } }),
  getAttachments: vi.fn().mockResolvedValue({ data: [] }),
  getRecipients: vi.fn().mockResolvedValue({ data: [{ id: 1, userId: 42, status: 'PENDING' }] }),
}))

const mockGetSeals = vi.fn()
vi.mock('~/composables/useSealApi', () => ({
  useSealApi: () => ({ getSeals: mockGetSeals }),
}))

const mockSkipStamp = vi.fn()
vi.mock('~/composables/useCirculationApi', () => ({
  useCirculationApi: () => ({ ...loadMocks, skipStamp: mockSkipStamp, stampDocument: vi.fn() }),
}))

vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ showError: vi.fn(), showSuccess: vi.fn() }),
}))

vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ currentUser: { id: 42 }, isAuthenticated: false, loadFromStorage: vi.fn() }),
}))

const CirculationConfirmModal = (await import('~/components/dashboard/CirculationConfirmModal.vue')).default
const item = { id: '100', title: '回覧テスト', circulatedAt: '', deadline: null }
const Dialog = defineComponent({ template: '<div><slot /><slot name="footer" /></div>' })
const Button = defineComponent({
  inheritAttrs: false,
  props: ['disabled'],
  emits: ['click'],
  template: '<button v-bind="$attrs" :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
})

async function mountModal() {
  const wrapper = await mountSuspended(CirculationConfirmModal, {
    props: { visible: true, item, scopeType: 'TEAM' as const, scopeId: '1' },
    global: { stubs: { Dialog, Button, NuxtLink: true } },
  })
  await flushPromises()
  return wrapper
}

describe('CirculationConfirmModal の本人スキップ', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mockGetSeals.mockResolvedValue([])
    mockSkipStamp.mockResolvedValue(undefined)
  })

  it('確認を開き、キャンセル時は skipStamp を呼ばない', async () => {
    const wrapper = await mountModal()

    await wrapper.get('[data-testid="circulation-skip-self"]').trigger('click')

    expect(wrapper.find('[data-testid="circulation-skip-confirm"]').exists()).toBe(true)
    expect(mockSkipStamp).not.toHaveBeenCalled()
    await wrapper.get('[data-testid="circulation-skip-cancel"]').trigger('click')
    expect(wrapper.find('[data-testid="circulation-skip-confirm"]').exists()).toBe(false)
    expect(mockSkipStamp).not.toHaveBeenCalled()
  })

  it('再表示または別の回覧への切替時は、前のスキップ確認を残さない', async () => {
    const wrapper = await mountModal()
    await wrapper.get('[data-testid="circulation-skip-self"]').trigger('click')
    expect(wrapper.find('[data-testid="circulation-skip-confirm"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="circulation-skip-self"]').exists()).toBe(false)

    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(wrapper.find('[data-testid="circulation-skip-confirm"]').exists()).toBe(false)

    await wrapper.get('[data-testid="circulation-skip-self"]').trigger('click')
    await wrapper.setProps({ item: { ...item, id: '101' } })
    await flushPromises()
    expect(wrapper.find('[data-testid="circulation-skip-confirm"]').exists()).toBe(false)
  })

  it('本人の skipStamp を一度だけ送り、成功時に既存リスト更新イベントを出す', async () => {
    let resolve!: () => void
    mockSkipStamp.mockReturnValueOnce(new Promise<void>((done) => { resolve = done }))
    const wrapper = await mountModal()

    await wrapper.get('[data-testid="circulation-skip-self"]').trigger('click')
    const submit = wrapper.get('[data-testid="circulation-skip-confirm"]')
    await submit.trigger('click')
    await submit.trigger('click')
    expect(mockSkipStamp).toHaveBeenCalledTimes(1)
    expect(mockSkipStamp).toHaveBeenCalledWith(100)

    resolve()
    await nextTick()
    await nextTick()
    expect(wrapper.emitted('confirmed')).toHaveLength(1)
    expect(wrapper.emitted('update:visible')?.at(-1)).toEqual([false])
  })
})
