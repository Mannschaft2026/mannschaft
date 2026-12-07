// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationDetailModal from './CirculationDetailModal.vue'
import ja from '~/locales/ja/circulation.json'

// CMP-261207-0130: 押印・スキップは ACTIVE のみ、コメント入力は DRAFT / ACTIVE のみ（BE の可否条件と一致させる）。
const mocks = vi.hoisted(() => ({ detail: vi.fn(), recipients: vi.fn(), comments: vi.fn() }))
mockNuxtImport('useCirculationApi', () => () => ({ getScopedCirculation: mocks.detail, getRecipients: mocks.recipients, getComments: mocks.comments, getAttachments: vi.fn().mockResolvedValue({ data: [] }), createComment: vi.fn(), stampDocument: vi.fn(), skipStamp: vi.fn(), adminSkipRecipient: vi.fn() }))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: vi.fn() }))
mockNuxtImport('useSealApi', () => () => ({ getSeals: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useNotification', () => () => ({ showError: vi.fn(), showSuccess: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
vi.mock('~/composables/team/useTeamMembers', () => ({ useTeamMembers: () => ({ getMembers: vi.fn().mockResolvedValue({ data: [] }), loading: ref(false) }) }))
const Dialog = defineComponent({ template: '<div><slot /></div>' })
const Button = defineComponent({ props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' })
const Textarea = defineComponent({ props: ['modelValue'], emits: ['update:modelValue'], template: '<textarea :value="modelValue" />' })

async function setup(status: string) {
  mocks.detail.mockResolvedValue({ data: { status, title: 'Test', createdAt: '2026-01-01' } })
  mocks.recipients.mockResolvedValue({ data: [{ id: 1, userId: 9, status: 'PENDING' }, { id: 2, userId: 10, status: 'PENDING' }] })
  mocks.comments.mockResolvedValue({ data: [{ id: 1, userId: 10, body: '既存コメント', createdAt: '2026-01-01' }] })
  const w = mount(CirculationDetailModal, { props: { documentId: 55, scopeType: 'team', scopeId: '5', scopeSlug: 'team', visible: true, canManage: true }, global: { plugins: [createI18n({ legacy: false, locale: 'ja', messages: { ja, en: {}, zh: {}, ko: {}, es: {}, de: {} } })], stubs: { Dialog, Button, Textarea, LoadingBounce: true } } })
  await flushPromises()
  return w
}
const stamp = '[data-testid="stamp-open"]'
const commentInput = '[data-testid="comment-input"]'

beforeEach(() => vi.clearAllMocks())

describe('回覧詳細モーダルの状態別操作表示', () => {
  for (const status of ['CANCELLED', 'COMPLETED']) {
    it(`${status} では押印・スキップ・コメント入力を出さず、既存コメントは残す`, async () => {
      const w = await setup(status)
      expect(w.find(stamp).exists()).toBe(false)
      expect(w.find('[data-testid="skip-self"]').exists()).toBe(false)
      expect(w.find('[data-testid="skip-recipient-10"]').exists()).toBe(false)
      expect(w.find(commentInput).exists()).toBe(false)
      expect(w.text()).toContain('既存コメント')
    })
  }
  it('ACTIVE では押印・スキップ・コメント入力が出る', async () => {
    const w = await setup('ACTIVE')
    expect(w.find(stamp).exists()).toBe(true)
    expect(w.find('[data-testid="skip-self"]').exists()).toBe(true)
    expect(w.find('[data-testid="skip-recipient-10"]').exists()).toBe(true)
    expect(w.find(commentInput).exists()).toBe(true)
  })
  it('DRAFT ではコメント入力のみ出て、押印・スキップは出ない（BE: 押印は ACTIVE、コメントは DRAFT/ACTIVE）', async () => {
    const w = await setup('DRAFT')
    expect(w.find(stamp).exists()).toBe(false)
    expect(w.find('[data-testid="skip-self"]').exists()).toBe(false)
    expect(w.find(commentInput).exists()).toBe(true)
  })
})
