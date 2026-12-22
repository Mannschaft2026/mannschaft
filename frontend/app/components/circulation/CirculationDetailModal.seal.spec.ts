// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationDetailModal from './CirculationDetailModal.vue'
import ja from '~/locales/ja/circulation.json'

/**
 * 先行リリース A4-5 T9（CMP-261201-2347）: 回覧の詳細モーダルの押印。
 *
 * AC-3k 閉鎖中も印鑑一覧を取り、選んだ印鑑で押印できる。0 件なら /settings/seals への誘導。
 *       一覧の取得に失敗したら押印は不可、スキップは可
 * AC-3j 押印成功後にコメントの保存が失敗しても押印済みの表示を保ち、再押印しない（コメントの失敗は黙らずに知らせる）
 * P2-6  詳細モーダルは選択した印鑑で押印する
 */
const mocks = vi.hoisted(() => ({
  detail: vi.fn(), recipients: vi.fn(), getSeals: vi.fn(), stamp: vi.fn(), comment: vi.fn(),
  error: vi.fn(), success: vi.fn(),
}))
mockNuxtImport('useCirculationApi', () => () => ({
  getScopedCirculation: mocks.detail, getRecipients: mocks.recipients,
  getComments: vi.fn().mockResolvedValue({ data: [] }), getAttachments: vi.fn().mockResolvedValue({ data: [] }),
  createComment: mocks.comment, stampDocument: mocks.stamp, skipStamp: vi.fn(), adminSkipRecipient: vi.fn(),
}))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: vi.fn() }))
mockNuxtImport('useSealApi', () => () => ({ getSeals: mocks.getSeals }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.error, showSuccess: mocks.success }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
vi.mock('~/composables/team/useTeamMembers', () => ({ useTeamMembers: () => ({ getMembers: vi.fn().mockResolvedValue({ data: [] }), loading: ref(false) }) }))

const Dialog = defineComponent({ template: '<div><slot /></div>' })
const Button = defineComponent({ inheritAttrs: false, props: ['label', 'disabled'], emits: ['click'], template: '<button v-bind="$attrs" :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' })
const Textarea = defineComponent({ props: ['modelValue'], emits: ['update:modelValue'], template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' })
const GuardedLink = defineComponent({ inheritAttrs: false, props: ['to'], template: '<a v-bind="$attrs" :href="to"><slot /></a>' })

const SEAL_A = { sealId: 21, userId: 9, variant: 'LAST_NAME', displayText: '山田', svgData: '<svg/>', sealHash: 'h', generationVersion: 1, createdAt: '', updatedAt: '' }
const SEAL_B = { ...SEAL_A, sealId: 22, variant: 'FULL_NAME', displayText: '山田太郎' }

async function setup() {
  mocks.detail.mockResolvedValue({ data: { status: 'ACTIVE', title: 'Test', createdAt: '2026-01-01' } })
  mocks.recipients.mockResolvedValue({ data: [{ id: 1, userId: 9, status: 'PENDING' }] })
  const w = mount(CirculationDetailModal, {
    props: { documentId: 55, scopeType: 'team', scopeId: '5', scopeSlug: 'team', visible: true, canManage: false },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'ja', messages: { ja, en: {}, zh: {}, ko: {}, es: {}, de: {} } })],
      stubs: { Dialog, Button, Textarea, GuardedLink, LoadingBounce: true },
    },
  })
  await flushPromises()
  return w
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.stamp.mockResolvedValue(undefined)
  mocks.comment.mockResolvedValue(undefined)
})

