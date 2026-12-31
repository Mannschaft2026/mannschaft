// @vitest-environment happy-dom
/**
 * 試練: 「今やること」の回覧で、本文と添付を読んでから押印できるようにする（CMP-261228-2324）。
 *
 * useApi だけを差し替え、useCirculationApi は実物を通して呼び出し先まで固定する。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationConfirmModal from '~/components/dashboard/CirculationConfirmModal.vue'

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  detail: vi.fn(),
  attachments: vi.fn(),
  recipients: vi.fn(),
  download: vi.fn(),
  stamp: vi.fn(),
  skip: vi.fn(),
  getSeals: vi.fn(),
  showError: vi.fn(),
  showSuccess: vi.fn(),
  t: (key: string, value?: unknown) => {
    if (value === undefined) return key
    return `${key}:${typeof value === 'object' && value !== null ? Object.values(value).join(',') : String(value)}`
  },
}))

mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useSealApi', () => () => ({ getSeals: mocks.getSeals }))
mockNuxtImport('useNotification', () => () => ({
  showError: mocks.showError,
  showSuccess: mocks.showSuccess,
}))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 42 } }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string | null) => v ?? '' }))
mockNuxtImport('useI18n', () => () => ({ t: mocks.t, te: () => true }))

const SIGNED_URL = 'https://storage.invalid/circulation/a?X-Amz-Signature=secret'
const SEAL = { sealId: 11, userId: 42, variant: 'LAST_NAME', displayText: '山田', svgData: '<svg/>' }

const detailOf = (id: number, over: Record<string, unknown> = {}) => ({
  data: { id, title: `回覧${id}`, body: `本文${id}の1行目\n本文${id}の2行目`, status: 'ACTIVE', ...over },
})
const attachment = (id: number, name: string, documentId = 100) => ({
  id,
  documentId,
  fileKey: `circulation/${documentId}/key-${id}`,
  originalFilename: name,
  fileSize: 10,
  mimeType: 'application/pdf',
  createdAt: '2026-12-01T00:00:00',
})
const attachmentsOf = (...list: ReturnType<typeof attachment>[]) => ({ data: list })
const recipientsOf = (status = 'PENDING', userId = 42) => ({
  data: [{ id: 1, userId, status, stampedAt: null }],
})
const httpError = (status: number, code?: string) => ({
  statusCode: status,
  response: { status },
  data: code ? { error: { code } } : undefined,
})

function deferred<T = unknown>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

/** useApi への呼び出しを、経路ごとのモックへ振り分ける。知らない経路は失敗させる。 */
async function dispatch(url: string, options?: { method?: string, body?: unknown }) {
  const method = options?.method ?? 'GET'
  let m: RegExpMatchArray | null
  if (method === 'GET') {
    if ((m = url.match(/^\/api\/v1\/(teams|organizations)\/([^/]+)\/circulations\/(\d+)$/)))
      return mocks.detail(m[1], m[2], Number(m[3]))
    if ((m = url.match(/^\/api\/v1\/circulations\/(\d+)\/attachments$/))) return mocks.attachments(Number(m[1]))
    if ((m = url.match(/^\/api\/v1\/circulations\/(\d+)\/recipients$/))) return mocks.recipients(Number(m[1]))
    if ((m = url.match(/^\/api\/v1\/circulations\/(\d+)\/attachments\/(\d+)\/download-url$/)))
      return mocks.download(Number(m[1]), Number(m[2]))
  }
  if (method === 'POST') {
    if ((m = url.match(/^\/api\/v1\/circulations\/(\d+)\/stamp$/))) return mocks.stamp(Number(m[1]), options?.body)
    if ((m = url.match(/^\/api\/v1\/circulations\/(\d+)\/stamp\/skip$/))) return mocks.skip(Number(m[1]))
  }
  throw new Error(`想定外の呼び出し: ${method} ${url}`)
}

