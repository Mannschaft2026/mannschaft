// @vitest-environment happy-dom
/**
 * CMP-261225-1536: 回覧詳細モーダルの添付ファイル（保存・一覧の取得失敗）。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationDetailModal from './CirculationDetailModal.vue'
import jaCirculation from '~/locales/ja/circulation.json'
import enCirculation from '~/locales/en/circulation.json'
import zhCirculation from '~/locales/zh/circulation.json'
import koCirculation from '~/locales/ko/circulation.json'
import esCirculation from '~/locales/es/circulation.json'
import deCirculation from '~/locales/de/circulation.json'

const mocks = vi.hoisted(() => ({
  getScopedCirculation: vi.fn(),
  getRecipients: vi.fn(),
  getComments: vi.fn(),
  getAttachments: vi.fn(),
  getCirculationAttachmentDownloadUrl: vi.fn(),
  stampDocument: vi.fn(),
  showError: vi.fn(),
  getTeamMembers: vi.fn(),
  getSeals: vi.fn(),
}))

mockNuxtImport('useCirculationApi', () => () => ({
  getScopedCirculation: mocks.getScopedCirculation,
  getRecipients: mocks.getRecipients,
  getComments: mocks.getComments,
  createComment: vi.fn(),
  getAttachments: mocks.getAttachments,
  getCirculationAttachmentDownloadUrl: mocks.getCirculationAttachmentDownloadUrl,
  stampDocument: mocks.stampDocument,
}))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: vi.fn() }))
mockNuxtImport('useSealApi', () => () => ({ getSeals: mocks.getSeals }))
mockNuxtImport('useNotification', () => () => ({
  showError: mocks.showError,
  showSuccess: vi.fn(),
}))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({
    getMembers: mocks.getTeamMembers,
    loading: ref(false),
  }),
}))

const detailResponse = (id: number) => ({
  data: { id, title: `回覧${id}`, status: 'ACTIVE', createdAt: '2026-12-01T00:00:00' },
})

const SIGNED_URL = 'https://storage.invalid/circulation/a?X-Amz-Signature=secret'
const urlResponse = (url = SIGNED_URL) => ({ data: { downloadUrl: url, expiresInSeconds: 300 } })
const attachment = (id: number, originalFilename: string | null) => ({
  id,
  documentId: 55,
  fileKey: `circulation/55/key-${id}`,
  originalFilename,
  fileSize: 10,
  mimeType: 'application/pdf',
  createdAt: '2026-12-01T00:00:00',
})

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

const DialogStub = defineComponent({
  props: { visible: { type: Boolean, default: false } },
  template: '<div v-if="visible" data-testid="dialog-root"><slot /></div>',
})
const ButtonStub = defineComponent({
  props: { label: { type: String, default: '' }, loading: { type: Boolean, default: false } },
  emits: ['click'],
  template:
    '<button type="button" :disabled="loading" @click="$emit(\'click\')">{{ label }}</button>',
})

const messages = {
  ja: jaCirculation,
  en: enCirculation,
  zh: zhCirculation,
  ko: koCirculation,
  es: esCirculation,
  de: deCirculation,
}

let wrapper: VueWrapper | undefined
let clicks: Array<{ href: string; target: string }> = []

async function mountModal(locale: keyof typeof messages = 'ja') {
  wrapper = mount(CirculationDetailModal, {
    attachTo: document.body,
    props: { documentId: 55, scopeType: 'team', scopeId: '5', scopeSlug: 'team-a', visible: true },
    global: {
      plugins: [
        createI18n({ legacy: false, locale, missingWarn: false, fallbackWarn: false, messages }),
      ],
      stubs: { Dialog: DialogStub, Button: ButtonStub, LoadingBounce: true, Textarea: true },
    },
  })
  await flushPromises()
  return wrapper
}

const item = (w: VueWrapper, id: number) => w.get(`[data-testid="attachment-download-${id}"]`)

beforeEach(() => {
  vi.clearAllMocks()
  clicks = []
  mocks.getScopedCirculation.mockImplementation(async (_type: string, _scope: string, id: number) =>
    detailResponse(id),
  )
  mocks.getRecipients.mockResolvedValue({
    data: [{ id: 1, userId: 9, status: 'PENDING', stampedAt: null }],
  })
  mocks.getComments.mockResolvedValue({ data: [] })
  mocks.getAttachments.mockResolvedValue({
    data: [attachment(1, '議事録.pdf'), attachment(2, '予算.xlsx')],
  })
  mocks.getCirculationAttachmentDownloadUrl.mockResolvedValue(urlResponse())
  mocks.getTeamMembers.mockResolvedValue({ data: [] })
  mocks.getSeals.mockResolvedValue([])
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
    this: HTMLAnchorElement,
  ) {
    clicks.push({ href: this.href, target: this.target })
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('回覧詳細モーダル: 添付の保存', () => {
  it('9a: 添付名を押すと URL を取得し、同じタブで a.click() を1回だけ行う（URL は残さない）', async () => {
    const open = vi.spyOn(window, 'open')
    const fetchSpy = vi.fn()
    vi.stubGlobal('fetch', fetchSpy)
    const logs = (['log', 'info', 'warn', 'error', 'debug'] as const).map((level) =>
      vi.spyOn(console, level),
    )
    const w = await mountModal()

    await item(w, 1).trigger('click')
    await flushPromises()

    expect(mocks.getCirculationAttachmentDownloadUrl).toHaveBeenCalledTimes(1)
    expect(mocks.getCirculationAttachmentDownloadUrl).toHaveBeenCalledWith(55, 1)
    expect(clicks).toEqual([{ href: SIGNED_URL, target: '' }])
    expect(open).not.toHaveBeenCalled()
    expect(fetchSpy).not.toHaveBeenCalled()
    expect(document.body.innerHTML).not.toContain('X-Amz-Signature')
    expect(document.querySelector('iframe')).toBeNull()
    for (const spy of logs) expect(JSON.stringify(spy.mock.calls)).not.toContain('X-Amz-Signature')
  })

  it('9b: 添付は button 要素でフォーカスでき、読み上げ名で保存の操作だと分かる', async () => {
    const w = await mountModal()
    const button = item(w, 1)
    const el = button.element as HTMLButtonElement

    expect(el.tagName).toBe('BUTTON')
    expect(el.type).toBe('button')
    expect(el.disabled).toBe(false)
    expect(el.getAttribute('tabindex')).toBeNull()
    expect(button.attributes('aria-label')).toBe('議事録.pdf を保存')
    expect(button.classes()).toContain('min-h-11')
    expect(button.classes().join(' ')).toContain('focus-visible:outline')
    el.focus()
    expect(document.activeElement).toBe(el)
  })

  it('9c: 処理中は同じ添付を二重に呼ばず処理中と示し、別の添付と押印は止めない', async () => {
    const first = deferred<ReturnType<typeof urlResponse>>()
    mocks.getCirculationAttachmentDownloadUrl.mockReturnValueOnce(first.promise)
    const w = await mountModal()

    await item(w, 1).trigger('click')
    await item(w, 1).trigger('click')

    expect(mocks.getCirculationAttachmentDownloadUrl).toHaveBeenCalledTimes(1)
    expect(item(w, 1).attributes('aria-busy')).toBe('true')
    expect(item(w, 1).attributes('aria-disabled')).toBe('true')
    expect(item(w, 1).attributes('aria-label')).toBe('議事録.pdf の保存を準備中')
    expect(item(w, 1).text()).toContain('準備中')
    expect(item(w, 2).attributes('aria-busy')).toBe('false')
    expect((w.get('[data-testid="stamp-open"]').element as HTMLButtonElement).disabled).toBe(false)

    await item(w, 2).trigger('click')
    await flushPromises()
    expect(mocks.getCirculationAttachmentDownloadUrl).toHaveBeenLastCalledWith(55, 2)
    expect(clicks).toHaveLength(1)

    first.resolve(urlResponse())
    await flushPromises()
    expect(clicks).toHaveLength(2)
    expect(item(w, 1).attributes('aria-busy')).toBe('false')
  })

  it.each([null, '', '  '])(
    '9d: 名前が %j なら代わりの文言を出し、fileKey は出さない',
    async (name) => {
      mocks.getAttachments.mockResolvedValue({ data: [attachment(1, name)] })
      const w = await mountModal()

      expect(item(w, 1).text()).toContain('名称未設定の添付ファイル')
      expect(item(w, 1).attributes('aria-label')).toBe('名称未設定の添付ファイル を保存')
      expect(w.html()).not.toContain('key-1')
    },
  )

  it.each([404, undefined])(
    '10a: URL 取得の失敗（status=%s）はエラーを1回出し、モーダルは開いたまま再試行できる',
    async (status) => {
      mocks.getCirculationAttachmentDownloadUrl.mockRejectedValueOnce({ statusCode: status })
      const w = await mountModal()

      await item(w, 1).trigger('click')
      await flushPromises()

      expect(mocks.showError).toHaveBeenCalledTimes(1)
      expect(mocks.showError).toHaveBeenCalledWith(
        '添付ファイルを保存できませんでした。もう一度お試しください。',
      )
      expect(clicks).toHaveLength(0)
      expect(w.emitted('update:visible')).toBeUndefined()
      expect(item(w, 1).attributes('aria-busy')).toBe('false')

      await item(w, 1).trigger('click')
      await flushPromises()
      expect(clicks).toHaveLength(1)
    },
  )

  it.each([
    ['本文なし', undefined],
    ['code の無い本文', { error: 'Too many requests' }],
  ])(
    '10a: 基盤のレート制限の 429（%s）は共通トースト（useApi）に任せ、重ねて出さない',
    async (_label, data) => {
      mocks.getCirculationAttachmentDownloadUrl.mockRejectedValueOnce({ statusCode: 429, data })
      const w = await mountModal()

      await item(w, 1).trigger('click')
      await flushPromises()

      expect(mocks.showError).not.toHaveBeenCalled()
      expect(item(w, 1).attributes('aria-busy')).toBe('false')
    },
  )

  it('10a: 業務コード付きの 429 はこの画面でエラーを出す', async () => {
    mocks.getCirculationAttachmentDownloadUrl.mockRejectedValueOnce({
      statusCode: 429,
      data: { error: { code: 'CIRCULATION_999' } },
    })
    const w = await mountModal()

    await item(w, 1).trigger('click')
    await flushPromises()

    expect(mocks.showError).toHaveBeenCalledTimes(1)
  })

  it('10a: 5xx は共通トースト（useApi）に任せ、重ねて出さない', async () => {
    mocks.getCirculationAttachmentDownloadUrl.mockRejectedValueOnce({
      statusCode: 500,
      response: { status: 500 },
    })
    const w = await mountModal()

    await item(w, 1).trigger('click')
    await flushPromises()

    expect(mocks.showError).not.toHaveBeenCalled()
    expect(item(w, 1).attributes('aria-busy')).toBe('false')
  })

  it.each([
    ['閉じた', { visible: false }],
    ['別の回覧に切り替えた', { documentId: 56 }],
  ])('境界: 処理中にモーダルを%s場合、遅れた応答で保存を始めない', async (_label, props) => {
    const pending = deferred<ReturnType<typeof urlResponse>>()
    mocks.getCirculationAttachmentDownloadUrl.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await item(w, 1).trigger('click')

    await w.setProps(props)
    await flushPromises()
    pending.resolve(urlResponse())
    await flushPromises()

    expect(clicks).toHaveLength(0)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('境界: 切り替え後に届いた失敗はエラーを出さない', async () => {
    const pending = deferred<ReturnType<typeof urlResponse>>()
    mocks.getCirculationAttachmentDownloadUrl.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await item(w, 1).trigger('click')

    await w.setProps({ documentId: 56 })
    await flushPromises()
    pending.reject({ statusCode: 404 })
    await flushPromises()

    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('境界: 画面から外れた後に届いた応答で保存を始めない', async () => {
    const pending = deferred<ReturnType<typeof urlResponse>>()
    mocks.getCirculationAttachmentDownloadUrl.mockReturnValueOnce(pending.promise)
    const w = await mountModal()
    await item(w, 1).trigger('click')

    w.unmount()
    wrapper = undefined
    pending.resolve(urlResponse())
    await flushPromises()

    expect(clicks).toHaveLength(0)
  })

  it('境界: 切り替え前の回覧の添付一覧が遅れて届いても表示を書き換えない', async () => {
    const stale = deferred<{ data: ReturnType<typeof attachment>[] }>()
    mocks.getAttachments.mockReturnValueOnce(stale.promise)
    mocks.getAttachments.mockResolvedValueOnce({ data: [attachment(2, '新しい回覧の添付.pdf')] })
    const w = await mountModal()

    await w.setProps({ documentId: 56 })
    await flushPromises()
    stale.resolve({ data: [attachment(1, '古い回覧の添付.pdf')] })
    await flushPromises()

    expect(w.text()).toContain('新しい回覧の添付.pdf')
    expect(w.text()).not.toContain('古い回覧の添付.pdf')
  })
})

describe('回覧詳細モーダル: 切り替え前の読み込みが遅れて終わる', () => {
  /** 回覧55の詳細取得だけを保留したまま、回覧56へ切り替える。 */
  async function switchWhileLoadingDetail() {
    const stale = deferred<ReturnType<typeof detailResponse>>()
    mocks.getScopedCirculation.mockReturnValueOnce(stale.promise)
    mocks.getAttachments.mockImplementation(async (id: number) => ({
      data: [attachment(id, `回覧${id}の添付.pdf`)],
    }))
    const w = await mountModal()
    return { w, stale }
  }

  it('詳細の成功が後から届いても、表示中の回覧の本体と添付を書き換えない', async () => {
    const { w, stale } = await switchWhileLoadingDetail()
    await w.setProps({ documentId: 56 })
    await flushPromises()

    stale.resolve(detailResponse(55))
    await flushPromises()

    expect(w.text()).toContain('回覧56の添付.pdf')
    expect(w.text()).not.toContain('回覧55')
    expect(mocks.getAttachments).not.toHaveBeenCalledWith(55)
  })

  it.each([404, 500])(
    '詳細の失敗（status=%i）が後から届いても、表示中の回覧を隠さずエラーも出さない',
    async (status) => {
      const { w, stale } = await switchWhileLoadingDetail()
      await w.setProps({ documentId: 56 })
      await flushPromises()

      stale.reject({ statusCode: status })
      await flushPromises()

      expect(w.find('[data-testid="circulation-detail-not-found"]').exists()).toBe(false)
      expect(w.text()).toContain('回覧56の添付.pdf')
      expect(mocks.showError).not.toHaveBeenCalled()
    },
  )

  it.each(['成功', '失敗'])(
    '古い詳細の%sは、読み込み中の新しい表示の loading を消さない',
    async (outcome) => {
      const { w, stale } = await switchWhileLoadingDetail()
      const next = deferred<ReturnType<typeof detailResponse>>()
      mocks.getScopedCirculation.mockReturnValueOnce(next.promise)
      await w.setProps({ documentId: 56 })

      if (outcome === '成功') stale.resolve(detailResponse(55))
      else stale.reject({ statusCode: 500 })
      await flushPromises()

      expect(w.find('loading-bounce-stub').exists()).toBe(true)
      expect(w.text()).not.toContain('回覧55')

      next.resolve(detailResponse(56))
      await flushPromises()
      expect(w.text()).toContain('回覧56の添付.pdf')
    },
  )

  it('古いあて先・コメントの応答は、読み込み中の新しい表示の loading を消さない', async () => {
    const recipients = deferred<{ data: unknown[] }>()
    const comments = deferred<{ data: unknown[] }>()
    mocks.getRecipients.mockReturnValueOnce(recipients.promise)
    mocks.getComments.mockReturnValueOnce(comments.promise)
    const w = await mountModal()
    const next = deferred<ReturnType<typeof detailResponse>>()
    mocks.getScopedCirculation.mockReturnValueOnce(next.promise)
    await w.setProps({ documentId: 56 })

    recipients.resolve({ data: [] })
    comments.resolve({
      data: [{ id: 1, userId: 9, body: '古いコメント', createdAt: '2026-12-01T00:00:00' }],
    })
    await flushPromises()
    expect(w.find('loading-bounce-stub').exists()).toBe(true)

    next.resolve(detailResponse(56))
    await flushPromises()
    expect(w.text()).not.toContain('古いコメント')
    expect(w.find('[data-testid="stamp-open"]').exists()).toBe(true)
  })

  const comment = (body: string) => ({ id: 1, userId: 9, body, createdAt: '2026-12-01T00:00:00' })

  it('新しい回覧の表示が終わった後に届く古いあて先・コメント・表示名・印鑑で上書きしない', async () => {
    const recipients = deferred<{ data: unknown[] }>()
    const comments = deferred<{ data: unknown[] }>()
    const members = deferred<{ data: { userId: number; displayName: string }[] }>()
    const seals = deferred<unknown[]>()
    const seal = (sealId: number, displayText: string) => ({
      sealId,
      displayText,
      svgData: '<svg></svg>',
      variant: 'LAST_NAME',
    })
    mocks.getRecipients.mockReturnValueOnce(recipients.promise)
    mocks.getComments.mockReturnValueOnce(comments.promise)
    mocks.getTeamMembers.mockReturnValueOnce(members.promise)
    mocks.getSeals.mockReturnValueOnce(seals.promise)
    mocks.getTeamMembers.mockResolvedValue({ data: [{ userId: 9, displayName: '新しい表示名' }] })
    mocks.getSeals.mockResolvedValue([seal(2, '新しい印鑑'), seal(3, '新しい印鑑2')])
    const w = await mountModal()

    mocks.getRecipients.mockResolvedValue({
      data: [{ id: 2, userId: 9, status: 'PENDING', stampedAt: null }],
    })
    mocks.getComments.mockResolvedValue({ data: [comment('新しいコメント')] })
    await w.setProps({ documentId: 56 })
    await flushPromises()
    expect(w.text()).toContain('新しいコメント')

    recipients.resolve({ data: [] })
    comments.resolve({ data: [comment('古いコメント')] })
    members.resolve({ data: [{ userId: 9, displayName: '古い表示名' }] })
    seals.resolve([seal(1, '古い印鑑')])
    await flushPromises()

    expect(w.text()).toContain('新しいコメント')
    expect(w.text()).not.toContain('古いコメント')
    expect(w.text()).toContain('新しい表示名')
    expect(w.text()).not.toContain('古い表示名')
    await w.get('[data-testid="stamp-open"]').trigger('click')
    expect(w.text()).toContain('新しい印鑑')
    expect(w.text()).not.toContain('古い印鑑')
  })
})

