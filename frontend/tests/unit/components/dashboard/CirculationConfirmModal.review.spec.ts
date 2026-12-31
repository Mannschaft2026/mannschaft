// @vitest-environment happy-dom
/**
 * 試練: 回覧の確認モーダルの検分指摘（CMP-261228-2324）。
 */
import { readFileSync } from 'node:fs'
import { resolve as resolvePath } from 'node:path'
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
  template: '<div v-if="visible"><div data-testid="stub-content"><slot /></div><div data-testid="stub-footer"><slot name="footer" /></div></div>',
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

async function click(w: VueWrapper, id: string) {
  await w.get(`[data-testid="${id}"]`).trigger('click')
  await flushPromises()
}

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

const NOT_FOUND_TEXT = 'circulation.detail.not_found'
const WAITING = 'swipeWidgets.actionRequired.circulationModal.waitingTurn'
const STAMP_ERROR = 'swipeWidgets.actionRequired.circulationModal.stampError'

describe('指摘1: 404 は終端', () => {
  function expectOnlyNotFound(w: VueWrapper) {
    expect(tid(w, NOT_FOUND).exists()).toBe(true)
    expect(tid(w, RETRY).exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-error').exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-attachments-error').exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-recipients-error').exists()).toBe(false)
    expect(tid(w, 'circulation-confirm-loading').exists()).toBe(false)
    expect(tid(w, BODY).exists()).toBe(false)
  }

  it('本体の失敗を再試行して 404 なら、失敗表示も再試行も残さない', async () => {
    mocks.detail
      .mockRejectedValueOnce(httpError(500))
      .mockRejectedValue(httpError(404, 'CIRCULATION_001'))
    const w = await mountModal()
    await click(w, RETRY)

    expectOnlyNotFound(w)
    expect(mocks.detail).toHaveBeenCalledTimes(2)
  })

  it.each([
    ['添付一覧が 404 の後にあて先が失敗', () => mocks.attachments, () => mocks.recipients],
    ['あて先が 404 の後に添付一覧が失敗', () => mocks.recipients, () => mocks.attachments],
  ])('%s しても、失敗表示と再試行を出さない', async (_name, gone, late) => {
    const pending = deferred()
    gone().mockRejectedValueOnce(httpError(404, 'CIRCULATION_001'))
    late().mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    pending.reject(httpError(500))
    await flushPromises()

    expectOnlyNotFound(w)
  })

  it('添付一覧の失敗を出した後に、再試行で 404 になれば再試行を残さない', async () => {
    mocks.attachments
      .mockRejectedValueOnce(httpError(500))
      .mockRejectedValue(httpError(404, 'CIRCULATION_001'))
    const w = await mountModal()
    await click(w, RETRY)

    expectOnlyNotFound(w)
  })
})

