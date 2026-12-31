// @vitest-environment nuxt
// CMP-261208-0559: ブログ編集画面は、保存（PUT）・自動保存の失敗（5xx・4xx・通信失敗）を利用者に知らせる。
// 以前は自動保存の失敗を console.warn で済ませ、画面には何も出なかった（和文 21846 字超の本文で 500 になっても気づけない）。
// 画面内の表示は次の成功まで出し続ける。5xx のトーストは useApi が一元的に出すので、画面からは出さない（二重にしない）。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'

const POST_ID = 10
const AUTO_SAVE_STORAGE_KEY = 'blog-autosave-enabled'
const external = vi.hoisted(() => ({
  api: vi.fn(), error: vi.fn(), success: vi.fn(), info: vi.fn(), navigateTo: vi.fn(),
}))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 }, isSystemAdmin: false }))
mockNuxtImport('useNotification', () => () => ({
  success: external.success, info: external.info, error: external.error, warn: vi.fn(),
}))
mockNuxtImport('navigateTo', () => external.navigateTo)

let serverVersion = 1
/** 次の PUT・自動保存に返す失敗（null なら成功）。 */
let nextFailure: { kind: 'PUT' | 'AUTO', error: unknown } | null = null

const postResponse = () => ({
  data: {
    id: POST_ID,
    content: { title: '題', body: '本文', slug: 's' },
    meta: { status: 'DRAFT' },
    scope: { teamId: 5, organizationId: null, authorId: 1, teamSlug: 'team-5' },
    audit: { version: serverVersion },
  },
})

const httpError = (statusCode: number, code: string) => Object.assign(new Error(`HTTP ${statusCode}`), {
  statusCode, data: { error: { code } },
})
const networkError = () => new TypeError('Failed to fetch')

const stubs = {
  PageLoading: true, MarkdownEditor: true, BlogMediaUploader: true, AnnouncementToggle: true,
  PublicVisibleToggle: true,
}

const wrappers: VueWrapper[] = []
async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: `/blog/posts/${POST_ID}/edit`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  // 空振り防止: 記事を読み込み、編集画面が出ている
  expect(wrapper.find('#autosave-toggle').exists()).toBe(true)
  return wrapper
}
async function tick() {
  await vi.advanceTimersByTimeAsync(31_000)
  await flushPromises()
}
async function pressSave(wrapper: VueWrapper) {
  await wrapper.find('div').trigger('keydown', { key: 's', ctrlKey: true })
  await flushPromises()
}
function text(key: string): string {
  const value = String(useNuxtApp().$i18n.t(key))
  expect(value).not.toBe(key) // 現在のロケールに訳がある
  return value
}
/**
 * 画面が呼んだ console.warn。この spec は RouterView の下に置かないので、離脱ガード（CMP-261231-0025）の登録に
 * vue-router が出す「ルートレコードが無い」警告だけは除く。
 */
const pageWarnings = (calls: unknown[][]) => calls.filter(([message]) => !String(message).includes('No active route record'))
const failure = (wrapper: VueWrapper) => wrapper.find('[data-testid="blog-save-failed"]')

beforeEach(() => {
  serverVersion = 1
  nextFailure = null
  localStorage.removeItem(AUTO_SAVE_STORAGE_KEY)
  external.error.mockReset()
  external.success.mockReset()
  external.info.mockReset()
  external.navigateTo.mockReset()
  external.api.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string }) => {
    const method = opts?.method ?? 'GET'
    if (method === 'GET') return postResponse()
    const kind = method === 'PUT' ? 'PUT' : path.endsWith('/auto-save') ? 'AUTO' : null
    if (nextFailure && nextFailure.kind === kind) {
      const { error } = nextFailure
      nextFailure = null
      throw error
    }
    serverVersion += 1
    return postResponse()
  })
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
})
afterEach(async () => {
  vi.useRealTimers()
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  await flushPromises()
  localStorage.removeItem(AUTO_SAVE_STORAGE_KEY)
})