describe('回覧詳細モーダル: 添付一覧', () => {
  it('10b: 取得失敗は失敗の文言と再試行を出し、再試行の成功で一覧が出る', async () => {
    mocks.getAttachments.mockRejectedValueOnce({ statusCode: 500 })
    const w = await mountModal()

    const error = w.get('[data-testid="attachments-load-error"]')
    expect(error.text()).toContain('添付ファイルを取得できませんでした')

    mocks.getAttachments.mockRejectedValueOnce({ statusCode: 500 })
    await w.get('[data-testid="attachments-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="attachments-load-error"]').exists()).toBe(true)

    await w.get('[data-testid="attachments-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="attachments-load-error"]').exists()).toBe(false)
    expect(w.text()).toContain('議事録.pdf')
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('10b: 再試行中は二重に呼ばず、切り替え後に届いた再試行の結果は反映しない', async () => {
    mocks.getAttachments.mockRejectedValueOnce({ statusCode: 500 })
    const w = await mountModal()
    const stale = deferred<{ data: ReturnType<typeof attachment>[] }>()
    mocks.getAttachments.mockReturnValueOnce(stale.promise)
    mocks.getAttachments.mockResolvedValueOnce({ data: [] })

    await w.get('[data-testid="attachments-retry"]').trigger('click')
    await w.get('[data-testid="attachments-retry"]').trigger('click')
    expect(mocks.getAttachments).toHaveBeenCalledTimes(2)

    await w.setProps({ documentId: 56 })
    await flushPromises()
    stale.resolve({ data: [attachment(1, '古い回覧の添付.pdf')] })
    await flushPromises()

    expect(w.text()).not.toContain('古い回覧の添付.pdf')
    expect(w.text()).not.toContain('添付ファイル')
  })

  it('11: 取得に成功して0件なら添付欄を出さない', async () => {
    mocks.getAttachments.mockResolvedValue({ data: [] })
    const w = await mountModal()

    expect(w.text()).not.toContain('添付ファイル')
    expect(w.find('[data-testid="attachments-load-error"]').exists()).toBe(false)
  })

  it('12: 添付の文言は6言語すべてに訳があり、日本語以外に日本語を置かない', () => {
    // import した JSON はビルド時に変換されるため、訳文は実ファイルを読んで確かめる。
    const read = (locale: string): Record<string, string> =>
      JSON.parse(
        readFileSync(resolve(process.cwd(), `app/locales/${locale}/circulation.json`), 'utf-8'),
      ).circulation.detail.attachment
    const keys = Object.keys(read('ja')).sort()
    expect(keys).toEqual([
      'download_failed',
      'download_label',
      'list_failed',
      'preparing',
      'preparing_label',
      'retry',
      'unnamed',
    ])
    for (const locale of Object.keys(messages)) {
      const values = read(locale)
      expect(Object.keys(values).sort(), locale).toEqual(keys)
      for (const value of Object.values(values)) {
        expect(value.length, locale).toBeGreaterThan(0)
        if (locale !== 'ja') expect(value, locale).not.toMatch(/[ぁ-んァ-ヶ]/)
      }
      expect(values.download_label, locale).toContain('{name}')
      expect(values.preparing_label, locale).toContain('{name}')
    }
  })
})