const DialogStub = defineComponent({
  name: 'Dialog',
  props: {
    visible: { type: Boolean, default: false },
    closable: { type: Boolean, default: true },
    closeOnEscape: { type: Boolean, default: true },
  },
  emits: ['update:visible'],
  template: '<div v-if="visible"><slot /><div><slot name="footer" /></div></div>',
})
const ButtonStub = defineComponent({
  name: 'Button',
  inheritAttrs: false,
  props: {
    label: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
  },
  emits: ['click'],
  template:
    '<button type="button" v-bind="$attrs" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}<slot /></button>',
})

const item = (id = 100) => ({ id: String(id), title: `回覧${id}`, circulatedAt: '', deadline: null })
const BASE_URL = '/api/v1/circulations/100'

let wrapper: VueWrapper | undefined
let clicks: Array<{ href: string, target: string }> = []

async function mountModal(props: Record<string, unknown> = {}) {
  wrapper = mount(CirculationConfirmModal, {
    attachTo: document.body,
    props: { visible: true, item: item(), scopeType: 'TEAM' as const, scopeId: '1', ...props },
    global: {
      mocks: { $t: mocks.t },
      stubs: {
        Dialog: DialogStub,
        Button: ButtonStub,
        GuardedLink: { template: '<a><slot /></a>' },
        LoadingBounce: true,
      },
    },
  })
  await flushPromises()
  return wrapper
}

const tid = (w: VueWrapper, id: string) => w.find(`[data-testid="${id}"]`)
const STAMP = 'circulation-confirm-submit'
const SKIP = 'circulation-skip-self'
const BODY = 'circulation-confirm-body'
const RETRY = 'circulation-confirm-retry'
const STATE = 'circulation-confirm-state'
const NOT_FOUND = 'circulation-confirm-not-found'

/** 押せない = ボタンが無いか disabled。 */
const blocked = (w: VueWrapper, id: string) =>
  !tid(w, id).exists() || tid(w, id).attributes('disabled') !== undefined
const pressable = (w: VueWrapper, id: string) => !blocked(w, id)

/** 添付 1 件の保存ボタン（testid がボタン自体でも、外側の要素でもよい）。 */
function attachmentButton(w: VueWrapper, id: number) {
  const el = w.get(`[data-testid="circulation-confirm-attachment-${id}"]`)
  return el.element.tagName === 'BUTTON' ? el : el.get('button')
}

async function click(w: VueWrapper, id: string) {
  await w.get(`[data-testid="${id}"]`).trigger('click')
  await flushPromises()
}

const urls = () => mocks.api.mock.calls.map(c => c[0] as string)