describe('指摘2: 印鑑は表示中の回覧の取得分だけを使う', () => {
  it('前の回覧の印鑑取得が後から失敗しても、今の回覧の押印に影響しない', async () => {
    const first = deferred()
    mocks.getSeals.mockReturnValueOnce(first.promise).mockResolvedValue([{ ...SEAL, sealId: 22 }])
    const w = await mountModal()
    await w.setProps({ item: item(101) })
    await flushPromises()
    first.reject(httpError(500))
    await flushPromises()

    expect(tid(w, 'circulation-seal-load-error').exists()).toBe(false)
    await click(w, STAMP)
    expect(mocks.stamp).toHaveBeenCalledWith(101, expect.objectContaining({ sealId: 22 }))
  })

  it('前の回覧の印鑑取得が後から成功しても、今の印鑑を上書きしない', async () => {
    const first = deferred()
    mocks.getSeals.mockReturnValueOnce(first.promise).mockResolvedValue([{ ...SEAL, sealId: 22 }])
    const w = await mountModal()
    await w.setProps({ item: item(101) })
    await flushPromises()
    first.resolve([{ ...SEAL, sealId: 33 }])
    await flushPromises()

    await click(w, STAMP)
    expect(mocks.stamp).toHaveBeenCalledWith(101, expect.objectContaining({ sealId: 22 }))
  })

  it('次の回覧の印鑑を取得し終えるまで前の印鑑で押印できず、スキップはできる', async () => {
    const second = deferred()
    mocks.getSeals.mockResolvedValueOnce([{ ...SEAL, sealId: 33 }]).mockReturnValueOnce(second.promise)
    const w = await mountModal()
    await w.setProps({ item: item(101) })
    await flushPromises()

    expect(tid(w, BODY).exists()).toBe(true)
    expect(blocked(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)

    second.resolve([{ ...SEAL, sealId: 44 }])
    await flushPromises()
    await click(w, STAMP)
    expect(mocks.stamp).toHaveBeenCalledTimes(1)
    expect(mocks.stamp).toHaveBeenCalledWith(101, expect.objectContaining({ sealId: 44 }))
  })
})

describe('指摘3: スキップ確認のフォーカスと読み上げ', () => {
  const focused = () => document.activeElement?.getAttribute('data-testid')

  it('確認を開くと取り消しへ、取り消すと元のスキップボタンへフォーカスが移る', async () => {
    const w = await mountModal()
    ;(w.get(`[data-testid="${SKIP}"]`).element as HTMLButtonElement).focus()

    await click(w, SKIP)
    expect(focused()).toBe('circulation-skip-cancel')

    await click(w, 'circulation-skip-cancel')
    expect(focused()).toBe(SKIP)
    expect(mocks.skip).not.toHaveBeenCalled()
  })

  it('確認文を footer に出し、確認の2つのボタンに aria-describedby で結ぶ', async () => {
    const w = await mountModal()
    await click(w, SKIP)

    const message = w.get('[data-testid="stub-footer"] [data-testid="circulation-skip-message"]')
    expect(message.text()).toBe('circulation.detail.skip.confirm_self')
    const id = message.attributes('id')
    expect(id).toBeTruthy()
    for (const button of ['circulation-skip-cancel', 'circulation-skip-confirm']) {
      expect(w.get(`[data-testid="${button}"]`).attributes('aria-describedby')).toBe(id)
    }
  })
})

describe('指摘4: 404 は題名と案内だけ', () => {
  it('回覧日・締切・添付件数を出さず、題名は残す', async () => {
    mocks.recipients.mockRejectedValue(httpError(404, 'CIRCULATION_001'))
    mocks.detail.mockResolvedValue(detailOf(100, { createdAt: '2026-11-02', dueDate: '2026-11-30' }))
    const w = await mountModal({
      item: { ...item(), circulatedAt: 'item-circulated', deadline: 'item-deadline' },
    })

    expect(w.text()).toContain('回覧100')
    expect(w.text()).toContain(NOT_FOUND_TEXT)
    for (const hidden of ['item-circulated', 'item-deadline', 'circulationModal.circulatedAt',
      'circulationModal.deadline', 'attachmentCount']) {
      expect(w.text()).not.toContain(hidden)
    }
  })
})

describe('指摘5: 順番待ちの通知は画面内だけ', () => {
  async function refuseOutOfTurn(arrange: () => void = () => {}) {
    const w = await mountModal()
    mocks.stamp.mockRejectedValueOnce(httpError(409, 'CIRCULATION_008'))
    arrange()
    await click(w, STAMP)
    return w
  }

  it('画面内の案内を1つ出し、トーストは出さない', async () => {
    const w = await refuseOutOfTurn()

    expect(w.findAll(`[data-testid="${STATE}"]`)).toHaveLength(1)
    expect(w.get(`[data-testid="${STATE}"]`).text()).toBe(WAITING)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it.each([
    ['本体', () => mocks.detail],
    ['添付一覧', () => mocks.attachments],
    ['あて先一覧', () => mocks.recipients],
  ])('取り直しで%sが失敗しても、理由を画面内に残す', async (_name, target) => {
    const w = await refuseOutOfTurn(() => target().mockRejectedValueOnce(httpError(500)))

    expect(w.get(`[data-testid="${STATE}"]`).text()).toBe(WAITING)
    expect(tid(w, RETRY).exists()).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('取り直しが 404 なら、見つからない表示にして押印の失敗を1回だけ知らせる', async () => {
    const w = await refuseOutOfTurn(() =>
      mocks.detail.mockRejectedValue(httpError(404, 'CIRCULATION_001')))

    expect(tid(w, NOT_FOUND).exists()).toBe(true)
    expect(tid(w, STATE).exists()).toBe(false)
    expect(mocks.showError.mock.calls).toEqual([[STAMP_ERROR]])
  })

  it('送信中に別の回覧へ切り替わっていたら、理由をトーストで1回だけ知らせる', async () => {
    const pending = deferred()
    mocks.stamp.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await click(w, STAMP)
    await w.setProps({ item: item(101) })
    await flushPromises()
    pending.reject(httpError(409, 'CIRCULATION_008'))
    await flushPromises()

    expect(tid(w, STATE).exists()).toBe(false)
    expect(mocks.showError.mock.calls).toEqual([[WAITING]])
  })
})

describe('指摘6: スペイン語は親称にそろえる', () => {
  it('確認モーダルの追加文言に敬称を使わない', () => {
    const es = JSON.parse(readFileSync(resolvePath(process.cwd(), 'app/locales/es/dashboard.json'), 'utf-8'))
    const m = es.swipeWidgets.actionRequired.circulationModal
    for (const text of [m.notActive, m.alreadyHandled, m.waitingTurn]) {
      expect(text).not.toMatch(/\b(su|sus|puede|ha)\b/i)
    }
    expect(m.waitingTurn).toContain('tu turno')
    expect(m.alreadyHandled).toContain('has respondido')
    expect(m.notActive).toContain('puedes')
    expect(m.noSealMessage).toContain('Configura un sello')
  })
})

describe('再検分1: 取得中に 404 へ変わってもフォーカスを失わない', () => {
  async function loadingThenGone(focusTarget: (w: VueWrapper) => HTMLElement) {
    const pending = deferred()
    mocks.recipients.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    const el = focusTarget(w)
    el.focus()
    expect(document.activeElement).toBe(el)
    pending.reject(httpError(404, 'CIRCULATION_001'))
    await flushPromises()
    expect(tid(w, NOT_FOUND).exists()).toBe(true)
    return { w, el }
  }

  it('フォーカス中の添付ボタンが消えたら、モーダルの中へ戻す', async () => {
    const { w } = await loadingThenGone((w) => {
      const found = w.get('[data-testid="circulation-confirm-attachment-1"]')
      return (found.element.tagName === 'BUTTON' ? found : found.get('button')).element as HTMLElement
    })

    const active = document.activeElement
    expect(active).not.toBe(document.body)
    expect(active?.isConnected).toBe(true)
    expect(w.get('[data-testid="stub-content"]').element.contains(active)).toBe(true)
  })

  it('残っているボタンにあるフォーカスは奪わない', async () => {
    const { el } = await loadingThenGone(w =>
      w.findAll('button').find(b => b.text() === 'button.cancel')!.element as HTMLElement)

    expect(document.activeElement).toBe(el)
  })
})

describe('再検分2: 画面内に出した順番待ちの理由を、閉じた後にトーストで繰り返さない', () => {
  it.each([
    ['閉じる', { visible: false }],
    ['別の回覧へ切り替える', { item: item(101) }],
  ])('取り直し中に%s', async (_name, props) => {
    const w = await mountModal()
    mocks.stamp.mockRejectedValueOnce(httpError(409, 'CIRCULATION_008'))
    const reload = deferred()
    mocks.detail.mockReturnValueOnce(reload.promise)
    await click(w, STAMP)
    expect(w.get(`[data-testid="${STATE}"]`).text()).toBe(WAITING)

    await w.setProps(props)
    await flushPromises()
    reload.resolve(detailOf(100))
    await flushPromises()

    expect(mocks.showError).not.toHaveBeenCalled()
  })
})

describe('再検分3: 前の回覧の取り直し中に切り替えた先が 404 でも、前の回覧の通知を出さない', () => {
  it('閉じて別の回覧を開き、そちらが 404', async () => {
    const w = await mountModal()
    mocks.stamp.mockRejectedValueOnce(httpError(409, 'CIRCULATION_008'))
    const reload = deferred()
    mocks.detail.mockReturnValueOnce(reload.promise)
    await click(w, STAMP)

    await w.setProps({ visible: false })
    mocks.detail.mockRejectedValue(httpError(404, 'CIRCULATION_001'))
    await w.setProps({ visible: true, item: item(101) })
    await flushPromises()
    expect(tid(w, NOT_FOUND).exists()).toBe(true)
    reload.resolve(detailOf(100))
    await flushPromises()

    expect(mocks.showError).not.toHaveBeenCalled()
  })
})

describe('再検分4: 操作が拒否されても、通知の×にフォーカスを取られない', () => {
  /**
   * 実ブラウザの動きの模写。フォーカス中のボタンが disabled になる・消えると body に落ち、
   * そこへ挿入された Toast の×（autofocus）がフォーカスを取る。
   */
  function showToast() {
    const toast = document.createElement('div')
    toast.className = 'p-toast'
    const close = document.createElement('button')
    toast.append(close)
    document.body.append(toast)
    const active = document.activeElement
    const lost = !active || active === document.body || !active.isConnected
      || (active as HTMLButtonElement).disabled === true
    if (lost) close.focus()
    return close
  }

  const inModal = (w: VueWrapper) =>
    w.get('[data-testid="stub-content"]').element.contains(document.activeElement)

  /** キーボード・マウス（Chromium）の操作と同じく、ボタンにフォーカスを置いてから押す。 */
  async function press(w: VueWrapper, id: string) {
    ;(w.get(`[data-testid="${id}"]`).element as HTMLElement).focus()
    await click(w, id)
    // happy-dom は disabled になったボタンにフォーカスを残すので、実ブラウザと同じく body へ落とす。
    // disabled のままでは blur() が効かないため、いったん外して戻す。
    const active = document.activeElement as HTMLButtonElement | null
    if (active?.disabled) {
      active.disabled = false
      active.blur()
      active.disabled = true
    }
  }

  const operations = [
    ['押印', async (w: VueWrapper) => press(w, STAMP), () => mocks.stamp],
    ['スキップ', async (w: VueWrapper) => {
      await press(w, SKIP)
      await press(w, 'circulation-skip-confirm')
    }, () => mocks.skip],
  ] as const

  it.each(operations)('%sの拒否を画面が通知しても、フォーカスはモーダル内に残る', async (_name, run, target) => {
    mocks.showError.mockImplementation(() => showToast())
    target().mockRejectedValueOnce(httpError(409, 'CIRCULATION_002'))
    const w = await mountModal()
    await run(w)

    expect(mocks.showError).toHaveBeenCalledTimes(1)
    expect(inModal(w)).toBe(true)
  })

  it.each(operations)('%sの 429 を useApi が拒否の前に通知しても、フォーカスはモーダル内に残る', async (_name, run, target) => {
    const pending = deferred()
    target().mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await run(w)
    showToast()
    pending.reject(httpError(429))
    await flushPromises()

    expect(inModal(w)).toBe(true)
  })

  // useApi は 5xx の通知を 500ms まとめてから出すので、拒否の後に出る。
  it.each(operations)('%sの 500 の通知が取り直し中に遅れて出ても、フォーカスはモーダル内に残る', async (_name, run, target) => {
    const pending = deferred()
    target().mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await run(w)
    const reload = deferred()
    mocks.detail.mockReturnValueOnce(reload.promise)
    pending.reject(httpError(500))
    await flushPromises()
    showToast()
    reload.resolve(detailOf(100))
    await flushPromises()

    expect(inModal(w)).toBe(true)
  })

  it.each(operations)('%sの 500 の通知が取り直しの後に遅れて出ても、フォーカスはモーダル内に残る', async (_name, run, target) => {
    const pending = deferred()
    target().mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await run(w)
    pending.reject(httpError(500))
    await flushPromises()
    expect(mocks.detail).toHaveBeenCalledTimes(2)
    showToast()

    expect(inModal(w)).toBe(true)
  })

  it('再試行の 429 を先に通知されてもモーダル内に残り、出し直した再試行へ移る', async () => {
    mocks.detail.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()
    const pending = deferred()
    mocks.detail.mockReturnValueOnce(pending.promise)
    await press(w, RETRY)
    showToast()
    pending.reject(httpError(429))
    await flushPromises()

    expect(document.activeElement).toBe(tid(w, RETRY).element)
  })

  it.each(operations)('%sの送信中に利用者が通知へ移したフォーカスは奪わない', async (_name, run, target) => {
    const pending = deferred()
    target().mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await run(w)
    const close = showToast()
    close.focus()
    pending.reject(httpError(429))
    await flushPromises()

    expect(document.activeElement).toBe(close)
  })

  it('再試行中に利用者がほかへ移したフォーカスは奪わない', async () => {
    mocks.detail.mockRejectedValueOnce(httpError(500))
    const w = await mountModal()
    const pending = deferred()
    mocks.detail.mockReturnValueOnce(pending.promise)
    await press(w, RETRY)
    const close = showToast()
    close.focus()
    pending.reject(httpError(429))
    await flushPromises()

    expect(document.activeElement).toBe(close)
  })
})

const CM = 'swipeWidgets.actionRequired.circulationModal'
const notActiveText = (status: string) => `${CM}.notActive:circulation.status.${status}`
const handledText = (status: string) => `${CM}.alreadyHandled:circulation.recipient_status.${status}`
const stateText = (w: VueWrapper) => (tid(w, STATE).exists() ? tid(w, STATE).text() : null)
const footerLabels = (w: VueWrapper) =>
  w.get('[data-testid="stub-footer"]').findAll('button').map(b => b.text())

describe('探索1: 完了した回覧では、自分が済ませたことを先に伝える', () => {
  const completed = () => mocks.detail.mockResolvedValue(detailOf(100, { status: 'COMPLETED' }))

  it.each(['STAMPED', 'SKIPPED', 'REJECTED'])('COMPLETED で本人が %s なら対応済みと示す', async (status) => {
    completed()
    mocks.recipients.mockResolvedValue(recipientsOf(status))
    const w = await mountModal()

    expect(stateText(w)).toBe(handledText(status))
  })

  it('CANCELLED は本人が押印済みでも取消の案内を出す', async () => {
    mocks.detail.mockResolvedValue(detailOf(100, { status: 'CANCELLED' }))
    mocks.recipients.mockResolvedValue(recipientsOf('STAMPED'))
    const w = await mountModal()

    expect(stateText(w)).toBe(notActiveText('CANCELLED'))
  })

  it.each([
    ['本人が PENDING のまま', () => mocks.recipients.mockResolvedValue(recipientsOf())],
    ['本人の行が無い', () => mocks.recipients.mockResolvedValue(recipientsOf('STAMPED', 7))],
    ['あて先の取得に失敗した', () => mocks.recipients.mockRejectedValue(httpError(500))],
  ])('COMPLETED で%sなら完了の案内を出す', async (_name, arrange) => {
    completed()
    arrange()
    const w = await mountModal()

    expect(stateText(w)).toBe(notActiveText('COMPLETED'))
  })

  it('あて先の取得が終わるまで案内を出さず、終わったら対応済みを出す', async () => {
    completed()
    const pending = deferred()
    mocks.recipients.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    expect(stateText(w)).toBeNull()

    pending.resolve(recipientsOf('STAMPED'))
    await flushPromises()
    expect(stateText(w)).toBe(handledText('STAMPED'))
  })

  it('拒否後の取り直しでも、古い PENDING のあて先で完了の案内を先に出さない', async () => {
    const w = await mountModal()
    mocks.stamp.mockRejectedValueOnce(httpError(409, 'CIRCULATION_002'))
    completed()
    const pending = deferred()
    mocks.recipients.mockReturnValueOnce(pending.promise)
    await click(w, STAMP)
    expect(stateText(w)).toBeNull()

    pending.resolve(recipientsOf('STAMPED'))
    await flushPromises()
    expect(stateText(w)).toBe(handledText('STAMPED'))
  })
})

describe('探索2: 押印もスキップもできないとき、残るボタンは「閉じる」', () => {
  it.each([
    ['対応済み', () => mocks.recipients.mockResolvedValue(recipientsOf('STAMPED'))],
    ['取消', () => mocks.detail.mockResolvedValue(detailOf(100, { status: 'CANCELLED' }))],
    ['完了', () => mocks.detail.mockResolvedValue(detailOf(100, { status: 'COMPLETED' }))],
    ['見つからない', () => mocks.detail.mockRejectedValue(httpError(404, 'CIRCULATION_001'))],
    ['取得に失敗', () => mocks.detail.mockRejectedValue(httpError(500))],
  ])('%sなら「閉じる」で閉じられる', async (_name, arrange) => {
    arrange()
    const w = await mountModal()
    expect(footerLabels(w)).toEqual(['button.close'])

    await w.get('[data-testid="stub-footer"] button').trigger('click')
    expect(w.emitted('update:visible')).toEqual([[false]])
  })

  it('読み込み中は「キャンセル」のまま', async () => {
    mocks.detail.mockReturnValueOnce(deferred().promise)
    const w = await mountModal()

    expect(footerLabels(w)).toEqual(['button.cancel'])
  })

  it('添付一覧だけ取得中は「キャンセル」のままで、返ったら押印・スキップを出す', async () => {
    const pending = deferred()
    mocks.attachments.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    expect(mocks.recipients).toHaveBeenCalledTimes(1)
    expect(footerLabels(w)).toEqual(['button.cancel'])

    pending.resolve(attachmentsOf(attachment(1, '議事録.pdf')))
    await flushPromises()

    expect(footerLabels(w)).toContain('button.cancel')
    expect(footerLabels(w)).not.toContain('button.close')
    expect(pressable(w, STAMP)).toBe(true)
    expect(pressable(w, SKIP)).toBe(true)
  })

  it('押印・スキップを出せるときは「キャンセル」のまま', async () => {
    const w = await mountModal()

    expect(footerLabels(w)).toContain('button.cancel')
    expect(footerLabels(w)).not.toContain('button.close')
  })
})
