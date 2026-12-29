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
  warn: vi.fn(),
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
mockNuxtImport('useNotification', () => () => ({
  showError: vi.fn(),
  showSuccess: vi.fn(),
  showWarn: m.warn,
}))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({ getMembers: vi.fn().mockResolvedValue({ data: [] }) }),
}))

const Dialog = defineComponent({
  props: { visible: Boolean },
  template: 
    '<div v-if="visible"><div data-testid="dialog-content"><slot /></div><div v-if="$slots.footer" data-testid="dialog-footer"><slot name="footer" /></div></div>',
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
const attachment = (id: number, name: string, fileSize = 10) => ({
  id,
  documentId: 55,
  // 確定キーは、一時キーから tmp/ を除いたものに試行ごとの UUID が付く。
  fileKey: `c/${name}/attempt-${id}`,
  originalFilename: name,
  fileSize,
  mimeType: 'application/pdf',
  createdAt: '2026-12-01T00:00:00',
})
const apiError = (status: number, code: string) =>
  Object.assign(new Error('x'), { statusCode: status, data: { error: { code } } })

let wrapper: VueWrapper | undefined
async function open(canManage = false, scopeType: 'team' | 'organization' = 'team') {
  wrapper = mount(CirculationDetailModal, {
    attachTo: document.body,
    props: {
      documentId: 55,
      scopeType,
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
function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}
type AttachmentList = { data: ReturnType<typeof attachment>[] }
const disabled = (w: VueWrapper, id: string) =>
  (tid(w, id).element as HTMLButtonElement).disabled

async function choose(w: VueWrapper, name: string, size?: number) {
  const input = w.get('[data-testid="circulation-attachment-input"]')
  const file = new File(['abc'], name, { type: 'application/pdf' })
  if (size !== undefined) Object.defineProperty(file, 'size', { value: size })
  Object.defineProperty(input.element, 'files', {
    value: [file],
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
    ['完了の作成者', 'COMPLETED', 9, true, false],
    ['取消の作成者', 'CANCELLED', 9, true, false],
  ].flatMap(row => [['チーム', 'team', ...row], ['組織', 'organization', ...row]]) as Array<
    [string, 'team' | 'organization', string, string, number, boolean, boolean]
  >)('%s（%s）: %s', async (_scope, scopeType, _label, status, createdBy, canManage, shown) => {
    m.detail.mockResolvedValue(doc(status, createdBy))
    const w = await open(canManage, scopeType)
    expect(m.detail).toHaveBeenCalledWith(scopeType, '5', 55)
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

describe('AC-14: 登録済みの分を足した事前検査', () => {
  const MB = 1024 * 1024
  it('登録済み10件なら11件目を足さず、9件なら10件目は通る', async () => {
    const existing = Array.from({ length: 10 }, (_, i) => attachment(i + 1, `${i}.pdf`))
    m.attachments.mockResolvedValue({ data: existing })
    let w = await open()
    await choose(w, '新.pdf')
    expect(w.text()).toContain('新.pdf：添付は10件までです')
    expect(m.presign).not.toHaveBeenCalled()
    w.unmount()
    m.attachments.mockResolvedValue({ data: existing.slice(0, 9) })
    w = await open()
    await choose(w, '新.pdf')
    expect(m.register).toHaveBeenCalledOnce()
  })

  it('登録済みと合わせて50MBちょうどは通り、1バイト超えると足さない', async () => {
    m.attachments.mockResolvedValue({
      data: [attachment(1, 'a.pdf', 20 * MB), attachment(2, 'b.pdf', 20 * MB)],
    })
    const w = await open()
    await choose(w, '新.pdf', 10 * MB + 1)
    expect(w.text()).toContain('新.pdf：合計の上限（50MB）を超えます')
    expect(m.presign).not.toHaveBeenCalled()
    await choose(w, '新.pdf', 10 * MB)
    expect(m.presign).toHaveBeenCalledOnce()
  })

  it('登録済みと同じ名前は足さない', async () => {
    const w = await open()
    await choose(w, '旧.pdf')
    expect(w.text()).toContain('旧.pdf：同じ名前のファイルがあります')
    expect(m.presign).not.toHaveBeenCalled()
  })
})

describe('AC-14: 同じ回覧の一覧の取り直し', () => {
  it('古い取得の結果が後から届いても、最新の一覧を上書きしない', async () => {
    const w = await open()
    // 操作は取り直しが終わるまで止まるので、取得を直接2回重ねて順序の逆転を作る。
    const { loadAttachments } = w.vm as unknown as {
      loadAttachments: (id: number) => Promise<void>
    }
    const older = deferred<AttachmentList>()
    const failed = deferred<AttachmentList>()
    m.attachments
      .mockReturnValueOnce(older.promise)
      .mockReturnValueOnce(failed.promise)
      .mockResolvedValueOnce({ data: [attachment(3, '最新.pdf')] })
    const loads = [loadAttachments(55), loadAttachments(55), loadAttachments(55)]
    await flushPromises()
    older.resolve({ data: [attachment(1, '旧.pdf')] })
    failed.reject(new Error('network'))
    await Promise.all(loads)
    await flushPromises()
    expect(tid(w, 'attachment-download-3').exists()).toBe(true)
    expect(tid(w, 'attachment-download-1').exists()).toBe(false)
    expect(tid(w, 'attachments-load-error').exists()).toBe(false)
  })

  it('追加の後の取り直しが終わるまで、追加も削除も押せない', async () => {
    const w = await open()
    await tid(w, 'attachment-delete-1').trigger('click')
    const reload = deferred<AttachmentList>()
    m.attachments.mockReturnValueOnce(reload.promise)
    await choose(w, '新.pdf')
    expect(m.register).toHaveBeenCalledOnce()
    expect(tid(w, 'circulation-attachment-pick').exists()).toBe(false)
    expect(disabled(w, 'attachment-delete-1')).toBe(true)
    expect(disabled(w, 'attachment-delete-accept')).toBe(true)
    await tid(w, 'attachment-delete-accept').trigger('click')
    expect(m.del).not.toHaveBeenCalled()
    reload.resolve({ data: [attachment(1, '旧.pdf'), attachment(2, '新.pdf')] })
    await flushPromises()
    expect(tid(w, 'circulation-attachment-pick').exists()).toBe(true)
    expect(disabled(w, 'attachment-delete-1')).toBe(false)
  })

  it('削除の後の取り直しが終わるまで、追加も削除も押せない', async () => {
    m.attachments.mockResolvedValueOnce({ data: [attachment(1, '旧.pdf'), attachment(2, '残.pdf')] })
    const w = await open()
    const reload = deferred<AttachmentList>()
    m.attachments.mockReturnValueOnce(reload.promise)
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    await flushPromises()
    expect(m.del).toHaveBeenCalledOnce()
    expect(tid(w, 'circulation-attachment-pick').exists()).toBe(false)
    expect(disabled(w, 'attachment-delete-2')).toBe(true)
    reload.resolve({ data: [attachment(2, '残.pdf')] })
    await flushPromises()
    expect(tid(w, 'circulation-attachment-pick').exists()).toBe(true)
    expect(disabled(w, 'attachment-delete-2')).toBe(false)
  })

  it('取り直しの間は、失敗分の再試行も出さない', async () => {
    m.put.mockRejectedValueOnce(new Error('network'))
    const reload = deferred<AttachmentList>()
    const w = await open()
    m.attachments.mockReturnValueOnce(reload.promise)
    await choose(w, '新.pdf')
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(false)
    reload.resolve({ data: [attachment(1, '旧.pdf')] })
    await flushPromises()
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(true)
  })

  it('登録の応答が失われても、取り直した一覧にあれば送り直しの対象から外す', async () => {
    m.register.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    m.attachments.mockResolvedValue({ data: [attachment(1, '旧.pdf'), attachment(2, '新.pdf')] })
    await choose(w, '新.pdf')
    expect(tid(w, 'attachment-download-2').exists()).toBe(true)
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(false)
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(0)
  })

  it('前の部分だけが似た別のキーは、登録できていたとみなさない', async () => {
    m.register.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    m.attachments.mockResolvedValue({
      data: [{ ...attachment(2, '別.pdf'), fileKey: 'c/新.pdf2/attempt-2' }],
    })
    await choose(w, '新.pdf')
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(true)
  })

  it.each(['成功', '失敗'])('別の回覧に切り替えた後に届いた前の削除の%sは混ざらない', async (outcome) => {
    const pending = deferred<undefined>()
    m.del.mockReturnValueOnce(pending.promise)
    const w = await open()
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    m.detail.mockResolvedValue(doc('DRAFT', 9, 56))
    m.attachments.mockResolvedValue({ data: [attachment(6, '次.pdf')] })
    await w.setProps({ documentId: 56 })
    await flushPromises()
    m.attachments.mockClear()
    m.detail.mockClear()
    // 前の操作は、次の回覧の操作を止めない。次の回覧で操作中のとき、その排他も解かない。
    expect(disabled(w, 'attachment-delete-6')).toBe(false)
    const next = deferred<undefined>()
    m.del.mockReturnValueOnce(next.promise)
    await tid(w, 'attachment-delete-6').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    if (outcome === '成功') pending.resolve(undefined)
    else pending.reject(apiError(409, 'CIRCULATION_020'))
    await flushPromises()
    expect(m.attachments).not.toHaveBeenCalled()
    expect(m.detail).not.toHaveBeenCalled()
    expect(tid(w, 'attachment-notice').exists()).toBe(false)
    expect(tid(w, 'attachment-download-6').exists()).toBe(true)
    expect(disabled(w, 'attachment-delete-accept')).toBe(true)
    next.resolve(undefined)
    await flushPromises()
    expect(m.del).toHaveBeenLastCalledWith(56, 6)
  })
})

describe('AC-14: 失敗したファイルを外す', () => {
  const removeButton = '[data-testid^="circulation-upload-remove-"]'
  const items = (w: VueWrapper) => w.findAll('[data-testid^="circulation-upload-item-"]')
  /** 登録の応答が失われ、取り直した一覧にもまだ無い状態まで進める。 */
  async function openWithUnknown() {
    m.register.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    expect(items(w)).toHaveLength(1)
    m.register.mockClear()
    m.presign.mockClear()
    m.attachments.mockClear()
    m.detail.mockClear()
    return w
  }

  it('登録の結果が不明なら、同じ一時キーで登録し直して消してから外し、一覧を取り直すまで操作を止める', async () => {
    const w = await openWithUnknown()
    // 遅れて登録が確定していた。同じ一時キーの再送には、その添付が返る。
    m.register.mockResolvedValueOnce({ data: attachment(2, '新.pdf') })
    const del = deferred<undefined>()
    m.del.mockReturnValueOnce(del.promise)
    const reload = deferred<AttachmentList>()
    m.attachments.mockReturnValueOnce(reload.promise)
    void w.get(removeButton).trigger('click')
    void w.get(removeButton).trigger('click')
    await flushPromises()
    expect(m.register).toHaveBeenCalledExactlyOnceWith(
      55,
      expect.objectContaining({ fileKey: 'tmp/c/新.pdf' }),
    )
    expect(m.presign).not.toHaveBeenCalled()
    expect(m.del).toHaveBeenCalledExactlyOnceWith(55, 2)
    expect(items(w)).toHaveLength(1)
    const expectLocked = () => {
      expect(tid(w, 'circulation-attachment-pick').exists()).toBe(false)
      expect(tid(w, 'attachment-upload-retry').exists()).toBe(false)
      expect(disabled(w, 'attachment-delete-1')).toBe(true)
    }
    expectLocked()
    del.resolve(undefined)
    await flushPromises()
    expect(m.attachments).toHaveBeenCalledOnce()
    expectLocked()
    reload.resolve({ data: [attachment(1, '旧.pdf')] })
    await flushPromises()
    expect(items(w)).toHaveLength(0)
    expect(tid(w, 'attachment-download-2').exists()).toBe(false)
    expect(tid(w, 'attachment-notice').exists()).toBe(false)
    expect(tid(w, 'circulation-attachment-pick').exists()).toBe(true)
  })

  it('再登録が確定した拒否なら、消すものは無いのでそのまま外す', async () => {
    const w = await openWithUnknown()
    m.register.mockRejectedValueOnce(apiError(404, 'STORAGE_005'))
    await w.get(removeButton).trigger('click')
    await flushPromises()
    expect(m.register).toHaveBeenCalledOnce()
    expect(m.del).not.toHaveBeenCalled()
    expect(items(w)).toHaveLength(0)
  })

  it.each(['決着がつかない', '削除に失敗'])('%sと外さずに理由を示し、もう一度押せば外せる', async (reason) => {
    const w = await openWithUnknown()
    m.register.mockResolvedValue({ data: attachment(2, '新.pdf') })
    if (reason === '削除に失敗') m.del.mockRejectedValueOnce(new Error('network'))
    else m.register.mockRejectedValueOnce(new Error('network'))
    await w.get(removeButton).trigger('click')
    await flushPromises()
    expect(items(w)).toHaveLength(1)
    expect(tid(w, 'attachment-notice').text()).toContain('外せませんでした')
    expect(m.attachments).toHaveBeenCalledOnce()
    await w.get(removeButton).trigger('click')
    await flushPromises()
    expect(m.del).toHaveBeenLastCalledWith(55, 2)
    expect(items(w)).toHaveLength(0)
    expect(tid(w, 'attachment-notice').exists()).toBe(false)
  })

  it('回覧の状態が変わっていたら、取り直して表示を合わせる', async () => {
    const w = await openWithUnknown()
    m.register.mockRejectedValueOnce(apiError(409, 'CIRCULATION_005'))
    m.detail.mockResolvedValue(doc('ACTIVE', 9))
    await w.get(removeButton).trigger('click')
    await flushPromises()
    expect(m.detail).toHaveBeenCalledOnce()
    expect(m.attachments).toHaveBeenCalledOnce()
    expect(tid(w, 'attachment-notice').text()).toContain('状態が変わった')
    expect(tid(w, 'circulation-attachment-input').exists()).toBe(false)
    expect(w.emitted('stamped')).toHaveLength(1)
  })

  it.each(['成功', '失敗'])('別の回覧に切り替えた後に届いた再登録の%sは混ざらない', async (outcome) => {
    const w = await openWithUnknown()
    const pending = deferred<{ data: ReturnType<typeof attachment> }>()
    m.register.mockReturnValueOnce(pending.promise)
    await w.get(removeButton).trigger('click')
    m.detail.mockResolvedValue(doc('DRAFT', 9, 56))
    m.attachments.mockResolvedValue({ data: [attachment(6, '次.pdf')] })
    await w.setProps({ documentId: 56 })
    await flushPromises()
    m.detail.mockClear()
    m.attachments.mockClear()
    if (outcome === '成功') pending.resolve({ data: attachment(2, '新.pdf') })
    else pending.reject(apiError(409, 'CIRCULATION_005'))
    await flushPromises()
    // 前の回覧に登録できていた分は消すが、今の表示には触らない。
    if (outcome === '成功') expect(m.del).toHaveBeenCalledExactlyOnceWith(55, 2)
    else expect(m.del).not.toHaveBeenCalled()
    expect(m.detail).not.toHaveBeenCalled()
    expect(m.attachments).not.toHaveBeenCalled()
    expect(tid(w, 'attachment-notice').exists()).toBe(false)
    expect(tid(w, 'attachment-download-6').exists()).toBe(true)
    expect(disabled(w, 'attachment-delete-6')).toBe(false)
  })

  it('登録に進んでいない失敗は、通信せずすぐに外す', async () => {
    m.put.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    m.attachments.mockClear()
    await w.get(removeButton).trigger('click')
    expect(items(w)).toHaveLength(0)
    expect(m.register).not.toHaveBeenCalled()
    expect(m.del).not.toHaveBeenCalled()
    expect(m.attachments).not.toHaveBeenCalled()
  })
})

describe('AC-17: キーボード', () => {
  it.each([['Enter', 'Enter'], ['Space', ' ']] as const)('%s だけで失敗分を再試行できる', async (_label, key) => {
    m.put.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    const el = tid(w, 'attachment-upload-retry').element as HTMLButtonElement
    el.focus()
    expect(document.activeElement).toBe(el)
    // happy-dom は button のキー操作を click に変えないので、止められていないことを見て click を起こす。
    expect(el.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))).toBe(true)
    el.click()
    await flushPromises()
    expect(m.register).toHaveBeenCalledOnce()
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

describe('実機2: 一覧を取り直したら、登録済みのものを再試行の対象から外す', () => {
  const items = (w: VueWrapper) => w.findAll('[data-testid^="circulation-upload-item-"]')
  const registered = { data: [attachment(1, '旧.pdf'), attachment(2, '新.pdf')] }

  it('登録の応答と直後の一覧取得が両方失われても、一覧の再試行で二重に出さない', async () => {
    m.register.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    m.attachments.mockRejectedValueOnce(new Error('network'))
    await choose(w, '新.pdf')
    expect(tid(w, 'attachments-load-error').exists()).toBe(true)
    m.attachments.mockResolvedValue(registered)
    await tid(w, 'attachments-retry').trigger('click')
    await flushPromises()
    expect(tid(w, 'attachment-download-2').exists()).toBe(true)
    expect(items(w)).toHaveLength(0)
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(false)
    expect(w.text()).not.toContain('通信できませんでした')
  })

  it('一覧の再試行で見つからなければ、再試行の対象に残す', async () => {
    m.register.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    m.attachments.mockRejectedValueOnce(new Error('network'))
    await choose(w, '新.pdf')
    await tid(w, 'attachments-retry').trigger('click')
    await flushPromises()
    expect(items(w)).toHaveLength(1)
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(true)
  })

  it('ほかの添付を削除した後の取り直しでも外す', async () => {
    m.register.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    expect(items(w)).toHaveLength(1)
    m.attachments.mockResolvedValue({ data: [attachment(2, '新.pdf')] })
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    await flushPromises()
    expect(items(w)).toHaveLength(0)
  })
})

describe('実機3: 操作の後のフォーカス', () => {
  const pick = (w: VueWrapper) => tid(w, 'circulation-attachment-pick').element
  const focus = (w: VueWrapper, selector: string) => {
    const el = w.get(selector).element as HTMLElement
    el.focus()
    expect(document.activeElement).toBe(el)
    return el
  }

  it.each(['成功', '失敗'])('追加が%sで終わると「ファイルを追加」へ戻す', async (outcome) => {
    if (outcome === '失敗') m.put.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    focus(w, '[data-testid="circulation-attachment-pick"]')
    await choose(w, '新.pdf')
    expect(document.activeElement).toBe(pick(w))
  })

  it.each(['成功', '失敗'])('削除が%sで終わると「ファイルを追加」へ戻す', async (outcome) => {
    if (outcome === '失敗') m.del.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await tid(w, 'attachment-delete-1').trigger('click')
    const accept = focus(w, '[data-testid="attachment-delete-accept"]')
    m.attachments.mockResolvedValue({ data: [] })
    accept.click()
    await flushPromises()
    expect(document.activeElement).toBe(pick(w))
  })

  it('削除の確認をやめると、押した削除ボタンへ戻す', async () => {
    const w = await open()
    await tid(w, 'attachment-delete-1').trigger('click')
    focus(w, '[data-testid="attachment-delete-cancel"]').click()
    await flushPromises()
    expect(document.activeElement).toBe(tid(w, 'attachment-delete-1').element)
  })

  it('添付の再試行と、登録不明のファイルの × の後も「ファイルを追加」へ戻す', async () => {
    m.register.mockRejectedValueOnce(new Error('network')).mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    focus(w, '[data-testid="attachment-upload-retry"]').click()
    await flushPromises()
    expect(document.activeElement).toBe(pick(w))
    m.register.mockResolvedValueOnce({ data: attachment(2, '新.pdf') })
    focus(w, '[data-testid^="circulation-upload-remove-"]').click()
    await flushPromises()
    expect(m.del).toHaveBeenCalledOnce()
    expect(document.activeElement).toBe(pick(w))
  })

  it('一覧を取れなければ一覧の再試行へ、取れたら「ファイルを追加」へ戻す', async () => {
    const w = await open()
    focus(w, '[data-testid="circulation-attachment-pick"]')
    m.attachments.mockRejectedValueOnce(new Error('network'))
    await choose(w, '新.pdf')
    const retry = tid(w, 'attachments-retry').element as HTMLElement
    expect(document.activeElement).toBe(retry)
    retry.click()
    await flushPromises()
    expect(document.activeElement).toBe(pick(w))
  })

  it('追加欄が無くなったときは、添付の見出しへ戻す', async () => {
    const w = await open()
    focus(w, '[data-testid="circulation-attachment-pick"]')
    m.presign.mockRejectedValue(apiError(409, 'CIRCULATION_005'))
    m.detail.mockResolvedValue(doc('ACTIVE', 9))
    await choose(w, '新.pdf')
    expect(document.activeElement).toBe(tid(w, 'attachments-heading').element)
  })

  it('処理中に利用者が移したフォーカスは奪わない', async () => {
    const w = await open()
    const reload = deferred<AttachmentList>()
    m.attachments.mockReturnValueOnce(reload.promise)
    focus(w, '[data-testid="circulation-attachment-pick"]')
    await choose(w, '新.pdf')
    const other = focus(w, '[data-testid="attachment-download-1"]')
    reload.resolve({ data: [attachment(1, '旧.pdf')] })
    await flushPromises()
    expect(document.activeElement).toBe(other)
  })
})

describe('実機1: 詳細の案内も、スクロールする本文の外に出す', () => {
  const content = (w: VueWrapper) => tid(w, 'dialog-content')
  const footer = (w: VueWrapper) => tid(w, 'dialog-footer')

  it('案内が無ければ何も示さない。footer は出し入れしない（出し入れすると Dialog がフォーカスを移す）', async () => {
    const w = await open()
    expect(footer(w).exists()).toBe(true)
    expect(footer(w).text()).toBe('')
    expect(tid(w, 'circulation-notices').exists()).toBe(false)
  })

  it('検査で断ったファイルを、一緒に選んだファイルの送信が済んだ後も示す', async () => {
    const w = await open()
    const input = w.get('[data-testid="circulation-attachment-input"]')
    Object.defineProperty(input.element, 'files', {
      value: [
        new File(['abc'], '新.pdf', { type: 'application/pdf' }),
        new File(['abc'], 'b.zip', { type: 'application/zip' }),
      ],
      configurable: true,
    })
    m.attachments.mockResolvedValue({ data: [attachment(1, '旧.pdf'), attachment(2, '新.pdf')] })
    await input.trigger('change')
    await flushPromises()
    expect(m.register).toHaveBeenCalledOnce()
    expect(footer(w).text()).toContain('b.zip：添付できない形式です')
    expect(content(w).text()).not.toContain('添付できない形式です')
  })

  it('送信・削除の失敗を示す', async () => {
    m.put.mockRejectedValueOnce(new Error('network'))
    m.del.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    expect(footer(w).text()).toContain('保存先への送信に失敗しました')
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    await flushPromises()
    expect(content(w).find('[data-testid="attachment-notice"]').exists()).toBe(false)
    expect(footer(w).get('[data-testid="attachment-notice"]').attributes('role')).toBe('alert')
  })
})

describe('F1: 添付が終わらないまま閉じたら知らせる', () => {
  const message = (n: number) =>
    `添付が終わっていないファイルが${n}件あります。下書きを開いて確かめてください`

  it.each(['送信中', '失敗後'])('%sに閉じたら、件数つきの警告を1回出す', async (state) => {
    if (state === '送信中') m.presign.mockReturnValueOnce(new Promise(() => {}))
    else m.put.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    await w.setProps({ visible: false })
    expect(m.warn).toHaveBeenCalledExactlyOnceWith(message(1))
  })

  it('残っていなければ、閉じても知らせない', async () => {
    const w = await open()
    await choose(w, '新.pdf')
    await w.setProps({ visible: false })
    expect(m.warn).not.toHaveBeenCalled()
  })
})

describe('F2: 一覧の件数が古くならないよう、添付を変えたら親に知らせる', () => {
  it('追加と削除の成功で stamped を出す', async () => {
    const w = await open()
    await choose(w, '新.pdf')
    expect(w.emitted('stamped')).toHaveLength(1)
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    await flushPromises()
    expect(w.emitted('stamped')).toHaveLength(2)
  })
})

describe('F3: 一覧を取れなくても、送信の状況は見える', () => {
  it('失敗したファイル・理由・再試行・× を残し、新しい追加はさせない', async () => {
    m.put.mockRejectedValueOnce(new Error('network'))
    const w = await open()
    m.attachments.mockRejectedValueOnce(new Error('network'))
    await choose(w, '新.pdf')
    expect(tid(w, 'attachments-load-error').exists()).toBe(true)
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
    expect(tid(w, 'circulation-upload-failures').text()).toContain('保存先への送信に失敗しました')
    expect(tid(w, 'attachment-upload-retry').exists()).toBe(true)
    expect(w.findAll('[data-testid^="circulation-upload-remove-"]')).toHaveLength(1)
    expect(tid(w, 'circulation-attachment-input').exists()).toBe(false)
    await tid(w, 'attachment-upload-retry').trigger('click')
    await flushPromises()
    expect(m.register).toHaveBeenCalledOnce()
    expect(tid(w, 'circulation-attachment-input').exists()).toBe(true)
  })
})

describe('F4: 削除のときに回覧が無くなっていた', () => {
  it('追加と同じく「この回覧は見つからない」を出し、やり直しは勧めない', async () => {
    const w = await open()
    m.del.mockRejectedValueOnce(apiError(404, 'CIRCULATION_001'))
    m.detail.mockRejectedValue(apiError(404, 'CIRCULATION_001'))
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    await flushPromises()
    expect(tid(w, 'circulation-detail-not-found').exists()).toBe(true)
    expect(w.text()).not.toContain('もう一度お試しください')
  })
})

describe('F6: 次の操作を始めたら、選べなかったファイルの案内を消す', () => {
  const rejected = (w: VueWrapper) => tid(w, 'circulation-attachment-rejections')

  it('削除を始めたら消す', async () => {
    const w = await open()
    await choose(w, '旧.pdf')
    expect(rejected(w).exists()).toBe(true)
    await tid(w, 'attachment-delete-1').trigger('click')
    expect(rejected(w).exists()).toBe(false)
  })

  it('再試行を始めたら消す', async () => {
    // 2回目の選択でも失敗分は自動で送り直されるので、2回失敗させて再試行ボタンを残す。
    m.put.mockRejectedValueOnce(new Error('network')).mockRejectedValueOnce(new Error('network'))
    const w = await open()
    await choose(w, '新.pdf')
    await choose(w, '旧.pdf')
    expect(rejected(w).exists()).toBe(true)
    await tid(w, 'attachment-upload-retry').trigger('click')
    expect(rejected(w).exists()).toBe(false)
    await flushPromises()
  })

  it('一覧の再試行を始めたら消す', async () => {
    const w = await open()
    m.attachments.mockRejectedValueOnce(new Error('network'))
    const input = w.get('[data-testid="circulation-attachment-input"]')
    Object.defineProperty(input.element, 'files', {
      value: [
        new File(['abc'], '新.pdf', { type: 'application/pdf' }),
        new File(['abc'], 'b.zip', { type: 'application/zip' }),
      ],
      configurable: true,
    })
    await input.trigger('change')
    await flushPromises()
    expect(tid(w, 'attachments-load-error').exists()).toBe(true)
    expect(rejected(w).exists()).toBe(true)
    await tid(w, 'attachments-retry').trigger('click')
    await flushPromises()
    expect(rejected(w).exists()).toBe(false)
  })
})

describe('追補: 削除の応答待ちに閉じた・切り替えた', () => {
  it.each(['閉じる', '切り替える'])('%s後に削除が成功したら、stamped だけを出す', async (operation) => {
    let release!: () => void
    m.del.mockReturnValueOnce(new Promise<void>((resolve) => (release = resolve)))
    const w = await open()
    await tid(w, 'attachment-delete-1').trigger('click')
    await tid(w, 'attachment-delete-accept').trigger('click')
    if (operation === '閉じる') await w.setProps({ visible: false })
    else {
      m.detail.mockResolvedValue(doc('DRAFT', 9, 56))
      await w.setProps({ documentId: 56 })
    }
    await flushPromises()
    m.attachments.mockClear()
    expect(w.emitted('stamped')).toBeUndefined()
    release()
    await flushPromises()
    expect(w.emitted('stamped')).toHaveLength(1)
    expect(m.attachments).not.toHaveBeenCalled()
  })
})
