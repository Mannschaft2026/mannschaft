import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import OrgKbPage from '~/pages/organizations/[slug]/kb.vue'

/** ナレッジベースの画面の入口（組織の入場判定と、URL の query で開く導線。CMP-261227-0017）。 */
const { http, notice, role } = vi.hoisted(() => ({
  http: vi.fn(),
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  role: { manage: true },
}))
mockNuxtImport('useApi', () => () => http)
// KB の経路は先行リリースの閉鎖対象なので、開放中として画面遷移を通す
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getAnonymousFlags: async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }],
  getPublicFlags: async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }],
}))
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: computed(() => role.manage),
  loadPermissions: vi.fn(),
}))

const AT = '2026-12-01T00:00:00'
const ORG = '/api/v1/organizations/o1'
const kbPage = {
  id: 5, scopeType: 'ORGANIZATION', scopeId: '1', parentId: null, path: '/5', depth: 0, title: '対象の頁', slug: 'p',
  body: null, icon: null, accessLevel: 'ALL_MEMBERS', status: 'PUBLISHED', viewCount: 0, createdBy: 1, lastEditedBy: 1,
  version: 1, createdAt: AT, updatedAt: AT, pinned: false, favorited: false,
}
let denied = false
const urls = () => http.mock.calls.map((c) => String(c[0]))
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function open(query: string) {
  wrapper = await mountSuspended(OrgKbPage, {
    route: `/organizations/o1/kb${query}`,
    global: { stubs: { Dialog: Overlay, FavoriteToggleButton: true, PageHeader: true } },
  })
  await flushPromises()
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const dialog = () => wrapper!.find('[role="dialog"]')
async function click(label: string) {
  const found = wrapper!.findAll('button').filter((b) => b.text() === label)
  expect(found.length, label).toBe(1)
  await found[0]!.trigger('click')
  await flushPromises()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  denied = false
  role.manage = true
  useState('scope-not-found').value = false
  // route の middleware: 'auth' を通す
  useAuthStore().$patch({ user: { id: 1 } as never })
  http.mockImplementation(async (url: string) => {
    if (url === ORG) {
      if (denied) throw Object.assign(new Error('x'), { statusCode: 403 })
      return { data: { id: 'o1' } }
    }
    if (url === `${ORG}/knowledge-base/pages/5`) return { data: kbPage }
    return { data: [] }
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

// 最初の画面遷移は各プラグインの準備を含むので時間がかかる
describe('組織の画面の入場判定', { timeout: 30_000 }, () => {
  it('AC-25 部外者は「見つかりません」にし、ナレッジベースの API を呼ばない', async () => {
    denied = true
    await open('?page=5')
    expect(useState('scope-not-found').value).toBe(true)
    expect(urls().filter((u) => u.includes('/knowledge-base'))).toEqual([])
    expect(text()).not.toContain('新規ページ')
  })
})

describe('URL の query で開く', { timeout: 30_000 }, () => {
  it('AC-27 page のページを開き、一覧へ戻ると query を消して再び開かない', async () => {
    await open('?page=5')
    expect(text()).toContain('対象の頁')
    expect(dialog().exists()).toBe(false)
    await click('一覧へ戻る')
    await vi.waitFor(() => expect(useRoute().query.page).toBeUndefined())
    await flushPromises()
    expect(text()).not.toContain('対象の頁')
  })

  it('AC-27 mode=edit は管理者なら編集を開き、mode を query から消す', async () => {
    await open('?page=5&mode=edit')
    expect(dialog().text()).toContain('ページを編集')
    await vi.waitFor(() => expect(useRoute().query.mode).toBeUndefined())
    await click('キャンセル')
    expect(dialog().exists()).toBe(false)
  })

  it('AC-27 管理者でなければ mode=edit でも編集を開かない', async () => {
    role.manage = false
    await open('?page=5&mode=edit')
    expect(text()).toContain('対象の頁')
    expect(dialog().exists()).toBe(false)
  })

  it.each(['abc', '-1', '0', '1.5', '5x'])('AC-27 正の整数でない page=%s は無視する', async (value) => {
    await open(`?page=${value}`)
    expect(urls().filter((u) => u.includes('/pages/'))).toEqual([])
    expect(text()).toContain('ページがありません')
  })
})
