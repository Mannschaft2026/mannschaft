// @vitest-environment nuxt
// CMP-261202-1739 検分6: ブログ編集画面（edit.vue）の version 配線を、画面を実際に動かして検査する。
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'

const POST_ID = 10
const external = vi.hoisted(() => ({ api: vi.fn(), error: vi.fn(), success: vi.fn(), info: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)
// 公開表示の切替・セルフレビューは投稿者本人だけに出す（CMP-261202-1046）。本テストの操作者は作者本人
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 }, isSystemAdmin: false }))
mockNuxtImport('useNotification', () => () => ({
  success: external.success, info: external.info, error: external.error, warn: vi.fn(),
}))

// 認証の middleware がログイン画面へ移すと route の id が消えて postId が NaN になり、自動保存が常に止まる
// （自動保存を「送らない」ことの検査が空振りになる）ので、遷移を止める
mockNuxtImport('navigateTo', () => vi.fn().mockResolvedValue(undefined))

type Call = { path: string, method: string, body?: Record<string, unknown> }
const calls: Call[] = []
/** BE の想定: PUT・自動保存・PATCH はどれも version を 1 進める。 */
let serverVersion = 1

const postResponse = () => ({
  data: {
    id: POST_ID,
    content: { title: '題', body: '本文', slug: 's' },
    meta: { status: 'DRAFT' },
    scope: { teamId: 5, organizationId: null, authorId: 1 },
    audit: { version: serverVersion },
  },
})

const conflictError = () => Object.assign(new Error('HTTP 409'), { statusCode: 409 })

/** public-visible の切替を呼ぶだけの代替。画面が渡す submit をそのまま呼ぶ（配線の検査）。 */
const ToggleStub = defineComponent({
  props: { postId: Number, publicVisible: Boolean, submit: Function },
  setup(props) {
    return () => h('button', {
      'data-testid': 'toggle',
      onClick: () => (props.submit as (v: boolean) => Promise<unknown>)(false),
    }, 'toggle')
  },
})
const stubs = {
  PageLoading: true, MarkdownEditor: true, BlogMediaUploader: true, AnnouncementToggle: true,
  PublicVisibleToggle: ToggleStub,
}

const wrappers: VueWrapper[] = []
async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: `/blog/posts/${POST_ID}/edit`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
const putCalls = () => calls.filter(c => c.method === 'PUT')
const patchTo = (suffix: string) => calls.filter(c => c.method === 'PATCH' && c.path.endsWith(suffix))
function pressSave(wrapper: VueWrapper) {
  return wrapper.find('div').trigger('keydown', { key: 's', ctrlKey: true })
}

// 文言を日本語で確かめるため、表示言語を固定する
beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})

beforeEach(() => {
  calls.length = 0
  serverVersion = 1
  external.error.mockReset()
  external.api.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
    const method = opts?.method ?? 'GET'
    calls.push({ path, method, body: opts?.body })
    if (method === 'GET') return postResponse()
    if (path.endsWith('/public-visible')) {
      serverVersion += 1
      return { data: { publicVisible: opts?.body?.publicVisible, version: serverVersion } }
    }
    // PUT・自動保存・公開・セルフレビュー: version が一致しなければ 409、一致すれば 1 進める
    if (method === 'PUT' || path.endsWith('/auto-save')) {
      if (opts?.body?.version !== serverVersion) throw conflictError()
    }
    serverVersion += 1
    return postResponse()
  })
})
afterEach(async () => {
  vi.useRealTimers()
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
})

