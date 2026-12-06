// @vitest-environment nuxt
// CMP-261206-0729: 公開中（PUBLISHED・ARCHIVED）の記事では、編集画面が自動保存を送らない。
// BE は公開中の記事への自動保存を 409 CMS_030 で拒否する。画面は CMS_030 を競合として扱わず、自動保存だけを止める。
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

type Call = { path: string, method: string, body?: Record<string, unknown> }
const calls: Call[] = []
let serverVersion = 1
let serverStatus = 'DRAFT'

const postResponse = () => ({
  data: {
    id: POST_ID,
    content: { title: '題', body: '本文', slug: 's' },
    meta: { status: serverStatus },
    scope: { teamId: 5, organizationId: null, authorId: 1, teamSlug: 'team-5' },
    audit: { version: serverVersion },
  },
})

const apiError = (code: string) => Object.assign(new Error('HTTP 409'), {
  statusCode: 409, data: { error: { code } },
})

const stubs = {
  PageLoading: true, MarkdownEditor: true, BlogMediaUploader: true, AnnouncementToggle: true,
  PublicVisibleToggle: true,
}

const wrappers: VueWrapper[] = []
async function mountEdit() {
  const wrapper = await mountSuspended(BlogEditPage, { route: `/blog/posts/${POST_ID}/edit`, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
const autoSaveCalls = () => calls.filter(c => c.method === 'PATCH' && c.path.endsWith('/auto-save'))
const putCalls = () => calls.filter(c => c.method === 'PUT')
async function tick() {
  await vi.advanceTimersByTimeAsync(31_000)
  await flushPromises()
}
function pressSave(wrapper: VueWrapper) {
  return wrapper.find('div').trigger('keydown', { key: 's', ctrlKey: true })
}

beforeEach(() => {
  calls.length = 0
  serverVersion = 1
  serverStatus = 'DRAFT'
  localStorage.removeItem(AUTO_SAVE_STORAGE_KEY)
  external.error.mockReset()
  external.info.mockReset()
  external.navigateTo.mockReset()
  external.navigateTo.mockResolvedValue(undefined)
  external.api.mockReset()
  external.api.mockImplementation(async (path: string, opts?: { method?: string, body?: Record<string, unknown> }) => {
    const method = opts?.method ?? 'GET'
    calls.push({ path, method, body: opts?.body })
    if (method === 'GET') return postResponse()
    if (method === 'PUT' || path.endsWith('/auto-save')) {
      if (opts?.body?.version !== serverVersion) throw apiError('CMS_009')
      if (path.endsWith('/auto-save') && (serverStatus === 'PUBLISHED' || serverStatus === 'ARCHIVED')) {
        throw apiError('CMS_030')
      }
    }
    if (path.endsWith('/publish')) serverStatus = String(opts?.body?.status ?? serverStatus)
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

describe('公開中の記事の自動保存（CMP-261206-0729）', () => {
  it.each(['PUBLISHED', 'ARCHIVED'])('AC-12: %s の記事は 31 秒たっても自動保存を送らない', async (status) => {
    serverStatus = status
    await mountEdit()

    await tick()

    expect(autoSaveCalls()).toHaveLength(0)
  })

  it.each(['DRAFT', 'PENDING_REVIEW', 'PENDING_SELF_REVIEW', 'REJECTED'])(
    'AC-12（回帰）: %s の記事は 31 秒後に自動保存を送る', async (status) => {
      serverStatus = status
      await mountEdit()

      await tick()

      expect(autoSaveCalls()).toHaveLength(1)
      expect(autoSaveCalls()[0]?.body?.version).toBe(1)
    })

  it('AC-13: DRAFT で開いて公開に成功した後（遷移の前でも）は自動保存を送らない', async () => {
    external.navigateTo.mockImplementation(() => new Promise(() => {})) // 遷移が終わらない間
    const wrapper = await mountEdit()
    const publishButton = wrapper.findAll('button').find(b => b.text().includes('今すぐ公開'))
    expect(publishButton).toBeTruthy()

    await publishButton!.trigger('click')
    await flushPromises()
    expect(serverStatus).toBe('PUBLISHED')
    await tick()

    expect(autoSaveCalls()).toHaveLength(0)
    expect(external.error).not.toHaveBeenCalled()
  })

  it('AC-14: 公開中は自動保存のトグルを無効にし、案内をロケールキーの文言で出す。設定値（localStorage）は書き換えない', async () => {
    localStorage.setItem(AUTO_SAVE_STORAGE_KEY, 'true')
    const setItem = vi.spyOn(Storage.prototype, 'setItem')
    serverStatus = 'PUBLISHED'
    const wrapper = await mountEdit()

    const toggle = wrapper.find('#autosave-toggle')
    expect(toggle.exists()).toBe(true)
    expect((toggle.element as HTMLInputElement).disabled).toBe(true)
    const notice = wrapper.find('[data-testid="blog-autosave-suspended"]')
    expect(notice.exists()).toBe(true)
    const key = 'blog.autoSave.suspendedWhilePublished'
    const expected = String(useNuxtApp().$i18n.t(key))
    expect(expected).not.toBe(key) // 現在のロケールに訳がある
    expect(notice.text()).toBe(expected)
    await tick()

    expect(setItem.mock.calls.filter(([k]) => k === AUTO_SAVE_STORAGE_KEY)).toHaveLength(0)
    expect(localStorage.getItem(AUTO_SAVE_STORAGE_KEY)).toBe('true')
    setItem.mockRestore()
  })

  it('AC-14（回帰）: 下書きではトグルは有効で、案内は出ない', async () => {
    const wrapper = await mountEdit()

    expect((wrapper.find('#autosave-toggle').element as HTMLInputElement).disabled).toBe(false)
    expect(wrapper.find('[data-testid="blog-autosave-suspended"]').exists()).toBe(false)
  })

  it('AC-15: 自動保存が 409 CMS_030 を受けたら競合の通知を出さず、保存はでき、以後の自動保存は止まる', async () => {
    const wrapper = await mountEdit()
    serverStatus = 'PUBLISHED' // 古いタブ相当: 画面は DRAFT と思っているが、サーバでは公開中（version は一致）

    await tick()
    expect(autoSaveCalls()).toHaveLength(1)
    expect(external.error).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="blog-autosave-suspended"]').exists()).toBe(true)

    await tick()
    expect(autoSaveCalls()).toHaveLength(1)

    await pressSave(wrapper)
    await flushPromises()
    expect(putCalls().map(c => c.body?.version)).toEqual([1])
    expect(external.error).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(false)
  })

  it('AC-15（回帰）: 自動保存が 409 CMS_009 なら従来どおり競合として通知し、自動保存を止める', async () => {
    const wrapper = await mountEdit()
    serverVersion = 5 // 他で更新済み

    await tick()
    expect(autoSaveCalls()).toHaveLength(1)
    expect(external.error).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-version-conflict"]').exists()).toBe(true)

    await tick()
    expect(autoSaveCalls()).toHaveLength(1)
  })
})
