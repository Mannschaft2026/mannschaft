// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationDetailModal from './CirculationDetailModal.vue'
import ja from '~/locales/ja/circulation.json'

const mocks = vi.hoisted(() => ({ detail: vi.fn(), recipients: vi.fn(), self: vi.fn(), admin: vi.fn(), error: vi.fn(), orgMembers: vi.fn() }))
mockNuxtImport('useCirculationApi', () => () => ({ getScopedCirculation: mocks.detail, getRecipients: mocks.recipients, getComments: vi.fn().mockResolvedValue({ data: [] }), getAttachments: vi.fn().mockResolvedValue({ data: [] }), createComment: vi.fn(), stampDocument: vi.fn(), skipStamp: mocks.self, adminSkipRecipient: mocks.admin }))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: mocks.orgMembers }))
mockNuxtImport('useSealApi', () => () => ({ getSeals: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.error, showSuccess: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
vi.mock('~/composables/team/useTeamMembers', () => ({ useTeamMembers: () => ({ getMembers: vi.fn().mockResolvedValue({ data: [] }), loading: ref(false) }) }))
const Dialog = defineComponent({ template: '<div><slot /></div>' })
const Button = defineComponent({ props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' })
const Textarea = defineComponent({ props: ['modelValue'], emits: ['update:modelValue'], template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' })
async function setup(canManage = false, status = 'ACTIVE') {
  mocks.detail.mockResolvedValue({ data: { status, title: 'Test', createdAt: '2026-01-01' } })
  mocks.recipients.mockResolvedValue({ data: [{ id: 1, userId: 9, status: 'PENDING' }, { id: 2, userId: 10, status: 'PENDING' }] })
  const w = mount(CirculationDetailModal, { props: { documentId: 55, scopeType: 'team', scopeId: '5', scopeSlug: 'team', visible: true, canManage }, global: { plugins: [createI18n({ legacy: false, locale: 'ja', messages: { ja, en: {}, zh: {}, ko: {}, es: {}, de: {} } })], stubs: { Dialog, Button, Textarea, LoadingBounce: true } } })
  await flushPromises()
  return w
}
beforeEach(() => { vi.clearAllMocks(); mocks.self.mockResolvedValue(undefined); mocks.admin.mockResolvedValue(undefined) })
describe('回覧スキップ', () => {
  it('本人のみ確認後にスキップし詳細と一覧を更新する', async () => {
    const w = await setup()
    await w.get('[data-testid="skip-self"]').trigger('click')
    expect(mocks.self).not.toHaveBeenCalled()
    await w.get('[data-testid="skip-confirm"]').trigger('click')
    await flushPromises()
    expect(mocks.self).toHaveBeenCalledWith(55)
    expect(mocks.detail).toHaveBeenCalledTimes(2)
    expect(w.emitted('stamped')).toHaveLength(1)
    expect(w.find('[data-testid="skip-recipient-10"]').exists()).toBe(false)
  })
  it('管理者は他の受信者に理由を指定し、失敗時は入力を保持する', async () => {
    const w = await setup(true)
    await w.get('[data-testid="skip-recipient-10"]').trigger('click')
    expect(w.get('[data-testid="skip-confirm"]').attributes('disabled')).toBeDefined()
    await w.get('[data-testid="skip-reason"]').setValue(' 理由 ')
    mocks.admin.mockRejectedValueOnce(new Error())
    await w.get('[data-testid="skip-confirm"]').trigger('click')
    await flushPromises()
    expect(mocks.admin).toHaveBeenCalledWith(55, 10, '理由')
    expect((w.get('[data-testid="skip-reason"]').element as HTMLTextAreaElement).value).toBe(' 理由 ')
    expect(mocks.error).toHaveBeenCalled()
  })
  it('理由の長さを検証し、送信中は重複送信せず成功後に更新する', async () => {
    const w = await setup(true)
    await w.get('[data-testid="skip-recipient-10"]').trigger('click')
    const reason = w.get('[data-testid="skip-reason"]')
    await reason.setValue(' '.repeat(3))
    expect(w.get('[data-testid="skip-confirm"]').attributes('disabled')).toBeDefined()
    await reason.setValue('a'.repeat(256))
    expect(w.get('[data-testid="skip-confirm"]').attributes('disabled')).toBeDefined()
    await reason.setValue('a'.repeat(255))
    let resolve!: () => void
    mocks.admin.mockReturnValueOnce(new Promise<void>(r => { resolve = r }))
    await w.get('[data-testid="skip-confirm"]').trigger('click')
    expect(w.get('[data-testid="skip-confirm"]').attributes('disabled')).toBeDefined()
    await w.get('[data-testid="skip-confirm"]').trigger('click')
    expect(mocks.admin).toHaveBeenCalledTimes(1)
    resolve()
    await flushPromises()
    expect(mocks.admin).toHaveBeenCalledWith(55, 10, 'a'.repeat(255))
    expect(mocks.detail).toHaveBeenCalledTimes(2)
    expect(w.emitted('stamped')).toHaveLength(1)
  })
  it('送信中に別文書へ移った場合は新しい詳細を再取得せず一覧は更新する', async () => {
    const w = await setup()
    let resolve!: () => void
    mocks.self.mockReturnValueOnce(new Promise<void>(r => { resolve = r }))
    await w.get('[data-testid="skip-self"]').trigger('click')
    await w.get('[data-testid="skip-confirm"]').trigger('click')
    await w.setProps({ documentId: 99 })
    await flushPromises()
    expect(mocks.detail).toHaveBeenCalledTimes(2)
    resolve()
    await flushPromises()
    expect(mocks.detail).toHaveBeenCalledTimes(2)
    expect(w.emitted('stamped')).toHaveLength(1)
    expect(w.find('[data-testid="skip-confirm"]').exists()).toBe(false)
  })
  it('成功後の再取得失敗をスキップ失敗として表示しない', async () => {
    const w = await setup()
    mocks.detail.mockRejectedValueOnce(new Error('reload'))
    await w.get('[data-testid="skip-self"]').trigger('click')
    await w.get('[data-testid="skip-confirm"]').trigger('click')
    await flushPromises()
    expect(mocks.error).not.toHaveBeenCalled()
    expect(w.emitted('stamped')).toHaveLength(1)
  })
  it('組織スコープで詳細とメンバーを取得する', async () => {
    mocks.orgMembers.mockResolvedValue({ data: [{ userId: 10, displayName: '組織の会員' }] })
    const w = await setup(true)
    await w.setProps({ scopeType: 'organization', scopeId: '7', scopeSlug: 'org-a' })
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    expect(mocks.detail).toHaveBeenLastCalledWith('organization', '7', 55)
    expect(mocks.orgMembers).toHaveBeenCalledWith('org-a', { size: 200 })
    expect(w.text()).toContain('組織の会員')
  })
  it('回覧中以外には表示しない', async () => {
    const w = await setup(true, 'COMPLETED')
    expect(w.find('[data-testid="skip-self"]').exists()).toBe(false)
    expect(w.find('[data-testid="skip-recipient-10"]').exists()).toBe(false)
  })
})
