// @vitest-environment happy-dom
/**
 * CMP-261227-0758: 回覧作成モーダルの添付（選択・事前検査・送信・途中失敗からの再開）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationCreateModal from './CirculationCreateModal.vue'
import ja from '~/locales/ja/circulation.json'
import en from '~/locales/en/circulation.json'
import zh from '~/locales/zh/circulation.json'
import ko from '~/locales/ko/circulation.json'
import es from '~/locales/es/circulation.json'
import de from '~/locales/de/circulation.json'

const m = vi.hoisted(() => ({
  /** API 呼び出しの順序。 */
  calls: [] as string[],
  put: vi.fn(),
  create: vi.fn(),
  activate: vi.fn(),
  detail: vi.fn(),
  del: vi.fn(),
  presign: vi.fn(),
  register: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
  teamMembers: vi.fn(),
  orgMembers: vi.fn(),
  showError: vi.fn(),
  showSuccess: vi.fn(),
  showWarn: vi.fn(),
  showInfo: vi.fn(),
}))

vi.mock('ofetch', async (importOriginal) => ({
  ...(await importOriginal<typeof import('ofetch')>()),
  ofetch: Object.assign((...args: unknown[]) => m.put(...args), {
    create: (await importOriginal<typeof import('ofetch')>()).ofetch.create,
  }),
}))
mockNuxtImport('useCirculationApi', () => () => ({
  createScopedCirculation: m.create,
  activateCirculation: m.activate,
  getScopedCirculation: m.detail,
  deleteAttachment: m.del,
  presignAttachmentUpload: m.presign,
  createAttachment: m.register,
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  getMembers: m.orgMembers,
  getOrganization: m.getOrganization,
}))
mockNuxtImport('useNotification', () => () => ({
  showError: m.showError,
  showSuccess: m.showSuccess,
  showWarn: m.showWarn,
  showInfo: m.showInfo,
}))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({ getMembers: m.teamMembers }),
}))
vi.mock('~/composables/team/useTeamCrud', () => ({
  useTeamCrud: () => ({ getTeam: m.getTeam }),
}))

const Dialog = defineComponent({
  props: { visible: Boolean },
  emits: ['update:visible'],
  template: 
    '<div v-if="visible"><div data-testid="dialog-content"><slot /></div><div data-testid="dialog-footer"><slot name="footer" /></div></div>',
})
const Button = defineComponent({
  props: { label: String, disabled: Boolean, loading: Boolean },
  emits: ['click'],
  setup: (props, { emit }) => () =>
    h(
      'button',
      { type: 'button', disabled: props.disabled || props.loading, onClick: () => emit('click') },
      props.label,
    ),
})
const Field = defineComponent({
  props: { modelValue: { type: [String, Number], default: '' } },
  emits: ['update:modelValue'],
  template:
    '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)">',
})

const messages = { ja, en, zh, ko, es, de }
let wrapper: VueWrapper | undefined

async function open(scopeType: 'team' | 'organization' = 'team') {
  wrapper = mount(CirculationCreateModal, {
    attachTo: document.body,
    props: { visible: false, scopeType, scopeSlug: 'slug-a' },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'ja', fallbackLocale: false, messages })],
      stubs: {
        Dialog,
        Button,
        InputText: Field,
        Textarea: Field,
        InputNumber: Field,
        Checkbox: true,
        LoadingBounce: true,
      },
    },
  })
  await wrapper.setProps({ visible: true })
  await flushPromises()
  return wrapper
}

async function fill(w: VueWrapper) {
  await w.get('#circ-create-title').setValue('会費改定')
  await w.get('#circ-create-body').setValue('本文です')
  await w.findAll('button').find((b) => b.text() === '佐藤')!.trigger('click')
}

function file(name: string, type = 'application/pdf', size?: number) {
  const f = new File(['abc'], name, { type })
  if (size !== undefined) Object.defineProperty(f, 'size', { value: size })
  return f
}

async function choose(w: VueWrapper, ...files: File[]) {
  const input = w.get('[data-testid="circulation-attachment-input"]')
  Object.defineProperty(input.element, 'files', { value: files, configurable: true })
  await input.trigger('change')
}

const tid = (w: VueWrapper, id: string) => w.find(`[data-testid="${id}"]`)
async function click(w: VueWrapper, id: string) {
  await tid(w, id).trigger('click')
  await flushPromises()
}
/**
 * フォーカスしてキーを押す。ブラウザが button に対して行う「キー → click」は happy-dom に無いので、
 * フォーカスできること・keydown が止められていないことを確かめたうえで click を起こす。
 */
async function press(w: VueWrapper, selector: string, key: 'Enter' | ' ') {
  const el = w.get(selector).element as HTMLButtonElement
  el.focus()
  expect(document.activeElement).toBe(el)
  expect(el.tagName).toBe('BUTTON')
  expect(el.tabIndex).toBe(0)
  const init = { key, bubbles: true, cancelable: true }
  const down = el.dispatchEvent(new KeyboardEvent('keydown', init))
  const up = el.dispatchEvent(new KeyboardEvent('keyup', init))
  expect(down && up).toBe(true)
  el.click()
  await flushPromises()
}
const count = (name: string) => m.calls.filter((c) => c.startsWith(name)).length

const serverError = (status?: number, code?: string) =>
  Object.assign(new Error('x'), { statusCode: status, data: code ? { error: { code } } : undefined })

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