describe('ブログ編集画面の version 配線（CMP-261202-1739）', () => {
  it('AC-12: 読込で得た version を PUT に送り、成功した応答の version を次の PUT に使う', async () => {
    const wrapper = await mountEdit()

    await pressSave(wrapper)
    await flushPromises()
    await pressSave(wrapper)
    await flushPromises()

    expect(putCalls().map(c => c.body?.version)).toEqual([1, 2])
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(false)
  })

  it('検分1: public-visible の応答の version（保持値 + 1）を採用し、続く保存は偽の 409 にならない', async () => {
    const wrapper = await mountEdit()

    await wrapper.find('[data-testid="toggle"]').trigger('click')
    await flushPromises()
    await pressSave(wrapper)
    await flushPromises()

    expect(putCalls().map(c => c.body?.version)).toEqual([2])
    expect(external.error).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(false)
    // 取り直しのために getMyPost を呼び直していない（作者限定の取得に頼らない）
    expect(calls.filter(c => c.method === 'GET')).toHaveLength(1)
  })

  it('検分1: 間に他者の更新が入っていたら（応答の version が保持値 + 2）競合として扱い、通知して自動保存を止める', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const wrapper = await mountEdit()
    serverVersion = 2 // タブ B が保存して version 2 になった

    await wrapper.find('[data-testid="toggle"]').trigger('click') // PATCH は照合しないので version 3
    await flushPromises()

    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(true)
    expect(external.error).toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(31_000)
    await flushPromises()
    expect(patchTo('/auto-save')).toHaveLength(0)
    expect(putCalls()).toHaveLength(0)
  })

  it('検分1: 競合中は公開を止め、公開の PATCH を送らない', async () => {
    const wrapper = await mountEdit()
    serverVersion = 2
    await wrapper.find('[data-testid="toggle"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(true)
    external.error.mockClear()

    const publishButton = wrapper.findAll('button').find(b => b.text().includes('今すぐ公開'))
    expect(publishButton).toBeTruthy()
    await publishButton!.trigger('click')
    await flushPromises()

    expect(patchTo('/publish')).toHaveLength(0)
    expect(putCalls()).toHaveLength(0)
    expect(external.error).toHaveBeenCalled()
  })

  it('AC-13: PUT が 409 なら競合の通知を出し、自動保存を止める', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const wrapper = await mountEdit()
    serverVersion = 5 // 他で更新済み

    await pressSave(wrapper)
    await flushPromises()

    expect(external.error).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(true)
    await vi.advanceTimersByTimeAsync(31_000)
    await flushPromises()
    expect(patchTo('/auto-save')).toHaveLength(0)
  })

  it('検分5: 「最新の内容を読み込み直す」は、確認で取り消せば読み込まず、了承すれば読み込み直して競合を解く', async () => {
    const wrapper = await mountEdit()
    serverVersion = 5
    await pressSave(wrapper)
    await flushPromises()
    const getCount = () => calls.filter(c => c.method === 'GET').length
    expect(getCount()).toBe(1)
    const reloadButton = wrapper.find('[data-testid="blog-version-conflict"]').findAll('button').at(0)!

    const confirmSpy = vi.fn(() => false)
    vi.stubGlobal('confirm', confirmSpy)
    await reloadButton.trigger('click')
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(getCount()).toBe(1)
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(true)

    confirmSpy.mockReturnValue(true)
    await reloadButton.trigger('click')
    await flushPromises()
    expect(getCount()).toBe(2)
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(false)
    vi.unstubAllGlobals()
  })

  it('検分2: Ctrl+S の連打で PUT は1本ずつ直列に送られ、偽の 409 にならない', async () => {
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    const wrapper = await mountEdit()
    const base = external.api.getMockImplementation()!
    let first = true
    external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
      if (opts?.method === 'PUT' && first) {
        first = false
        calls.push({ path, method: 'PUT', body: opts.body })
        await gate
        serverVersion += 1
        return postResponse()
      }
      return base(path, opts)
    })

    await pressSave(wrapper)
    await pressSave(wrapper)
    await pressSave(wrapper)
    await flushPromises()
    expect(putCalls()).toHaveLength(1) // 通信中は次を送らない
    release()
    await flushPromises()
    await flushPromises()

    expect(putCalls().map(c => c.body?.version)).toEqual([1, 2])
    expect(external.error).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(false)
  })

  it('検分2: 通信中に自動保存のタイマーが発火しても、自動保存は送らない', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    const wrapper = await mountEdit()
    const base = external.api.getMockImplementation()!
    external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
      if (opts?.method === 'PUT') {
        calls.push({ path, method: 'PUT', body: opts.body })
        await gate
        serverVersion += 1
        return postResponse()
      }
      return base(path, opts)
    })

    await pressSave(wrapper)
    await flushPromises()
    await vi.advanceTimersByTimeAsync(31_000)
    expect(patchTo('/auto-save')).toHaveLength(0)
    release()
    await flushPromises()

    expect(external.error).not.toHaveBeenCalled()
  })
})