describe('回覧詳細の押印と印鑑（A4-5 T9）', () => {
  it('P2-6 選択した印鑑で押印する', async () => {
    mocks.getSeals.mockResolvedValue([SEAL_A, SEAL_B])
    const w = await setup()
    await w.get('[data-testid="stamp-open"]').trigger('click')
    await w.get('[data-testid="stamp-seal-22"]').trigger('click')
    await w.get('[data-testid="stamp-submit"]').trigger('click')
    await flushPromises()

    expect(mocks.stamp).toHaveBeenCalledTimes(1)
    expect(mocks.stamp).toHaveBeenCalledWith(55, expect.objectContaining({ sealId: 22 }))
  })

  it('AC-3k-1 印鑑 0 件なら警告と /settings/seals への誘導を出し、押印は不可', async () => {
    mocks.getSeals.mockResolvedValue([])
    const w = await setup()
    await w.get('[data-testid="stamp-open"]').trigger('click')

    expect(w.find('[data-testid="stamp-no-seal"]').exists()).toBe(true)
    expect(w.find('a[href="/settings/seals"]').exists()).toBe(true)
    expect(w.get('[data-testid="stamp-submit"]').attributes('disabled')).toBeDefined()
  })

  it('AC-3k-2 一覧の取得に失敗したら、印鑑なしと区別して失敗を出し、押印は不可・スキップは可', async () => {
    mocks.getSeals.mockRejectedValue(new Error('500'))
    const w = await setup()
    await w.get('[data-testid="stamp-open"]').trigger('click')

    expect(w.find('[data-testid="stamp-seal-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="stamp-no-seal"]').exists()).toBe(false)
    expect(w.get('[data-testid="stamp-submit"]').attributes('disabled')).toBeDefined()
    expect(w.get('[data-testid="skip-self"]').attributes('disabled')).toBeUndefined()
  })

  it('AC-3j 押印後のコメント保存が失敗しても押印済みとして扱い、再押印せず、コメントの失敗だけを知らせる', async () => {
    mocks.getSeals.mockResolvedValue([SEAL_A])
    mocks.comment.mockRejectedValue(new Error('500'))
    const w = await setup()
    await w.get('[data-testid="stamp-open"]').trigger('click')
    await w.get('textarea').setValue('確認しました')
    mocks.recipients.mockResolvedValue({ data: [{ id: 1, userId: 9, status: 'STAMPED' }] })
    await w.get('[data-testid="stamp-submit"]').trigger('click')
    await flushPromises()

    expect(mocks.stamp).toHaveBeenCalledTimes(1)
    expect(mocks.comment).toHaveBeenCalledTimes(1)
    expect(mocks.success).toHaveBeenCalledWith('押印しました')
    expect(mocks.error).toHaveBeenCalledTimes(1)
    expect(mocks.error).toHaveBeenCalledWith('押印は完了しましたが、コメントを保存できませんでした')
    expect(w.emitted('stamped')).toHaveLength(1)
    expect(w.find('[data-testid="stamp-open"]').exists()).toBe(false)
  })

  it('押印の応答待ちに別の回覧へ切り替えても、元の回覧へは押印開始時のコメントだけを投稿し、新しい回覧の入力を消さない', async () => {
    mocks.getSeals.mockResolvedValue([SEAL_A])
    let resolveStamp: () => void = () => {}
    mocks.stamp.mockImplementation(() => new Promise<void>((resolve) => { resolveStamp = resolve }))
    const w = await setup()
    await w.get('[data-testid="stamp-open"]').trigger('click')
    await w.get('textarea').setValue('元の回覧への一言')
    await w.get('[data-testid="stamp-submit"]').trigger('click')
    await flushPromises()

    // 押印の応答待ちの間に、同じモーダルで別の回覧（66）を開いてコメントを入力する
    await w.setProps({ documentId: 66 })
    await flushPromises()
    await w.get('[data-testid="stamp-open"]').trigger('click')
    await w.get('textarea').setValue('新しい回覧への入力')
    mocks.detail.mockClear()
    mocks.recipients.mockClear()

    resolveStamp()
    await flushPromises()

    expect(mocks.comment).toHaveBeenCalledTimes(1)
    expect(mocks.comment).toHaveBeenCalledWith(55, '元の回覧への一言')
    expect((w.get('textarea').element as HTMLTextAreaElement).value).toBe('新しい回覧への入力')
    expect(w.find('[data-testid="stamp-submit"]').exists()).toBe(true)
    // 元の回覧の再取得結果で新しい回覧の表示を上書きしない
    expect(mocks.detail).not.toHaveBeenCalledWith('team', '5', 66)
  })
})