describe('自動保存の失敗を知らせる（CMP-261208-0559）', () => {
  it('500 は画面内に「自動保存に失敗」を出す。5xx のトーストは useApi に任せ、画面からは出さない', async () => {
    const warn = vi.spyOn(console, 'warn')
    nextFailure = { kind: 'AUTO', error: httpError(500, 'COMMON_999') }
    const wrapper = await mountEdit()
    expect(failure(wrapper).exists()).toBe(false)

    await tick()

    expect(failure(wrapper).exists()).toBe(true)
    expect(failure(wrapper).text()).toBe(text('blog.autoSave.failed'))
    expect(external.error).not.toHaveBeenCalled()
    expect(pageWarnings(warn.mock.calls)).toEqual([])
    warn.mockRestore()
  })

  it('400（本文の字数超過など）は入力内容の問題として出し分ける', async () => {
    nextFailure = { kind: 'AUTO', error: httpError(400, 'COMMON_001') }
    const wrapper = await mountEdit()

    await tick()

    expect(failure(wrapper).text()).toBe(text('blog.autoSave.failedInvalid'))
    expect(external.error).not.toHaveBeenCalled()
  })

  it('通信自体の失敗も知らせる', async () => {
    nextFailure = { kind: 'AUTO', error: networkError() }
    const wrapper = await mountEdit()

    await tick()

    expect(failure(wrapper).text()).toBe(text('blog.autoSave.failed'))
  })

  it('次の自動保存が成功したら表示を消す', async () => {
    nextFailure = { kind: 'AUTO', error: httpError(500, 'COMMON_999') }
    const wrapper = await mountEdit()
    await tick()
    expect(failure(wrapper).exists()).toBe(true)

    await tick()

    expect(failure(wrapper).exists()).toBe(false)
    expect(external.info).toHaveBeenCalledWith(text('blog.autoSave.saved'))
  })
})

describe('保存（PUT）の失敗を知らせる（CMP-261208-0559）', () => {
  it('500 は画面内に「保存に失敗」を出し、画面からのトーストは出さない（useApi の 5xx トーストと二重にしない）', async () => {
    nextFailure = { kind: 'PUT', error: httpError(500, 'COMMON_999') }
    const wrapper = await mountEdit()

    await pressSave(wrapper)

    expect(failure(wrapper).text()).toBe(text('blog.post.saveFailed'))
    expect(external.error).not.toHaveBeenCalled()
    expect(external.success).not.toHaveBeenCalled()
  })

  it('400 は画面内の表示とトーストの両方で、入力内容の問題として知らせる', async () => {
    nextFailure = { kind: 'PUT', error: httpError(400, 'COMMON_001') }
    const wrapper = await mountEdit()

    await pressSave(wrapper)

    expect(failure(wrapper).text()).toBe(text('blog.post.saveInvalid'))
    expect(external.error).toHaveBeenCalledWith(text('blog.post.saveInvalid'))
  })

  it('通信自体の失敗は、画面内の表示とトーストで知らせる', async () => {
    nextFailure = { kind: 'PUT', error: networkError() }
    const wrapper = await mountEdit()

    await pressSave(wrapper)

    expect(failure(wrapper).text()).toBe(text('blog.post.saveFailed'))
    expect(external.error).toHaveBeenCalledWith(text('blog.post.saveFailed'))
  })

  it('次の保存が成功したら表示を消す', async () => {
    nextFailure = { kind: 'PUT', error: httpError(500, 'COMMON_999') }
    const wrapper = await mountEdit()
    await pressSave(wrapper)
    expect(failure(wrapper).exists()).toBe(true)

    await pressSave(wrapper)

    expect(failure(wrapper).exists()).toBe(false)
    expect(external.success).toHaveBeenCalledTimes(1)
  })

  it('409（競合）は従来どおり競合として扱い、保存失敗の表示は出さない', async () => {
    nextFailure = { kind: 'PUT', error: httpError(409, 'CMS_009') }
    const wrapper = await mountEdit()

    await pressSave(wrapper)

    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(true)
    expect(failure(wrapper).exists()).toBe(false)
  })
})