beforeEach(() => {
  vi.clearAllMocks()
  clicks = []
  mocks.api.mockImplementation(dispatch)
  mocks.detail.mockImplementation(async (_t: string, _s: string, id: number) => detailOf(id))
  mocks.attachments.mockResolvedValue(attachmentsOf(attachment(1, '議事録.pdf'), attachment(2, '予算.xlsx')))
  mocks.recipients.mockResolvedValue(recipientsOf())
  mocks.download.mockResolvedValue({ data: { downloadUrl: SIGNED_URL, expiresInSeconds: 300 } })
  mocks.stamp.mockResolvedValue({ data: {} })
  mocks.skip.mockResolvedValue({ data: {} })
  mocks.getSeals.mockResolvedValue([SEAL])
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    clicks.push({ href: this.href, target: this.target })
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

describe('確認モーダル: 本文の表示', () => {
  it.each([
    ['TEAM', '1', '/api/v1/teams/1/circulations/100'],
    ['ORGANIZATION', 'org-slug', '/api/v1/organizations/org-slug/circulations/100'],
  ])('AC-1: %s の回覧は対応する経路から本体を取り、本文を改行を保って出す', async (scopeType, scopeId, url) => {
    const w = await mountModal({ scopeType, scopeId })

    expect(urls()).toContain(url)
    expect(urls()).toContain(`${BASE_URL}/attachments`)
    expect(urls()).toContain(`${BASE_URL}/recipients`)
    const body = w.get(`[data-testid="${BODY}"]`)
    expect(body.element.textContent).toContain('本文100の1行目\n本文100の2行目')
    expect(body.element.outerHTML).toContain('whitespace-pre')
  })
})

describe('確認モーダル: 添付', () => {
  it('AC-2: 件数と一覧を出し、押すと署名付き URL で同じタブの保存を始める', async () => {
    const w = await mountModal()

    expect(w.get('[data-testid="circulation-confirm-attachment-count"]').text()).toContain('2')
    const list = w.get('[data-testid="circulation-confirm-attachments"]')
    expect(list.text()).toContain('議事録.pdf')
    expect(list.text()).toContain('予算.xlsx')

    await attachmentButton(w, 1).trigger('click')
    await flushPromises()

    expect(urls()).toContain(`${BASE_URL}/attachments/1/download-url`)
    expect(clicks).toEqual([{ href: SIGNED_URL, target: '' }])
    expect(document.body.innerHTML).not.toContain('X-Amz-Signature')
  })

  it('AC-2: 添付が 0 件なら件数も添付欄も失敗表示も出さない', async () => {
    mocks.attachments.mockResolvedValue(attachmentsOf())
    const w = await mountModal()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(tid(w, 'circulation-confirm-attachment-count').exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-attachments').exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-attachments-error').exists()).toBe(false)
  })
})

describe('確認モーダル: 読み込み中は押印できない', () => {
  it('AC-3: 本体の取得中は押印・スキップできず、件数や添付名を出さず、添付とあて先をまだ取らない', async () => {
    const detail = deferred()
    mocks.detail.mockReturnValueOnce(detail.promise)
    const w = await mountModal()

    expect(tid(w, 'circulation-confirm-loading').exists()).toBe(true)
    expect(blocked(w, STAMP)).toBe(true)
    expect(blocked(w, SKIP)).toBe(true)
    expect(mocks.attachments).not.toHaveBeenCalled()
    expect(mocks.recipients).not.toHaveBeenCalled()
    expect(mocks.getSeals).toHaveBeenCalledTimes(1)
    expect(tid(w, 'circulation-confirm-attachment-count').exists()).toBe(false)

    detail.resolve(detailOf(100))
    await flushPromises()
    expect(pressable(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it.each([
    ['添付一覧', () => mocks.attachments, attachmentsOf()],
    ['あて先一覧', () => mocks.recipients, recipientsOf()],
  ])('AC-3: %s の取得中は押印・スキップできず、届いたら押せる', async (_name, target, response) => {
    const pending = deferred()
    target().mockReturnValueOnce(pending.promise)
    const w = await mountModal()

    expect(blocked(w, STAMP)).toBe(true)
    expect(blocked(w, SKIP)).toBe(true)

    pending.resolve(response)
    await flushPromises()
    expect(pressable(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it('AC-3: 本文と添付を表示してから押印し、今までどおり confirmed と閉じるを通知する', async () => {
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)

    await click(w, STAMP)

    expect(mocks.stamp).toHaveBeenCalledTimes(1)
    expect(mocks.stamp).toHaveBeenCalledWith(100, expect.objectContaining({ sealId: 11 }))
    expect(w.emitted('confirmed')).toHaveLength(1)
    expect(w.emitted('update:visible')?.at(-1)).toEqual([false])
  })

  it('AC-3: 押印中は ×・Esc・キャンセルで閉じられない', async () => {
    const stamping = deferred()
    mocks.stamp.mockReturnValueOnce(stamping.promise)
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)

    await click(w, STAMP)

    const dialog = w.findComponent(DialogStub)
    expect(dialog.props('closable')).toBe(false)
    expect(dialog.props('closeOnEscape')).toBe(false)
    const cancel = w.findAll('button').find(b => b.text() === 'button.cancel')
    expect(cancel?.attributes('disabled')).toBeDefined()
    dialog.vm.$emit('update:visible', false)
    await flushPromises()
    expect(w.emitted('update:visible')).toBeUndefined()

    stamping.resolve({ data: {} })
    await flushPromises()
    expect(w.emitted('confirmed')).toHaveLength(1)
    expect(w.emitted('update:visible')?.at(-1)).toEqual([false])
  })
})

describe('確認モーダル: 取得の失敗', () => {
  it('AC-4: 本体の取得に失敗したら理由と再試行を出して押せず、再試行で復帰する', async () => {
    mocks.detail.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()

    expect(w.get('[data-testid="circulation-confirm-error"]').text()).not.toBe('')
    expect(tid(w, RETRY).exists()).toBe(true)
    expect(tid(w, BODY).exists()).toBe(false)
    expect(tid(w, NOT_FOUND).exists()).toBe(false)
    expect(blocked(w, STAMP)).toBe(true)
    expect(blocked(w, SKIP)).toBe(true)
    expect(mocks.attachments).not.toHaveBeenCalled()

    await click(w, RETRY)

    expect(tid(w, 'circulation-confirm-error').exists()).toBe(false)
    expect(tid(w, BODY).exists()).toBe(true)
    expect(pressable(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it('AC-5: 添付一覧だけの失敗は本文を出したまま失敗と再試行を出し、押せない', async () => {
    mocks.attachments.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(w.get('[data-testid="circulation-confirm-attachments-error"]').text()).not.toBe('')
    expect(tid(w, 'circulation-confirm-attachment-count').exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-error').exists()).toBe(false)
    expect(blocked(w, STAMP)).toBe(true)
    expect(blocked(w, SKIP)).toBe(true)

    await click(w, RETRY)

    expect(tid(w, 'circulation-confirm-attachments-error').exists()).toBe(false)
    expect(w.text()).toContain('議事録.pdf')
    expect(pressable(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it('AC-7: あて先一覧の取得に失敗したら理由と再試行を出して押せず、再試行で復帰する', async () => {
    mocks.recipients.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(w.get('[data-testid="circulation-confirm-recipients-error"]').text()).not.toBe('')
    expect(blocked(w, STAMP)).toBe(true)
    expect(blocked(w, SKIP)).toBe(true)

    await click(w, RETRY)

    expect(tid(w, 'circulation-confirm-recipients-error').exists()).toBe(false)
    expect(pressable(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it.each([
    ['本体', () => mocks.detail],
    ['添付一覧', () => mocks.attachments],
    ['あて先一覧', () => mocks.recipients],
  ])('AC-6: %s が 404 なら見つからないと出し、本文・添付・押印・スキップを出さない', async (_name, target) => {
    target().mockRejectedValue(httpError(404, 'CIRCULATION_001'))
    const w = await mountModal()

    expect(w.get(`[data-testid="${NOT_FOUND}"]`).text()).not.toBe('')
    expect(tid(w, BODY).exists()).toBe(false)
    expect(w.text()).not.toContain('本文100')
    expect(w.text()).not.toContain('議事録.pdf')
    expect(tid(w, 'circulation-confirm-attachment-count').exists()).toBe(false)
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(tid(w, SKIP).exists()).toBe(false)
  })

  it('AC-6: 表示中から読めない回覧へ切り替えたら、前の本文と添付を残さない', async () => {
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)
    mocks.detail.mockRejectedValue(httpError(404, 'CIRCULATION_001'))

    await w.setProps({ item: item(101) })
    await flushPromises()

    expect(tid(w, NOT_FOUND).exists()).toBe(true)
    expect(w.text()).not.toContain('本文100')
    expect(w.text()).not.toContain('議事録.pdf')
  })
})

describe('確認モーダル: 押印できない状態', () => {
  it.each(['CANCELLED', 'COMPLETED', 'DRAFT'])(
    'AC-7: 回覧が %s なら状態を示し、本文と添付は出して押印・スキップを出さない',
    async (status) => {
      mocks.detail.mockResolvedValue(detailOf(100, { status }))
      const w = await mountModal()

      expect(w.get(`[data-testid="${STATE}"]`).text()).not.toBe('')
      expect(tid(w, BODY).exists()).toBe(true)
      expect(w.text()).toContain('議事録.pdf')
      expect(tid(w, STAMP).exists()).toBe(false)
      expect(tid(w, SKIP).exists()).toBe(false)
    },
  )

  it.each(['STAMPED', 'SKIPPED', 'REJECTED'])(
    'AC-7: 本人が %s なら対応済みと示し、押印・スキップを出さない',
    async (status) => {
      mocks.recipients.mockResolvedValue(recipientsOf(status))
      const w = await mountModal()

      expect(w.get(`[data-testid="${STATE}"]`).text()).not.toBe('')
      expect(tid(w, BODY).exists()).toBe(true)
      expect(tid(w, STAMP).exists()).toBe(false)
      expect(tid(w, SKIP).exists()).toBe(false)
    },
  )

  it('AC-7: 本人があて先でなければ押印・スキップを出さない', async () => {
    mocks.recipients.mockResolvedValue(recipientsOf('PENDING', 7))
    const w = await mountModal()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(tid(w, SKIP).exists()).toBe(false)
  })
})

describe('確認モーダル: 古い応答', () => {
  it('AC-8: 別の回覧へ切り替えた後に届いた前の本体は反映しない', async () => {
    const first = deferred()
    mocks.detail.mockReturnValueOnce(first.promise)
    mocks.attachments.mockImplementation(async (id: number) => attachmentsOf(attachment(1, `添付${id}.pdf`, id)))
    const w = await mountModal()

    await w.setProps({ item: item(101) })
    await flushPromises()
    first.resolve(detailOf(100))
    await flushPromises()

    expect(w.get(`[data-testid="${BODY}"]`).text()).toContain('本文101')
    expect(w.text()).not.toContain('本文100')
    expect(w.text()).toContain('添付101.pdf')
    expect(w.text()).not.toContain('添付100.pdf')
  })

  it('AC-8: 閉じて開き直した後に届いた前の添付とあて先で上書きしない', async () => {
    const attachments = deferred()
    const recipients = deferred()
    mocks.attachments.mockReturnValueOnce(attachments.promise)
    mocks.recipients.mockReturnValueOnce(recipients.promise)
    const w = await mountModal()

    await w.setProps({ visible: false })
    mocks.attachments.mockResolvedValue(attachmentsOf(attachment(3, '新しい添付.pdf')))
    mocks.recipients.mockResolvedValue(recipientsOf('STAMPED'))
    await w.setProps({ visible: true })
    await flushPromises()
    attachments.resolve(attachmentsOf(attachment(1, '古い添付.pdf')))
    recipients.resolve(recipientsOf('PENDING'))
    await flushPromises()

    expect(w.text()).toContain('新しい添付.pdf')
    expect(w.text()).not.toContain('古い添付.pdf')
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(tid(w, SKIP).exists()).toBe(false)
  })

  it.each([
    ['閉じた後', { visible: false }],
    ['別の回覧へ切り替えた後', { item: item(101) }],
  ])('AC-8: %s に届いた保存用 URL では保存を始めず、通知も出さない', async (_name, props) => {
    const pending = deferred()
    mocks.download.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await attachmentButton(w, 1).trigger('click')

    await w.setProps(props)
    await flushPromises()
    pending.resolve({ data: { downloadUrl: SIGNED_URL, expiresInSeconds: 300 } })
    await flushPromises()

    expect(mocks.download).toHaveBeenCalledTimes(1)
    expect(clicks).toEqual([])
    expect(mocks.showError).not.toHaveBeenCalled()
  })
})

describe('確認モーダル: 保存の二重押しと失敗', () => {
  it('AC-9: 同じ添付を続けて押しても URL は1回だけ取り、失敗は1回だけ知らせる', async () => {
    const pending = deferred()
    mocks.download.mockReturnValueOnce(pending.promise)
    const w = await mountModal()

    await attachmentButton(w, 1).trigger('click')
    await attachmentButton(w, 1).trigger('click')
    expect(mocks.download).toHaveBeenCalledTimes(1)
    pending.reject(httpError(403))
    await flushPromises()

    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect(clicks).toEqual([])
  })
})

describe('確認モーダル: 印鑑が使えないとき', () => {
  it.each([
    ['0 件', () => mocks.getSeals.mockResolvedValue([])],
    ['取得失敗', () => mocks.getSeals.mockRejectedValue(httpError(500))],
  ])('AC-10: 印鑑が %s でも本文と添付は読め、スキップできる', async (_name, arrange) => {
    arrange()
    const w = await mountModal()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(w.text()).toContain('議事録.pdf')
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(pressable(w, SKIP)).toBe(true)

    await click(w, SKIP)
    await click(w, 'circulation-skip-confirm')
    expect(mocks.skip).toHaveBeenCalledWith(100)
    expect(w.emitted('confirmed')).toHaveLength(1)
  })
})

describe('確認モーダル: キーボード操作とフォーカス', () => {
  it('AC-12: 添付の保存・再試行・押印は button 要素でフォーカスできる', async () => {
    mocks.attachments.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()
    const retry = w.get(`[data-testid="${RETRY}"]`).element as HTMLButtonElement
    expect(retry.tagName).toBe('BUTTON')
    retry.focus()
    expect(document.activeElement).toBe(retry)

    await click(w, RETRY)

    for (const el of [attachmentButton(w, 1).element, w.get(`[data-testid="${STAMP}"]`).element]) {
      expect(el.tagName).toBe('BUTTON')
      expect(el.getAttribute('tabindex')).not.toBe('-1')
      ;(el as HTMLButtonElement).focus()
      expect(document.activeElement).toBe(el)
    }
  })

  it('AC-12: 読み込みが終わっても、操作中のボタンからフォーカスが外れない', async () => {
    const detail = deferred()
    mocks.detail.mockReturnValueOnce(detail.promise)
    const w = await mountModal()
    expect(tid(w, 'circulation-confirm-loading').exists()).toBe(true)
    const cancel = w.findAll('button').find(b => b.text() === 'button.cancel')!.element as HTMLButtonElement
    cancel.focus()
    expect(document.activeElement).toBe(cancel)

    detail.resolve(detailOf(100))
    await flushPromises()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(document.activeElement).toBe(cancel)
  })

  it('AC-12: 再試行が成功して再試行ボタンが消えても、フォーカスがモーダル内に残る', async () => {
    mocks.attachments.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()
    ;(w.get(`[data-testid="${RETRY}"]`).element as HTMLButtonElement).focus()

    await click(w, RETRY)

    expect(tid(w, RETRY).exists()).toBe(false)
    expect(document.activeElement).not.toBe(document.body)
    expect(w.element.parentElement?.contains(document.activeElement)).toBe(true)
  })
})

describe('確認モーダル: 押印・スキップが拒否されたとき', () => {
  async function expectRefused(w: VueWrapper) {
    expect(w.emitted('confirmed')).toBeUndefined()
    expect(mocks.showSuccess).not.toHaveBeenCalled()
    expect(mocks.showError.mock.calls.length + (tid(w, STATE).exists() ? 1 : 0)).toBeGreaterThan(0)
  }

  it('AC-13: 取り消されていて押印が拒否されたら、取り直して状態を示し、押印・スキップを出さない', async () => {
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)
    mocks.stamp.mockRejectedValueOnce(httpError(409, 'CIRCULATION_005'))
    mocks.detail.mockResolvedValue(detailOf(100, { status: 'CANCELLED' }))

    await click(w, STAMP)

    await expectRefused(w)
    expect(mocks.detail).toHaveBeenCalledTimes(2)
    expect(tid(w, STATE).exists()).toBe(true)
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(tid(w, SKIP).exists()).toBe(false)
  })

  it('AC-13: 対応済みでスキップが拒否されたら、取り直して操作を出さない', async () => {
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)
    mocks.skip.mockRejectedValueOnce(httpError(409, 'CIRCULATION_006'))
    mocks.recipients.mockResolvedValue(recipientsOf('STAMPED'))

    await click(w, SKIP)
    await click(w, 'circulation-skip-confirm')

    await expectRefused(w)
    expect(mocks.recipients).toHaveBeenCalledTimes(2)
    expect(tid(w, STATE).exists()).toBe(true)
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(tid(w, SKIP).exists()).toBe(false)
    expect(tid(w, 'circulation-skip-confirm').exists()).toBe(false)
  })

  it('AC-13: 順番待ちで押印が拒否されたら、理由を出して押印だけ不可にし、スキップは残す', async () => {
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)
    mocks.stamp.mockRejectedValueOnce(httpError(409, 'CIRCULATION_008'))

    await click(w, STAMP)

    await expectRefused(w)
    // 取り直す対象(本体かあて先か)は問わない。
    expect(mocks.detail.mock.calls.length + mocks.recipients.mock.calls.length).toBeGreaterThan(2)
    expect(tid(w, STATE).exists()).toBe(true)
    expect(blocked(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it('AC-13: 読めなくなって押印が拒否されたら、見つからない表示にする', async () => {
    const w = await mountModal()
    expect(tid(w, BODY).exists()).toBe(true)
    mocks.stamp.mockRejectedValueOnce(httpError(404, 'CIRCULATION_001'))
    mocks.detail.mockRejectedValue(httpError(404, 'CIRCULATION_001'))

    await click(w, STAMP)

    expect(w.emitted('confirmed')).toBeUndefined()
    expect(tid(w, NOT_FOUND).exists()).toBe(true)
    expect(tid(w, STAMP).exists()).toBe(false)
    expect(tid(w, SKIP).exists()).toBe(false)
  })
})

describe('確認モーダル: 取得の回数', () => {
  it('AC-14: 1回の表示で印鑑・本体・添付・あて先を1回ずつ取り、保存用 URL は押すまで取らない', async () => {
    const w = await mountModal()

    expect(mocks.getSeals).toHaveBeenCalledTimes(1)
    expect(mocks.detail).toHaveBeenCalledTimes(1)
    expect(mocks.attachments).toHaveBeenCalledTimes(1)
    expect(mocks.recipients).toHaveBeenCalledTimes(1)
    expect(mocks.download).not.toHaveBeenCalled()

    await attachmentButton(w, 2).trigger('click')
    await flushPromises()
    expect(mocks.download).toHaveBeenCalledTimes(1)
    expect(mocks.download).toHaveBeenCalledWith(100, 2)
  })

  it.each([
    ['本体', () => mocks.detail, detailOf(100)],
    ['添付一覧', () => mocks.attachments, attachmentsOf()],
    ['あて先一覧', () => mocks.recipients, recipientsOf()],
  ])('AC-14: %s の再試行を連打しても重複して取らない', async (_name, target, response) => {
    const pending = deferred()
    target().mockRejectedValueOnce(httpError(500)).mockReturnValueOnce(pending.promise)
    const w = await mountModal()

    await w.get(`[data-testid="${RETRY}"]`).trigger('click')
    const again = tid(w, RETRY)
    if (again.exists()) await again.trigger('click')

    expect(target()).toHaveBeenCalledTimes(2)
    pending.resolve(response)
    await flushPromises()
    expect(pressable(w, STAMP)).toBe(true)
  })
})

describe('確認モーダル: 回覧日と締切', () => {
  const CIRCULATED = 'swipeWidgets.actionRequired.circulationModal.circulatedAt'
  const DEADLINE = 'swipeWidgets.actionRequired.circulationModal.deadline'
  const fromDetail = { createdAt: '2026-11-02T09:00:00', dueDate: '2026-11-30' }

  it('AC-15: 入口が回覧日を渡さなくても、本体の回覧日と締切を出す', async () => {
    mocks.detail.mockResolvedValue(detailOf(100, fromDetail))
    const w = await mountModal()

    expect(w.text()).toContain('2026-11-02T09:00:00')
    expect(w.text()).toContain('2026-11-30')
  })

  it('AC-15: 読み込み前は item の値を使い、読み込み後は本体の値を優先する', async () => {
    const detail = deferred()
    mocks.detail.mockReturnValueOnce(detail.promise)
    const w = await mountModal({
      item: { ...item(), circulatedAt: 'item-circulated', deadline: 'item-deadline' },
    })
    expect(w.text()).toContain('item-circulated')
    expect(w.text()).toContain('item-deadline')

    detail.resolve(detailOf(100, fromDetail))
    await flushPromises()

    expect(w.text()).toContain('2026-11-02T09:00:00')
    expect(w.text()).toContain('2026-11-30')
    expect(w.text()).not.toContain('item-circulated')
    expect(w.text()).not.toContain('item-deadline')
  })

  it('AC-15: 値がどちらにも無ければラベルごと出さない', async () => {
    mocks.detail.mockResolvedValue(detailOf(100, { createdAt: null, dueDate: null }))
    const w = await mountModal()

    expect(w.text()).not.toContain(CIRCULATED)
    expect(w.text()).not.toContain(DEADLINE)
  })
})
