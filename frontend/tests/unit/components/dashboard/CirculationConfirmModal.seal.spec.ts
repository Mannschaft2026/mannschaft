import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent } from 'vue'

/**
 * 先行リリース A4-5 T9（CMP-261201-2347）: 要対応の回覧板確認モーダルの印鑑。
 *
 * AC-3k 閉鎖中も印鑑一覧を取り押印できる。0 件なら警告と /settings/seals（単数形の誤リンクを直す）への誘導。
 *       一覧の取得に失敗したら押印は不可、スキップは可
 * P2-6  確認モーダルは先頭の印鑑で押印する（選択 UI は足さない）
 */
const loadMocks = vi.hoisted(() => ({
  getScopedCirculation: vi.fn().mockResolvedValue({ data: { id: 100, title: '回覧テスト', body: '本文', status: 'ACTIVE' } }),
  getAttachments: vi.fn().mockResolvedValue({ data: [] }),
  getRecipients: vi.fn().mockResolvedValue({ data: [{ id: 1, userId: 42, status: 'PENDING' }] }),
}))

const mockGetSeals = vi.fn()
vi.mock('~/composables/useSealApi', () => ({
  useSealApi: () => ({ getSeals: mockGetSeals }),
}))

const mockStamp = vi.fn()
vi.mock('~/composables/useCirculationApi', () => ({
  useCirculationApi: () => ({ ...loadMocks, skipStamp: vi.fn(), stampDocument: mockStamp }),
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
/** 遷移先を href に写すだけの GuardedLink（出し分けは useRouteAvailability の単体で確かめる）。 */
const GuardedLink = defineComponent({
  inheritAttrs: false,
  props: ['to'],
  template: '<a v-bind="$attrs" :href="to"><slot /></a>',
})

const SEAL_A = { sealId: 11, userId: 42, variant: 'LAST_NAME', displayText: '山田', svgData: '<svg/>', sealHash: 'h', generationVersion: 1, createdAt: '', updatedAt: '' }
const SEAL_B = { ...SEAL_A, sealId: 12, variant: 'FULL_NAME', displayText: '山田太郎' }

async function mountModal() {
  const wrapper = await mountSuspended(CirculationConfirmModal, {
    props: { visible: true, item, scopeType: 'TEAM' as const, scopeId: '1' },
    global: { stubs: { Dialog, Button, GuardedLink, NuxtLink: GuardedLink } },
  })
  await flushPromises()
  return wrapper
}

describe('CirculationConfirmModal の印鑑（A4-5 T9）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mockStamp.mockResolvedValue(undefined)
  })

  it('AC-3k-1 印鑑 0 件なら警告と /settings/seals への誘導を出し、単数形の誤リンクは出さない', async () => {
    mockGetSeals.mockResolvedValue([])
    const wrapper = await mountModal()

    expect(wrapper.find('[data-testid="circulation-no-seal"]').exists()).toBe(true)
    expect(wrapper.find('a[href="/settings/seals"]').exists()).toBe(true)
    expect(wrapper.find('a[href="/settings/seal"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="circulation-confirm-submit"]').exists()).toBe(false)
  })

  it('AC-3k-2 一覧の取得に失敗したら、印鑑なしと区別して失敗を出し、押印は不可・スキップは可', async () => {
    mockGetSeals.mockRejectedValue(new Error('500'))
    const wrapper = await mountModal()

    expect(wrapper.find('[data-testid="circulation-seal-load-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="circulation-no-seal"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="circulation-confirm-submit"]').exists()).toBe(false)
    const skip = wrapper.get('[data-testid="circulation-skip-self"]')
    expect(skip.attributes('disabled')).toBeUndefined()
  })

  it('P2-6 確認モーダルは先頭の印鑑で押印し、印鑑の選択 UI は出さない', async () => {
    mockGetSeals.mockResolvedValue([SEAL_A, SEAL_B])
    const wrapper = await mountModal()

    expect(wrapper.find('[data-testid="circulation-seal-option"]').exists()).toBe(false)
    await wrapper.get('[data-testid="circulation-confirm-submit"]').trigger('click')
    await flushPromises()

    expect(mockStamp).toHaveBeenCalledTimes(1)
    expect(mockStamp).toHaveBeenCalledWith(100, expect.objectContaining({ sealId: 11 }))
  })
})