describe('プレビュー用リンクの発行・無効化の version 配線（CMP-261230-1201）', () => {
  const PREVIEW_PATH = `/api/v1/blog/posts/${POST_ID}/preview-token`
  const previewCalls = (method: string) => calls.filter(c => c.method === method && c.path === PREVIEW_PATH)
  const autoSaveVersions = () => patchTo('/auto-save').map(c => c.body?.version)
  const hasConflict = (wrapper: VueWrapper) => wrapper.find('[data-testid="blog-version-conflict"]').exists()
  type ApiOpts = { method?: string, body?: Record<string, unknown> }

  /** 発行・無効化の応答だけを差し替える（それ以外は共通の擬似 BE）。 */
  function mockPreview(respond: (method: string) => Promise<unknown>) {
    const base = external.api.getMockImplementation()!
    external.api.mockImplementation(async (path: string, opts?: ApiOpts) => {
      if (path !== PREVIEW_PATH) return base(path, opts)
      calls.push({ path, method: opts!.method! })
      return respond(opts!.method!)
    })
  }
  const previewResponse = (method: string) => ({
    data: method === 'POST'
      ? { postId: POST_ID, previewToken: 'tok', previewUrl: 'https://example.com/blog/preview/tok', expiresAt: '2026-12-31T10:00:00+09:00', version: serverVersion }
      : { postId: POST_ID, version: serverVersion },
  })
  async function click(wrapper: VueWrapper, testId: string) {
    await wrapper.find(`[data-testid="${testId}"]`).trigger('click')
    await flushPromises()
  }
  async function tickAutoSave() {
    await vi.advanceTimersByTimeAsync(31_000)
    await flushPromises()
  }

  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  })

  it('AC6: 発行・再発行・無効化の後の自動保存は、それぞれの応答の新しい version を送り、409 にならない', async () => {
    mockPreview(async (method) => { serverVersion += 1; return previewResponse(method) })
    const wrapper = await mountEdit()

    await click(wrapper, 'blog-preview-issue') // 1 → 2
    await tickAutoSave() // 2 を送り 3
    await click(wrapper, 'blog-preview-issue') // 3 → 4
    await tickAutoSave() // 4 を送り 5
    await click(wrapper, 'blog-preview-revoke') // 5 → 6
    await tickAutoSave() // 6 を送る

    expect(previewCalls('POST')).toHaveLength(2)
    expect(previewCalls('DELETE')).toHaveLength(1)
    expect(autoSaveVersions()).toEqual([2, 4, 6])
    expect(external.error).not.toHaveBeenCalled()
    expect(hasConflict(wrapper)).toBe(false)
  })

  it('AC6: 無効化の応答の version が保持値と同じなら競合にせず、自動保存を続ける', async () => {
    mockPreview(async method => previewResponse(method))
    const wrapper = await mountEdit()

    await click(wrapper, 'blog-preview-revoke')
    await tickAutoSave()

    expect(autoSaveVersions()).toEqual([1])
    expect(external.error).not.toHaveBeenCalled()
    expect(hasConflict(wrapper)).toBe(false)
  })

  it.each(['issue', 'revoke'])('AC6: %s の応答の version が保持値 + 2 なら競合として通知し、自動保存を止める', async (action) => {
    mockPreview(async (method) => { serverVersion += 1; return previewResponse(method) })
    const wrapper = await mountEdit()
    serverVersion = 2 // 他者の更新

    await click(wrapper, `blog-preview-${action}`)
    await tickAutoSave()

    expect(hasConflict(wrapper)).toBe(true)
    expect(external.error).toHaveBeenCalledTimes(1)
    expect(autoSaveVersions()).toEqual([])
  })

  it.each([
    ['issue', 'blog.preview.issueFailed'],
    ['revoke', 'blog.preview.revokeFailed'],
  ])('AC6: %s の失敗は競合にせずエラー通知だけを出し、自動保存は元の version で続く', async (action, messageKey) => {
    mockPreview(async () => { throw new Error('HTTP 500') })
    const wrapper = await mountEdit()

    await click(wrapper, `blog-preview-${action}`)

    expect(external.error.mock.calls).toEqual([[useNuxtApp().$i18n.t(messageKey)]])
    expect(hasConflict(wrapper)).toBe(false)
    await tickAutoSave()
    expect(autoSaveVersions()).toEqual([1])
  })

  it.each(['issue', 'revoke'])('AC7: %s の通信中は自動保存を重ねず、終わった後に新しい version で送る', async (action) => {
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    mockPreview(async (method) => { await gate; serverVersion += 1; return previewResponse(method) })
    const wrapper = await mountEdit()

    await click(wrapper, `blog-preview-${action}`)
    await tickAutoSave()
    expect(autoSaveVersions()).toEqual([])

    release()
    await flushPromises()
    await tickAutoSave()
    expect(autoSaveVersions()).toEqual([2])
    expect(hasConflict(wrapper)).toBe(false)
  })

  it.each(['issue', 'revoke'])('AC6: %s の後に保存すると、PUT が応答の新しい version を送り、409 にならない', async (action) => {
    mockPreview(async (method) => { serverVersion += 1; return previewResponse(method) })
    const wrapper = await mountEdit()

    await click(wrapper, `blog-preview-${action}`)
    await pressSave(wrapper)
    await flushPromises()

    expect(putCalls().map(c => c.body?.version)).toEqual([2])
    expect(external.error).not.toHaveBeenCalled()
    expect(hasConflict(wrapper)).toBe(false)
  })

  describe('通信中の「最新の内容を読み込み直す」（検分）', () => {
    const reloadButton = (wrapper: VueWrapper) =>
      wrapper.find('[data-testid="blog-version-conflict"]').findAll('button').at(0)!
    const getCount = () => calls.filter(c => c.method === 'GET').length
    const confirmSpy = vi.fn(() => true)
    let release!: () => void

    /** 競合を表示した編集画面。以後の発行・無効化は release() まで応答しない。 */
    async function mountConflicted() {
      const gate = new Promise<void>((resolve) => { release = resolve })
      mockPreview(async (method) => { await gate; serverVersion += 1; return previewResponse(method) })
      const wrapper = await mountEdit()
      serverVersion = 5
      await pressSave(wrapper)
      await flushPromises()
      expect(hasConflict(wrapper)).toBe(true)
      return wrapper
    }

    beforeEach(() => {
      confirmSpy.mockClear()
      vi.stubGlobal('confirm', confirmSpy)
    })
    afterEach(() => {
      vi.unstubAllGlobals()
    })

    it.each(['issue', 'revoke'])('%s の通信中は押せず、終われば押せて読み込み直せる', async (action) => {
      const wrapper = await mountConflicted()
      expect(reloadButton(wrapper).attributes('disabled')).toBeUndefined()

      await click(wrapper, `blog-preview-${action}`)
      expect(reloadButton(wrapper).attributes('disabled')).toBeDefined()

      release()
      await flushPromises()
      expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(action === 'issue')
      expect(reloadButton(wrapper).attributes('disabled')).toBeUndefined()

      await reloadButton(wrapper).trigger('click')
      await flushPromises()
      expect(getCount()).toBe(2)
      expect(hasConflict(wrapper)).toBe(false)
    })

    it('ボタンの無効化が描画される前に押されても、確認も読み込みもせず、発行したリンクを受け取れる', async () => {
      const wrapper = await mountConflicted()
      const reload = reloadButton(wrapper).element as HTMLButtonElement

      ;(wrapper.find('[data-testid="blog-preview-issue"]').element as HTMLButtonElement).click()
      reload.click() // 同じタスクの中（描画の更新前）
      await flushPromises()
      expect(confirmSpy).not.toHaveBeenCalled()
      expect(getCount()).toBe(1)

      release()
      await flushPromises()
      expect(wrapper.find('[data-testid="blog-preview-link-area"]').exists()).toBe(true)
    })
  })
})
