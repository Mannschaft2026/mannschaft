// @vitest-environment happy-dom
/**
 * CMP-261227-0758: 回覧詳細モーダルでの添付の追加・削除。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationDetailModal from './CirculationDetailModal.vue'
import ja from '~/locales/ja/circulation.json'
import en from '~/locales/en/circulation.json'
import zh from '~/locales/zh/circulation.json'
import ko from '~/locales/ko/circulation.json'
import es from '~/locales/es/circulation.json'
import de from '~/locales/de/circulation.json'

const m = vi.hoisted(() => ({
  detail: vi.fn(),
  attachments: vi.fn(),
  del: vi.fn(),
  presign: vi.fn(),
  register: vi.fn(),
  put: vi.fn(),
}))

vi.mock('ofetch', async (importOriginal) => ({
  ...(await importOriginal<typeof import('ofetch')>()),
  ofetch: Object.assign((...args: unknown[]) => m.put(...args), {
    create: (await importOriginal<typeof import('ofetch')>()).ofetch.create,
  }),
}))
mockNuxtImport('useCirculationApi', () => () => ({
  getScopedCirculation: m.detail,
  getRecipients: vi.fn().mockResolvedValue({ data: [] }),
  getComments: vi.fn().mockResolvedValue({ data: [] }),
  getAttachments: m.attachments,
  deleteAttachment: m.del,
  presignAttachmentUpload: m.presign,
  createAttachment: m.register,
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  getMembers: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useSealApi', () => () => ({ getSeals: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useNotification', () => () => ({ showError: vi.fn(), showSuccess: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({ getMembers: vi.fn().mockResolvedValue({ data: [] }) }),
}))

const Dialog = defineComponent({
  props: { visible: Boolean },
  template: '<div v-if="visible"><slot /></div>',
})
const Button = defineComponent({
  props: { label: String, loading: Boolean, disabled: Boolean },
  emits: ['click'],
  template:
    '<button type="button" :disabled="loading || disabled" @click="$emit(\'click\')">{{ label }}</button>',
})

const doc = (status: string, createdBy: number, id = 55) => ({
  data: { id, title: `回覧${id}`, status, createdBy, createdAt: '2026-12-01T00:00:00' },
})
const attachment = (id: number, name: string) => ({
  id,
  documentId: 55,
  fileKey: `c/${name}`,
  originalFilename: name,
  fileSize: 10,
  mimeType: 'application/pdf',
  createdAt: '2026-12-01T00:00:00',
})
const apiError = (status: number, code: string) =>
  Object.assign(new Error('x'), { statusCode: status, data: { error: { code } } })

let wrapper: VueWrapper | undefined
async function open(canManage = false) {
  wrapper = mount(CirculationDetailModal, {
    props: {
      documentId: 55,
      scopeType: 'team',
      scopeId: '5',
      scopeSlug: 'team-a',
      visible: true,
      canManage,
    },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'ja', messages: { ja, en, zh, ko, es, de } })],
      stubs: { Dialog, Button, LoadingBounce: true, Textarea: true, GuardedLink: true },
    },
  })
  await flushPromises()
  return wrapper
}
const tid = (w: VueWrapper, id: string) => w.find(`[data-testid="${id}"]`)
async function choose(w: VueWrapper, name: string) {
  const input = w.get('[data-testid="circulation-attachment-input"]')
  Object.defineProperty(input.element, 'files', {
    value: [new File(['abc'], name, { type: 'application/pdf' })],
    configurable: true,
  })
  await input.trigger('change')
  await flushPromises()
}

beforeEach(() => {
  vi.resetAllMocks()
  m.detail.mockResolvedValue(doc('DRAFT', 9))
  m.attachments.mockResolvedValue({ data: [attachment(1, '旧.pdf')] })
  m.presign.mockResolvedValue({ data: { uploadUrl: 'https://storage.invalid/u', fileKey: 'tmp/c/新.pdf' } })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('AC-14: 追加・削除を出す相手', () => {
  it.each([
    ['下書きの作成者', 'DRAFT', 9, false, true],
    ['下書きの管理者', 'DRAFT', 1, true, true],
    ['下書きの他人', 'DRAFT', 1, false, false],
    ['回覧中の作成者', 'ACTIVE', 9, true, false],
  ] as const)('%s', async (_label, status, createdBy, canManage, shown) => {
    m.detail.mockResolvedValue(doc(status, createdBy))
    const w = await open(canManage)
    expect(tid(w, 'circulation-attachment-input').exists()).toBe(shown)
    expect(tid(w, 'attachment-delete-1').exists()).toBe(shown)
  })

  it('添付0件でも下書きの作成者には追加欄を出し、選ぶと送って一覧に反映する', async () => {
    m.attachments.mockResolvedValueOnce({ data: [] })
    m.attachments.mockResolvedValue({ data: [attachment(2, '新.pdf')] })
    const w = await open()
    await choose(w, '新.pdf')
    expect(m.register).toHaveBeenCalledExactlyOnceWith(55, {
      fileKey: 'tmp/c/新.pdf',
      originalFilename: '新.pdf',
      fileSize: 3,
      mimeType: 'application/pdf',
    })
    expect(tid(w, 'attachment-download-2').exists()).toBe(true)
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(0)
  })

  it('失敗は残して再試行できる', async () => {
    m.put.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    expect(w.text()).toContain('保存先への送信に失敗しました')
    await tid(w, 'attachment-upload-retry').trigger('click')
    await flushPromises()
    expect(m.presign).toHaveBeenCalledTimes(2)
    expect(m.register).toHaveBeenCalledOnce()
  })

  it('削除は確認してから', async () => {
    const w = await open()
    await tid(w, 'attachment-delete-1').trigger('click')
    expect(m.del).not.toHaveBeenCalled()
    expect(tid(w, 'attachment-delete-confirm').text()).toContain('旧.pdf')
    m.attachments.mockResolvedValue({ data: [] })
    await tid(w, 'attachment-delete-accept').trigger('click')
    await flushPromises()
    expect(m.del).toHaveBeenCalledExactlyOnceWith(55, 1)
    expect(tid(w, 'attachment-download-1').exists()).toBe(false)
  })

  it('別の回覧に切り替えた後の応答は混ぜず、続きも送らない', async () => {
    let release!: (value: { data: { uploadUrl: string; fileKey: string } }) => void
    m.presign.mockReturnValueOnce(new Promise((resolve) => (release = resolve)))
    const w = await open()
    await choose(w, '新.pdf')
    m.detail.mockResolvedValue(doc('DRAFT', 9, 56))
    m.attachments.mockResolvedValue({ data: [] })
    await w.setProps({ documentId: 56 })
    await flushPromises()
    release({ data: { uploadUrl: 'https://storage.invalid/u', fileKey: 'tmp/c/新.pdf' } })
    await flushPromises()
    expect(m.put).not.toHaveBeenCalled()
    expect(m.register).not.toHaveBeenCalled()
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(0)
  })
})

describe('AC-15: 状態違いの 409', () => {
  it.each(['追加', '削除'])('%s が拒否されたら取り直して表示を合わせる', async (operation) => {
    const w = await open()
    m.detail.mockResolvedValue(doc('ACTIVE', 9))
    if (operation === '追加') {
      m.presign.mockRejectedValue(apiError(409, 'CIRCULATION_005'))
      await choose(w, '新.pdf')
    } else {
      m.del.mockRejectedValue(apiError(409, 'CIRCULATION_020'))
      await tid(w, 'attachment-delete-1').trigger('click')
      await tid(w, 'attachment-delete-accept').trigger('click')
      await flushPromises()
    }
    expect(m.detail).toHaveBeenCalledTimes(2)
    expect(w.text()).toContain('回覧中')
    expect(tid(w, 'circulation-attachment-input').exists()).toBe(false)
    expect(tid(w, 'attachment-delete-1').exists()).toBe(false)
    expect(tid(w, 'attachment-notice').text()).toContain('状態が変わった')
    expect(w.emitted('stamped')).toHaveLength(1)
  })
})