beforeEach(() => {
  vi.resetAllMocks()
  m.calls.length = 0
  m.getTeam.mockResolvedValue({ data: { id: 12 } })
  m.getOrganization.mockResolvedValue({ data: { id: 34 } })
  m.teamMembers.mockResolvedValue({ data: [{ userId: 1, displayName: '佐藤' }] })
  m.orgMembers.mockResolvedValue({ data: [{ userId: 2, displayName: '佐藤' }] })
  m.create.mockImplementation(async () => {
    m.calls.push('create')
    return { data: { id: 77 } }
  })
  m.presign.mockImplementation(async (_id: number, req: { fileName: string }) => {
    m.calls.push(`presign:${req.fileName}`)
    return {
      data: { uploadUrl: `https://storage.invalid/${req.fileName}`, fileKey: `tmp/c/${req.fileName}` },
    }
  })
  m.put.mockImplementation(async (url: string) => {
    m.calls.push(`put:${url.split('/').pop()}`)
  })
  m.register.mockImplementation(
    async (_id: number, req: { originalFilename: string; fileKey: string }) => {
      m.calls.push(`register:${req.originalFilename}`)
      return { data: { id: 5, fileKey: `${req.fileKey.replace(/^tmp\//, '')}/attempt-1` } }
    },
  )
  m.del.mockImplementation(async (_id: number, attachmentId: number) => {
    m.calls.push(`delete:${attachmentId}`)
  })
  m.activate.mockImplementation(async () => {
    m.calls.push('activate')
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('AC-9: 選択・取り外し・送信前の検査', () => {
  it('上限・形式・同名・名前255字超・0バイトを示し、API を呼ばない', async () => {
    const w = await open()
    await choose(
      w,
      file('a.pdf'),
      file('a.pdf'),
      file('b.zip', 'application/zip'),
      file('c.pdf', 'application/pdf', 20 * 1024 * 1024 + 1),
      file('d.pdf', 'application/pdf', 0),
      file(`${'x'.repeat(252)}.pdf`),
      file('表.csv', ''),
      file('e.pdf', 'application/pdf', 20 * 1024 * 1024),
      file('f.pdf', 'application/pdf', 20 * 1024 * 1024),
      file('g.pdf', 'application/pdf', 10 * 1024 * 1024),
    )
    const text = w.text()
    expect(text).toContain('a.pdf：同じ名前のファイルがあります')
    expect(text).toContain('b.zip：添付できない形式です')
    expect(text).toContain('c.pdf：1件の上限（20MB）を超えています')
    expect(text).toContain('d.pdf：空のファイルは添付できません')
    expect(text).toContain('ファイル名は255文字以内にしてください')
    expect(text).toContain('g.pdf：合計の上限（50MB）を超えます')
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(4)
    expect(m.presign).not.toHaveBeenCalled()
    expect(m.create).not.toHaveBeenCalled()
  })

  it('10件を超える分は足さない。外せばまた足せる', async () => {
    const w = await open()
    await choose(w, ...Array.from({ length: 11 }, (_, i) => file(`${i}.pdf`)))
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(10)
    expect(w.text()).toContain('10.pdf：添付は10件までです')
    await w.get('[data-testid^="circulation-upload-remove-"]').trigger('click')
    await choose(w, file('10.pdf'))
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(10)
  })
})

describe('AC-9: 境界ちょうど', () => {
  it('合計ちょうど50MBは通り、1バイトでも超えると足さない', async () => {
    const w = await open()
    const mb = 1024 * 1024
    await choose(
      w,
      file('a.pdf', 'application/pdf', 20 * mb),
      file('b.pdf', 'application/pdf', 20 * mb),
      file('c.pdf', 'application/pdf', 10 * mb),
    )
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(3)
    expect(w.text()).not.toContain('合計の上限')
    await choose(w, file('d.pdf', 'application/pdf', 1))
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(3)
    expect(w.text()).toContain('d.pdf：合計の上限（50MB）を超えます')
  })

  it('名前ちょうど255字は通り、256字は足さない', async () => {
    const w = await open()
    const name = `${'x'.repeat(251)}.pdf`
    expect(name).toHaveLength(255)
    await choose(w, file(name), file(`y${name}`))
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
    expect(w.text()).toContain(`y${name}：ファイル名は255文字以内にしてください`)
  })
})

describe('AC-10: 全件成功', () => {
  it('作成 → 各ファイル(presign→PUT→登録) → 開始の順で呼び、成功表示と一覧更新をする', async () => {
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'), file('表.csv', ''))
    await click(w, 'circulation-create-submit')
    expect(m.calls).toEqual([
      'create',
      'presign:a.pdf',
      'put:a.pdf',
      'register:a.pdf',
      'presign:表.csv',
      'put:表.csv',
      'register:表.csv',
      'activate',
    ])
    expect(m.create).toHaveBeenCalledWith('team', '12', expect.objectContaining({ title: '会費改定' }))
    expect(m.put).toHaveBeenNthCalledWith(2, 'https://storage.invalid/表.csv', {
      method: 'PUT',
      body: expect.any(File),
      headers: { 'Content-Type': 'text/csv' },
      credentials: 'omit',
    })
    expect(m.register).toHaveBeenNthCalledWith(2, 77, {
      fileKey: 'tmp/c/表.csv',
      originalFilename: '表.csv',
      fileSize: expect.any(Number),
      mimeType: 'text/csv',
    })
    expect(m.showSuccess).toHaveBeenCalledOnce()
    expect(w.emitted('created')).toHaveLength(1)
    expect(w.emitted('update:visible')).toEqual([[false]])
    expect(w.emitted('draftSaved')).toBeUndefined()
  })

  it('添付なしは今までどおり作成して開始する', async () => {
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(m.calls).toEqual(['create', 'activate'])
    expect(w.emitted('created')).toHaveLength(1)
  })
})

/** 添付が失敗して止まった状態まで進める。 */
async function openWithFailure(...names: string[]) {
  const w = await open()
  await fill(w)
  await choose(w, ...(names.length > 0 ? names : ['a.pdf']).map((name) => file(name)))
  await click(w, 'circulation-create-submit')
  expect(tid(w, 'circulation-create-drop').exists()).toBe(true)
  return w
}

describe('AC-11: 添付の途中失敗', () => {
  it.each(['presign', 'put', 'register'] as const)(
    '%s が失敗したら開始せず、未添付と3つの選択肢を示し、再試行は失敗分だけ',
    async (stage) => {
      const fail = async () => {
        throw serverError(stage === 'register' ? 400 : undefined, 'CIRCULATION_028')
      }
      // 2件目の該当手順だけを1回失敗させる。
      const target = m[stage]
      const original = target.getMockImplementation()!
      let n = 0
      target.mockImplementation((...args: never[]) => (++n === 2 ? fail() : original(...args)))
      const w = await open()
      await fill(w)
      await choose(w, file('a.pdf'), file('b.pdf'))
      await click(w, 'circulation-create-submit')

      expect(count('activate')).toBe(0)
      expect(tid(w, 'circulation-create-stalled').text()).toContain('1件が未添付')
      expect(tid(w, 'circulation-create-retry-upload').exists()).toBe(true)
      expect(tid(w, 'circulation-create-drop').exists()).toBe(true)
      expect(tid(w, 'circulation-create-close').text()).toBe('下書きのまま閉じる')
      expect(tid(w, 'circulation-create-submit').exists()).toBe(false)
      expect(tid(w, 'circulation-create-fields').attributes('disabled')).toBeDefined()

      m.calls.length = 0
      await click(w, 'circulation-create-retry-upload')
      expect(m.calls).toEqual(['presign:b.pdf', 'put:b.pdf', 'register:b.pdf', 'activate'])
      expect(m.create).toHaveBeenCalledOnce()
    },
  )

  it('登録の応答が不明なときは、同じ fileKey で登録だけを送り直す', async () => {
    m.register.mockRejectedValueOnce(serverError(502))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    m.calls.length = 0
    await click(w, 'circulation-create-retry-upload')
    expect(m.calls).toEqual(['register:a.pdf', 'activate'])
    expect(m.presign).toHaveBeenCalledOnce()
    expect(m.put).toHaveBeenCalledOnce()
  })

  it('失敗したファイルを外して開始する。登録の結果が不明な分は、同じ一時キーで決着をつけて消してから', async () => {
    m.register.mockRejectedValueOnce(serverError())
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'), file('b.pdf'))
    await click(w, 'circulation-create-submit')
    m.calls.length = 0
    await click(w, 'circulation-create-drop')
    expect(m.register).toHaveBeenLastCalledWith(77, expect.objectContaining({ fileKey: 'tmp/c/a.pdf' }))
    expect(m.del).toHaveBeenCalledExactlyOnceWith(77, 5)
    expect(m.calls).toEqual(['register:a.pdf', 'delete:5', 'activate'])
  })

  it.each([
    [404, 'STORAGE_005'],
    [409, 'STORAGE_007'],
    [400, 'CIRCULATION_028'],
    [413, 'CIRCULATION_025'],
    [400, 'CIRCULATION_027'],
  ])('外すときの再登録が確定した拒否（%s %s）なら、登録されていないとみなして開始する', async (status, code) => {
    m.register.mockRejectedValueOnce(serverError(502)).mockRejectedValueOnce(serverError(status, code))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(m.register).toHaveBeenCalledTimes(2)
    expect(m.del).not.toHaveBeenCalled()
    expect(count('activate')).toBe(1)
    expect(w.emitted('created')).toHaveLength(1)
  })

  // 先行の登録がまだコピー中なら、後から条件が変わって確定し得る。決着とみなさない。
  it.each([
    [409, 'STORAGE_QUOTA_001'],
    [400, 'CIRCULATION_024'],
    [413, 'CIRCULATION_026'],
    [409, 'UNKNOWN_999'],
    [400, undefined],
  ])('外すときの再登録が条件次第の拒否（%s %s）なら外さず開始せず、下書きのまま閉じられる', async (status, code) => {
    m.register.mockRejectedValueOnce(serverError(502)).mockRejectedValueOnce(serverError(status, code))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(m.del).not.toHaveBeenCalled()
    expect(count('activate')).toBe(0)
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
    expect(tid(w, 'circulation-create-stalled').text()).toContain('失敗したファイルを外せませんでした')
    expect(tid(w, 'circulation-create-close').text()).toBe('下書きのまま閉じる')
    await click(w, 'circulation-create-close')
    expect(w.emitted('update:visible')).toEqual([[false]])
    await w.setProps({ visible: false })
    expect(w.emitted('draftSaved')).toHaveLength(1)
    expect(w.emitted('created')).toBeUndefined()
  })

  it('不明な登録の再試行が容量超過で断られても、同じ fileKey を保ったまま案内し、空けば登録だけで確定する', async () => {
    m.register
      .mockRejectedValueOnce(serverError(502))
      .mockRejectedValueOnce(serverError(409, 'STORAGE_QUOTA_001'))
      .mockRejectedValueOnce(serverError(409, 'STORAGE_QUOTA_001'))
    const w = await openWithFailure()
    await click(w, 'circulation-create-retry-upload')
    expect(w.text()).toContain('ストレージの容量が足りません')
    expect(w.findAll('[data-testid^="circulation-upload-remove-"]')).toHaveLength(0)
    await click(w, 'circulation-create-drop')
    expect(count('activate')).toBe(0)
    m.calls.length = 0
    await click(w, 'circulation-create-retry-upload')
    expect(m.calls).toEqual(['register:a.pdf', 'activate'])
    expect(m.presign).toHaveBeenCalledOnce()
  })

  it('最初の登録がはっきり容量超過で断られたファイルは、通信せずに外して開始する', async () => {
    m.register.mockRejectedValueOnce(serverError(409, 'STORAGE_QUOTA_001'))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(m.register).toHaveBeenCalledOnce()
    expect(count('activate')).toBe(1)
  })

  it.each([
    ['通信断', undefined],
    ['5xx', 503],
    ['未認証', 401],
    ['レート制限', 429],
  ])('外すときの再登録で決着がつかない（%s）なら開始せず、やり直せる', async (_label, status) => {
    m.register.mockRejectedValueOnce(serverError(502)).mockRejectedValueOnce(serverError(status))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(count('activate')).toBe(0)
    expect(tid(w, 'circulation-create-stalled').text()).toContain('失敗したファイルを外せませんでした')
    m.calls.length = 0
    await click(w, 'circulation-create-drop')
    expect(m.calls).toEqual(['register:a.pdf', 'delete:5', 'activate'])
  })

  it('登録の結果が不明なファイルを、個別には外せない（外すのは決着をつける「外して開始」だけ）', async () => {
    m.register.mockRejectedValueOnce(serverError(502))
    const w = await openWithFailure()
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
    expect(w.findAll('[data-testid^="circulation-upload-remove-"]')).toHaveLength(0)
  })

  it('削除に失敗したら開始せず、やり直せる', async () => {
    m.register.mockRejectedValueOnce(serverError(502))
    m.del.mockRejectedValueOnce(serverError(500))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(m.del).toHaveBeenCalledOnce()
    expect(count('activate')).toBe(0)
    expect(tid(w, 'circulation-create-stalled').text()).toContain('失敗したファイルを外せませんでした')
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
    m.calls.length = 0
    await click(w, 'circulation-create-drop')
    expect(m.calls).toEqual(['register:a.pdf', 'delete:5', 'activate'])
  })

  it('一部だけ外せたときは、外せた分を残さず、残りだけをやり直す', async () => {
    m.register.mockRejectedValueOnce(serverError(502)).mockRejectedValueOnce(serverError(502))
    m.del.mockImplementationOnce(async () => {}).mockRejectedValueOnce(serverError(500))
    const w = await openWithFailure('a.pdf', 'b.pdf')
    await click(w, 'circulation-create-drop')
    expect(count('activate')).toBe(0)
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
    expect(tid(w, 'circulation-create-stalled').text()).toContain('1件が未添付')
    m.calls.length = 0
    await click(w, 'circulation-create-drop')
    expect(m.calls).toEqual(['register:b.pdf', 'delete:5', 'activate'])
  })

  it('外すときに回覧の状態が変わっていたら開始しない', async () => {
    m.register
      .mockRejectedValueOnce(serverError(502))
      .mockRejectedValueOnce(serverError(409, 'CIRCULATION_005'))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(count('activate')).toBe(0)
    expect(tid(w, 'circulation-create-stalled').text()).toContain('ほかの操作で変わりました')
    expect(w.emitted('draftSaved')).toHaveLength(1)
  })

  it.each(['presign', 'put'] as const)('登録に進んでいない失敗（%s）は、そのまま外して開始する', async (stage) => {
    m[stage].mockRejectedValueOnce(serverError(502))
    const w = await openWithFailure()
    await click(w, 'circulation-create-drop')
    expect(m.register).not.toHaveBeenCalled()
    expect(m.del).not.toHaveBeenCalled()
    expect(m.calls).toEqual(stage === 'put' ? ['create', 'presign:a.pdf', 'activate'] : ['create', 'activate'])
  })

  it('不明な登録の再試行が未認証・レート制限で断られても、不明のまま扱う', async () => {
    m.register.mockRejectedValueOnce(serverError(502)).mockRejectedValueOnce(serverError(429))
    const w = await openWithFailure()
    await click(w, 'circulation-create-retry-upload')
    m.calls.length = 0
    await click(w, 'circulation-create-drop')
    expect(m.calls).toEqual(['register:a.pdf', 'delete:5', 'activate'])
  })

  it.each([
    [404, 'STORAGE_005'],
    [403, 'STORAGE_006'],
    [409, 'STORAGE_007'],
    [400, 'STORAGE_008'],
  ])('登録の %s %s は、再試行でアップロードからやり直す', async (status, code) => {
    m.register.mockRejectedValueOnce(serverError(status, code))
    const w = await openWithFailure()
    expect(w.text()).toContain('再試行するとアップロードからやり直します')
    m.calls.length = 0
    await click(w, 'circulation-create-retry-upload')
    expect(m.calls).toEqual(['presign:a.pdf', 'put:a.pdf', 'register:a.pdf', 'activate'])
  })

  it('下書きのまま閉じると、下書きを見せるよう親に知らせる', async () => {
    m.presign.mockRejectedValue(serverError(409, 'STORAGE_QUOTA_001'))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    expect(w.text()).toContain('ストレージの容量が足りません')
    await click(w, 'circulation-create-close')
    await w.setProps({ visible: false })
    expect(w.emitted('draftSaved')).toHaveLength(1)
    expect(w.emitted('created')).toBeUndefined()
  })

  it('CIRCULATION_005 は残りを送らず開始もせず、状態が変わったと示す', async () => {
    m.presign.mockRejectedValue(serverError(409, 'CIRCULATION_005'))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'), file('b.pdf'))
    await click(w, 'circulation-create-submit')
    expect(m.presign).toHaveBeenCalledOnce()
    expect(count('activate')).toBe(0)
    expect(tid(w, 'circulation-create-stalled').text()).toContain('ほかの操作で変わりました')
    expect(tid(w, 'circulation-create-retry-upload').exists()).toBe(false)
  })

  it('作成の応答が不明なときは自動で送り直さず、一覧を確かめるよう案内する', async () => {
    m.create.mockRejectedValue(serverError())
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    expect(m.create).toHaveBeenCalledOnce()
    expect(m.presign).not.toHaveBeenCalled()
    expect(tid(w, 'circulation-create-unknown').text()).toContain('先に一覧を確かめてください')
    expect(w.emitted('draftSaved')).toHaveLength(1)
  })

  it.each([undefined, 503])('作成の結果が不明（status=%s）な間は作成ボタンを押せず、開き直せば作れる', async (status) => {
    m.create.mockRejectedValueOnce(serverError(status))
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(tid(w, 'circulation-create-submit').attributes('disabled')).toBeDefined()
    expect(tid(w, 'circulation-create-unknown').text()).toContain('閉じて開き直す')
    await click(w, 'circulation-create-submit')
    expect(m.create).toHaveBeenCalledOnce()

    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    expect(tid(w, 'circulation-create-unknown').exists()).toBe(false)
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(m.create).toHaveBeenCalledTimes(2)
    expect(w.emitted('created')).toHaveLength(1)
  })

  it('作成が確定した拒否（4xx）なら、直して送り直せる', async () => {
    m.create.mockRejectedValueOnce(serverError(400))
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(tid(w, 'circulation-create-unknown').exists()).toBe(false)
    await click(w, 'circulation-create-submit')
    expect(m.create).toHaveBeenCalledTimes(2)
  })
})

describe('AC-12: 開始だけの失敗', () => {
  it('取り直して DRAFT なら、開始だけを再試行する', async () => {
    m.activate.mockRejectedValueOnce(serverError(500))
    m.detail.mockResolvedValue({ data: { status: 'DRAFT' } })
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    expect(m.detail).toHaveBeenCalledWith('team', '12', 77)
    expect(w.emitted('created')).toBeUndefined()
    m.calls.length = 0
    await click(w, 'circulation-create-retry-activate')
    expect(m.calls).toEqual(['activate'])
    expect(m.create).toHaveBeenCalledOnce()
    expect(w.emitted('created')).toHaveLength(1)
  })

  it('応答が失われても取り直して ACTIVE なら成功扱いにする', async () => {
    m.activate.mockRejectedValue(serverError())
    m.detail.mockResolvedValue({ data: { status: 'ACTIVE' } })
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(m.showSuccess).toHaveBeenCalledOnce()
    expect(w.emitted('created')).toHaveLength(1)
    expect(m.showError).not.toHaveBeenCalled()
  })

  it('取り直し自体が失敗したら成功扱いにせず、開始だけを再試行できる', async () => {
    m.activate.mockRejectedValueOnce(serverError())
    m.detail.mockRejectedValue(serverError(500))
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(m.showSuccess).not.toHaveBeenCalled()
    expect(tid(w, 'circulation-create-stalled').text()).toContain('回覧を開始できませんでした')
    m.calls.length = 0
    await click(w, 'circulation-create-retry-activate')
    expect(m.calls).toEqual(['activate'])
    expect(w.emitted('created')).toHaveLength(1)
  })

  it.each(['CANCELLED', 'COMPLETED'])('取り直して %s なら成功扱いにせず、再試行も出さない', async (status) => {
    m.activate.mockRejectedValue(serverError(409, 'CIRCULATION_005'))
    m.detail.mockResolvedValue({ data: { status } })
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(m.showSuccess).not.toHaveBeenCalled()
    expect(w.emitted('created')).toBeUndefined()
    expect(tid(w, 'circulation-create-stalled').text()).toContain('ほかの操作で変わりました')
    expect(tid(w, 'circulation-create-retry-activate').exists()).toBe(false)
    expect(tid(w, 'circulation-create-submit').exists()).toBe(false)
  })
})

describe('AC-13: 二重送信・途中で閉じる', () => {
  it('送信中の連打で二重に作らない', async () => {
    const pending = deferred<{ data: { id: number } }>()
    m.create.mockReturnValue(pending.promise)
    const w = await open()
    await fill(w)
    const submit = tid(w, 'circulation-create-submit')
    void submit.trigger('click')
    void submit.trigger('click')
    await flushPromises()
    expect(m.create).toHaveBeenCalledOnce()
    expect(tid(w, 'circulation-create-submit').attributes('disabled')).toBeDefined()
  })

  it('再試行を続けて押しても1回だけ送る', async () => {
    m.put.mockRejectedValueOnce(serverError())
    const w = await openWithFailure()
    m.calls.length = 0
    const retry = tid(w, 'circulation-create-retry-upload')
    void retry.trigger('click')
    void retry.trigger('click')
    await flushPromises()
    expect(m.calls).toEqual(['presign:a.pdf', 'put:a.pdf', 'register:a.pdf', 'activate'])
  })

  it('外して開始を続けて押しても、再試行と同時に押しても1回だけ動く', async () => {
    m.register.mockRejectedValueOnce(serverError(502))
    const w = await openWithFailure()
    m.calls.length = 0
    const drop = tid(w, 'circulation-create-drop')
    const retry = tid(w, 'circulation-create-retry-upload')
    void drop.trigger('click')
    void drop.trigger('click')
    void retry.trigger('click')
    await flushPromises()
    expect(m.calls).toEqual(['register:a.pdf', 'delete:5', 'activate'])
  })

  it.each(['成功', '失敗'])('開始の応答待ちに閉じても、後から届いた%sが次のフォームに混ざらない', async (outcome) => {
    const pending = deferred<undefined>()
    m.activate.mockReturnValueOnce(pending.promise)
    m.detail.mockResolvedValue({ data: { status: 'DRAFT' } })
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await w.setProps({ visible: false })
    expect(w.emitted('draftSaved')).toHaveLength(1)
    await w.setProps({ visible: true })
    await flushPromises()
    await fill(w)
    if (outcome === '成功') pending.resolve(undefined)
    else pending.reject(serverError(500))
    await flushPromises()
    // 開始できていれば一覧は取り直すが、開いているフォームは閉じず、入力も消さない。
    expect(w.emitted('created') ?? []).toHaveLength(outcome === '成功' ? 1 : 0)
    expect(w.emitted('update:visible')).toBeUndefined()
    expect(tid(w, 'circulation-create-stalled').exists()).toBe(false)
    expect((w.get('#circ-create-title').element as HTMLInputElement).value).toBe('会費改定')
    expect(tid(w, 'circulation-create-submit').attributes('disabled')).toBeUndefined()
  })

  it('外す途中で閉じたら、登録できていた分は消すが開始はしない', async () => {
    m.register.mockRejectedValueOnce(serverError(502))
    const w = await openWithFailure()
    const pending = deferred<{ data: { id: number } }>()
    m.register.mockReturnValueOnce(pending.promise)
    await click(w, 'circulation-create-drop')
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    await choose(w, file('b.zip', 'application/zip'))
    pending.resolve({ data: { id: 5 } })
    await flushPromises()
    expect(m.del).toHaveBeenCalledExactlyOnceWith(77, 5)
    expect(count('activate')).toBe(0)
    // 開き直したフォームの表示には触らない。
    expect(w.text()).toContain('b.zip：添付できない形式です')
  })

  it('送信中に閉じたら次の手順へ進まず、次に開いたフォームに混ざらない', async () => {
    const pending = deferred<{ data: { uploadUrl: string; fileKey: string } }>()
    m.presign.mockReturnValueOnce(pending.promise)
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    await w.setProps({ visible: false })
    expect(w.emitted('draftSaved')).toHaveLength(1)
    await w.setProps({ visible: true })
    await flushPromises()
    pending.reject(serverError(400))
    await flushPromises()
    expect(m.put).not.toHaveBeenCalled()
    expect(count('activate')).toBe(0)
    expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(0)
    expect(tid(w, 'circulation-create-stalled').exists()).toBe(false)
    expect((w.get('#circ-create-title').element as HTMLInputElement).value).toBe('')
  })

  it('作成の応答待ちに閉じても、できた下書きが見えるようにする', async () => {
    const pending = deferred<{ data: { id: number } }>()
    m.create.mockReturnValue(pending.promise)
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await w.setProps({ visible: false })
    pending.resolve({ data: { id: 77 } })
    await flushPromises()
    expect(w.emitted('draftSaved')).toHaveLength(1)
    expect(count('activate')).toBe(0)
  })
})

describe('AC-16: 組織のあて先', () => {
  it('組織のメンバーを出し、組織の数値 ID で作成・開始する', async () => {
    const w = await open('organization')
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(m.orgMembers).toHaveBeenCalledWith('slug-a', { size: 200 })
    expect(m.teamMembers).not.toHaveBeenCalled()
    expect(m.create).toHaveBeenCalledWith(
      'organization',
      '34',
      expect.objectContaining({ recipients: [{ userId: 2, sortOrder: 0 }] }),
    )
    expect(m.activate).toHaveBeenCalledWith('organization', '34', 77)
  })
})

describe('AC-17: 6言語とキーボード', () => {
  const keys = (value: object, prefix = ''): string[] =>
    Object.entries(value).flatMap(([k, v]) =>
      typeof v === 'object' ? keys(v as object, `${prefix}${k}.`) : [`${prefix}${k}`],
    )
  const source = (locale: string) =>
    JSON.parse(readFileSync(resolve(__dirname, `../../locales/${locale}/circulation.json`), 'utf-8'))

  it('文言のキーが6言語でそろう', () => {
    for (const locale of ['en', 'zh', 'ko', 'es', 'de']) {
      expect(keys(source(locale))).toEqual(keys(source('ja')))
    }
  })

  it('追加・取り外し・再試行はフォーカスできる button で、進み具合は読み上げられる', async () => {
    const pending = deferred<undefined>()
    m.put.mockReturnValueOnce(pending.promise)
    const w = await open()
    await fill(w)
    const pick = tid(w, 'circulation-attachment-pick').element as HTMLButtonElement
    expect(pick.tagName).toBe('BUTTON')
    const inputClick = vi.spyOn(
      tid(w, 'circulation-attachment-input').element as HTMLInputElement,
      'click',
    )
    await tid(w, 'circulation-attachment-pick').trigger('click')
    expect(inputClick).toHaveBeenCalledOnce()
    await choose(w, file('a.pdf'))
    const remove = w.get('[data-testid^="circulation-upload-remove-"]')
    expect(remove.element.tagName).toBe('BUTTON')
    expect(remove.attributes('aria-label')).toBe('a.pdf を外す')
    await click(w, 'circulation-create-submit')
    expect(w.get('[role="status"]').text()).toBe('1件中0件を添付しました')
    pending.reject(serverError())
    await flushPromises()
    expect(tid(w, 'circulation-create-retry-upload').element.tagName).toBe('BUTTON')
  })
  it.each([['Enter', 'Enter'], ['Space', ' ']] as const)(
    '%s だけで追加・取り外し・再試行ができ、取り外した後のフォーカスは追加ボタンへ戻る',
    async (_label, key) => {
      m.put.mockRejectedValueOnce(serverError())
      const w = await open()
      await fill(w)
      const inputClick = vi.spyOn(
        tid(w, 'circulation-attachment-input').element as HTMLInputElement,
        'click',
      )
      await press(w, '[data-testid="circulation-attachment-pick"]', key)
      expect(inputClick).toHaveBeenCalledOnce()
      await choose(w, file('a.pdf'), file('b.pdf'))
      await press(w, '[data-testid^="circulation-upload-remove-"]', key)
      expect(w.findAll('[data-testid^="circulation-upload-item-"]')).toHaveLength(1)
      expect(document.activeElement).toBe(tid(w, 'circulation-attachment-pick').element)
      await click(w, 'circulation-create-submit')
      m.calls.length = 0
      await press(w, '[data-testid="circulation-create-retry-upload"]', key)
      expect(m.calls).toEqual(['presign:b.pdf', 'put:b.pdf', 'register:b.pdf', 'activate'])
    },
  )
})

describe('実機1: 案内は、スクロールする本文の外（操作ボタンの上）に出す', () => {
  const content = (w: VueWrapper) => tid(w, 'dialog-content')
  const footer = (w: VueWrapper) => tid(w, 'dialog-footer')
  /** 案内がフッターにだけあり、送信・再試行のボタンより前に並ぶ。 */
  function expectAboveButtons(w: VueWrapper, text: string, button: string) {
    expect(footer(w).text()).toContain(text)
    const notices = footer(w).get('[data-testid="circulation-notices"]')
    expect(notices.text()).toContain(text)
    const order = notices.element.compareDocumentPosition(tid(w, button).element)
    expect(order & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  }

  it('途中失敗と、その理由（容量超過など。同じ理由は1回）を出す', async () => {
    m.register.mockRejectedValue(serverError(409, 'STORAGE_QUOTA_001'))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'), file('b.pdf'))
    await click(w, 'circulation-create-submit')
    expect(content(w).find('[data-testid="circulation-create-stalled"]').exists()).toBe(false)
    expect(tid(w, 'circulation-create-stalled').attributes('role')).toBe('alert')
    expectAboveButtons(w, '2件が未添付', 'circulation-create-retry-upload')
    const reasons = tid(w, 'circulation-upload-failures')
    expect(reasons.attributes('role')).toBe('alert')
    expect(reasons.text().match(/ストレージの容量が足りません/g)).toHaveLength(1)
    expectAboveButtons(w, 'ストレージの容量が足りません', 'circulation-create-drop')
  })

  it('再試行の間は、前の失敗の理由を残さない', async () => {
    m.put.mockRejectedValueOnce(serverError(500))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    expect(tid(w, 'circulation-upload-failures').exists()).toBe(true)
    m.put.mockReturnValueOnce(new Promise(() => {}))
    await click(w, 'circulation-create-retry-upload')
    expect(tid(w, 'circulation-upload-failures').exists()).toBe(false)
  })

  it('配布開始の失敗を出す', async () => {
    m.activate.mockRejectedValue(serverError(500))
    m.detail.mockResolvedValue({ data: { status: 'DRAFT' } })
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(content(w).find('[role="alert"]').exists()).toBe(false)
    expectAboveButtons(w, '回覧を開始できませんでした', 'circulation-create-retry-activate')
  })

  it('作成の応答不明を出す', async () => {
    m.create.mockRejectedValue(serverError())
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    expect(content(w).find('[data-testid="circulation-create-unknown"]').exists()).toBe(false)
    expect(tid(w, 'circulation-create-unknown').attributes('role')).toBe('alert')
    expectAboveButtons(w, '回覧を作成できたか確認できませんでした', 'circulation-create-submit')
  })

  it('検査で断ったファイルと、入力の不足を出す', async () => {
    const w = await open()
    await choose(w, file('b.zip', 'application/zip'))
    expect(content(w).text()).not.toContain('添付できない形式です')
    expect(content(w).text()).not.toContain('タイトルを入力してください')
    expectAboveButtons(w, 'b.zip：添付できない形式です', 'circulation-create-submit')
    expectAboveButtons(w, 'タイトルを入力してください', 'circulation-create-submit')
    expect(tid(w, 'circulation-attachment-rejections').attributes('role')).toBe('alert')
  })

  it('案内が長くても高さを限り、キーボードで読み進められる', async () => {
    const w = await open()
    const notices = tid(w, 'circulation-notices')
    expect(notices.classes()).toEqual(expect.arrayContaining(['max-h-[25vh]', 'overflow-y-auto']))
    expect(notices.attributes('tabindex')).toBe('0')
    expect(notices.attributes('role')).toBe('region')
    expect(notices.attributes('aria-label')).toBe('お知らせ')
  })
})

describe('実機4: 下書きができた後に固定した選択肢は、無効に見せる', () => {
  it('回覧方法・優先度・あて先に無効の見た目がある', async () => {
    m.put.mockRejectedValue(serverError(500))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    expect(w.get('checkbox-stub').attributes('disabled')).toBe('false')
    await click(w, 'circulation-create-submit')
    const fields = tid(w, 'circulation-create-fields')
    expect((fields.element as HTMLFieldSetElement).disabled).toBe(true)
    for (const label of ['一斉', '順番', 'ハイブリッド', '通常', '至急', '佐藤']) {
      const button = fields.findAll('button').find((b) => b.text() === label)!
      expect(button.classes(), label).toEqual(
        expect.arrayContaining(['disabled:cursor-not-allowed', 'disabled:opacity-50']),
      )
    }
    expect(w.get('checkbox-stub').attributes('disabled')).toBe('true')
  })
})

describe('F1: 途中で閉じたときは、残ったことを1回だけ知らせる', () => {
  const unattached = (n: number) =>
    `下書きは保存済みです。添付が終わっていないファイルが${n}件あります。下書きを開いて確かめてください`
  const draftOnly = '下書きとして保存しました（まだ回覧していません）'
  const failedText = '回覧の作成に失敗しました'
  const unknownText =
    '回覧を作成できたか確認できませんでした。送り直すと二重になることがあるため、先に一覧を確かめてください。'
  async function close(w: VueWrapper) {
    await w.setProps({ visible: false })
    await flushPromises()
  }
  function expectNoNotice() {
    expect(m.showWarn).not.toHaveBeenCalled()
    expect(m.showInfo).not.toHaveBeenCalled()
  }

  it('未登録の添付が残るまま閉じたら、件数つきの警告を1回出す', async () => {
    m.put.mockRejectedValue(serverError(500))
    const w = await openWithFailure('a.pdf', 'b.pdf')
    await click(w, 'circulation-create-close')
    await close(w)
    expect(m.showWarn).toHaveBeenCalledExactlyOnceWith(unattached(2))
    expect(m.showInfo).not.toHaveBeenCalled()
  })

  it('送信中に閉じても、件数つきの警告を出す', async () => {
    m.presign.mockReturnValueOnce(new Promise(() => {}))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await click(w, 'circulation-create-submit')
    await close(w)
    expect(m.showWarn).toHaveBeenCalledExactlyOnceWith(unattached(1))
  })

  it('未登録が0件で配布開始前に閉じたら、下書き保存を知らせる', async () => {
    m.activate.mockRejectedValue(serverError(500))
    m.detail.mockResolvedValue({ data: { status: 'DRAFT' } })
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await close(w)
    expect(m.showInfo).toHaveBeenCalledExactlyOnceWith(draftOnly)
    expect(m.showWarn).not.toHaveBeenCalled()
  })

  it('配布開始の応答待ちに閉じたときは、下書きとは知らせない', async () => {
    const pending = deferred<undefined>()
    m.activate.mockReturnValueOnce(pending.promise)
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await close(w)
    expectNoNotice()
    pending.resolve(undefined)
    await flushPromises()
    expectNoNotice()
    expect(m.showSuccess).toHaveBeenCalledOnce()
  })

  it.each([
    [2, ['a.pdf', 'b.pdf']],
    [0, []],
  ] as const)('作成の応答待ちに閉じ、後で下書きができたら知らせる（添付%s件）', async (n, names) => {
    const pending = deferred<{ data: { id: number } }>()
    m.create.mockReturnValue(pending.promise)
    const w = await open()
    await fill(w)
    if (names.length > 0) await choose(w, ...names.map((name) => file(name)))
    await click(w, 'circulation-create-submit')
    await close(w)
    expectNoNotice()
    pending.resolve({ data: { id: 77 } })
    await flushPromises()
    if (n > 0) expect(m.showWarn).toHaveBeenCalledExactlyOnceWith(unattached(n))
    else expect(m.showInfo).toHaveBeenCalledExactlyOnceWith(draftOnly)
  })

  it.each([
    [400, 'failed'],
    [503, 'unknown'],
  ])('閉じた後で作成の失敗（%s）が分かったら知らせる', async (status, kind) => {
    const message = kind === 'failed' ? failedText : unknownText
    const pending = deferred<{ data: { id: number } }>()
    m.create.mockReturnValue(pending.promise)
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await close(w)
    pending.reject(serverError(status))
    await flushPromises()
    expect(m.showError).toHaveBeenCalledExactlyOnceWith(message)
    expectNoNotice()
  })

  it('下書きができていなければ、閉じても何も知らせない', async () => {
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    await close(w)
    expectNoNotice()
  })
})

describe('F5: 高さの低い画面では全体を1つのスクロールにし、新しい案内を見える位置にする', () => {
  const scroll = vi.fn()
  let short = true
  beforeEach(() => {
    short = true
    scroll.mockReset()
    HTMLElement.prototype.scrollIntoView = scroll
    vi.spyOn(window, 'matchMedia').mockImplementation(
      (query: string) => ({ matches: short && query === '(max-height: 500px)' }) as MediaQueryList,
    )
  })
  afterEach(() => vi.restoreAllMocks())

  it('案内の高さ制限は、低い画面では外す', async () => {
    const w = await open()
    expect(tid(w, 'circulation-notices').classes()).toEqual(
      expect.arrayContaining(['[@media(max-height:500px)]:max-h-none', '[@media(max-height:500px)]:overflow-visible']),
    )
  })

  it('入力の不足の増減ではスクロールせず、新しい失敗の案内でスクロールする', async () => {
    m.put.mockRejectedValue(serverError(500))
    const w = await open()
    await fill(w)
    await choose(w, file('a.pdf'))
    expect(scroll).not.toHaveBeenCalled()
    await click(w, 'circulation-create-submit')
    expect(scroll).toHaveBeenCalledWith({ block: 'nearest' })
  })

  it('断ったファイルの案内でもスクロールする', async () => {
    const w = await open()
    await choose(w, file('b.zip', 'application/zip'))
    await flushPromises()
    expect(scroll).toHaveBeenCalledWith({ block: 'nearest' })
  })

  it('通常の高さではスクロールしない', async () => {
    short = false
    const w = await open()
    await choose(w, file('b.zip', 'application/zip'))
    await flushPromises()
    expect(scroll).not.toHaveBeenCalled()
  })
})

describe('追補: 閉じた後に、開始も作成もできていないと分かった場合', () => {
  const draftOnly = '下書きとして保存しました（まだ回覧していません）'
  const stalledText = '下書きは保存済みですが、回覧を開始できませんでした。'

  /** 配布開始の応答待ちで閉じてから、開始の失敗を返す。 */
  async function failAfterClose() {
    const pending = deferred<undefined>()
    m.activate.mockReturnValueOnce(pending.promise)
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await w.setProps({ visible: false })
    const before = w.emitted('draftSaved')?.length ?? 0
    pending.reject(serverError(500))
    await flushPromises()
    return { w, added: (w.emitted('draftSaved')?.length ?? 0) - before }
  }

  it('取り直して DRAFT なら、下書き保存を知らせる', async () => {
    m.detail.mockResolvedValue({ data: { status: 'DRAFT' } })
    const { added } = await failAfterClose()
    expect(added).toBe(1)
    expect(m.showInfo).toHaveBeenCalledExactlyOnceWith(draftOnly)
    expect(m.showWarn).not.toHaveBeenCalled()
  })

  it('取り直しも失敗したら、開始できなかったことを警告する', async () => {
    m.detail.mockRejectedValue(serverError(500))
    const { added } = await failAfterClose()
    expect(added).toBe(1)
    expect(m.showWarn).toHaveBeenCalledExactlyOnceWith(stalledText)
    expect(m.showInfo).not.toHaveBeenCalled()
  })

  it('ほかの状態なら、一覧の取り直しだけを頼む', async () => {
    m.detail.mockResolvedValue({ data: { status: 'CANCELLED' } })
    const { added } = await failAfterClose()
    expect(added).toBe(1)
    expect(m.showInfo).not.toHaveBeenCalled()
    expect(m.showWarn).not.toHaveBeenCalled()
  })

  it.each(['成功', '失敗'])('作成要求の前に閉じたら（数値IDの取得が%s）、作成できなかったと1回知らせる', async (outcome) => {
    const pending = deferred<{ data: { id: number } }>()
    m.getTeam.mockReturnValueOnce(pending.promise)
    const w = await open()
    await fill(w)
    await click(w, 'circulation-create-submit')
    await w.setProps({ visible: false })
    if (outcome === '成功') pending.resolve({ data: { id: 12 } })
    else pending.reject(serverError(500))
    await flushPromises()
    expect(m.create).not.toHaveBeenCalled()
    expect(m.showError).toHaveBeenCalledExactlyOnceWith('回覧の作成に失敗しました')
  })
})
