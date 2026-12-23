import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { reactive, ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DetailPage from '~/pages/timeline/[postId].vue'
import { ACTORS, VIEWER_ID, permissionsResponse, timelinePost, timelineStubs, type Actor } from '../helpers/timelineAuthzFixtures'

/**
 * TEAM・ORG の投稿詳細画面の操作の入口（CMP-261216-0922 AC-24）。詳細 API の投稿元は slug を持たないので、
 * 画面が所属一覧から slug を引いて権限を取得する。新規投稿欄はこの画面に置かない。
 */
const mocks = vi.hoisted(() => ({ api: vi.fn(), showError: vi.fn(), confirm: vi.fn() }))
const auth = reactive({ currentUser: { id: 7 }, user: { id: 7 } })
mockNuxtImport('useRoute', () => () => ({ params: { postId: '11' }, query: {} }))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true, locale: ref('ja') }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError, showSuccess: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.showError }))
mockNuxtImport('useConfirm', () => () => ({ require: mocks.confirm }))

const stubs = { ...timelineStubs, PageLoading: true }
let wrapper: VueWrapper | undefined

beforeEach(() => { mocks.showError.mockReset(); mocks.confirm.mockReset() })
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

const SCREENS = [
  { scopeType: 'TEAM' as const, listUrl: '/api/v1/me/teams?includeArchived=true', permissionUrl: '/api/v1/teams/scope-a/me/permissions' },
  { scopeType: 'ORGANIZATION' as const, listUrl: '/api/v1/me/organizations?includeArchived=true', permissionUrl: '/api/v1/organizations/scope-a/me/permissions' },
]

describe.each(SCREENS)('$scopeType 投稿詳細画面の入口', ({ scopeType, listUrl, permissionUrl }) => {
  async function render(
    who: Actor | 'failure',
    { authorId = VIEWER_ID, inList = true }: { authorId?: number, inList?: boolean } = {},
  ) {
    mocks.api.mockReset().mockImplementation(async (url: string, options?: { method?: string }) => {
      if (url === listUrl) return { data: inList ? [{ id: 101, slug: 'scope-a' }] : [] }
      if (url === permissionUrl) {
        if (who === 'failure') throw { statusCode: 500 }
        return permissionsResponse(who)
      }
      if (url === '/api/v1/timeline/posts/11' && !options?.method) {
        const base = timelinePost(11, authorId, scopeType, null)
        return {
          data: {
            ...base,
            stats: { ...base.stats, mitayo: false, mitayoCount: 0 },
            recentReplies: [timelinePost(21, VIEWER_ID, scopeType, 'scope-a', 11), timelinePost(22, 8, scopeType, 'scope-a', 11)],
          },
        }
      }
      if (options?.method) return { data: {} }
      throw new Error(`想定外の API: ${url}`)
    })
    wrapper = await mountSuspended(DetailPage, { global: { stubs } })
    await flushPromises()
    return wrapper
  }
  const cards = (view: VueWrapper) => view.findAll('[data-testid="team-timeline-post"]')
  const main = (view: VueWrapper) => cards(view)[0]!
  const menu = (card: ReturnType<typeof main>, key: string) => card.find(`[data-menu="timelineDashboard.${key}"]`).exists()

  it.each([
    [ACTORS.admin, true], [ACTORS.member, true], [ACTORS.supporter, true], [ACTORS.guest, false],
  ])('返信欄とリアクション: $name → %s', async (who, expected) => {
    const view = await render(who)
    expect(view.find('[data-testid="timeline-reply-form"]').exists()).toBe(expected)
    expect(main(view).find('[data-testid="team-timeline-like"]').exists()).toBe(expected)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.member, true], [ACTORS.supporter, true], [ACTORS.guest, false],
  ])('本人の編集: $name → %s', async (who, expected) => {
    const view = await render(who)
    expect(main(view).find('[data-testid="timeline-post-edit"]').exists()).toBe(expected)
  })

  it('他人の投稿には編集を出さない（ADMIN でも）', async () => {
    const view = await render(ACTORS.admin, { authorId: 8 })
    expect(main(view).find('[data-testid="timeline-post-edit"]').exists()).toBe(false)
  })

  it.each([ACTORS.member, ACTORS.supporter])('本人の削除: $name に出し、返信は本人分だけに出す', async (who) => {
    const view = await render(who)
    expect(menu(main(view), 'delete')).toBe(true)
    expect(menu(cards(view)[1]!, 'delete')).toBe(true)
    expect(menu(cards(view)[2]!, 'delete')).toBe(false)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.deputyWith, true], [ACTORS.deputyWithout, false],
    [ACTORS.member, false], [ACTORS.supporter, false], [ACTORS.guest, false],
  ])('他人の削除とピン留め: $name → %s', async (who, expected) => {
    const view = await render(who, { authorId: 8 })
    expect(menu(main(view), 'delete')).toBe(expected)
    expect(menu(main(view), 'pin')).toBe(expected)
    expect(menu(cards(view)[2]!, 'delete')).toBe(expected)
    expect(menu(cards(view)[2]!, 'pin')).toBe(false)
  })

  it('権限の取得に失敗したら、返信欄・リアクション・編集・他人削除・ピンを出さない', async () => {
    const view = await render('failure', { authorId: 8 })
    expect(view.find('[data-testid="timeline-reply-form"]').exists()).toBe(false)
    expect(main(view).find('[data-testid="team-timeline-like"]').exists()).toBe(false)
    expect(menu(main(view), 'delete')).toBe(false)
    expect(menu(main(view), 'pin')).toBe(false)
    expect(mocks.showError).toHaveBeenCalled()
  })

  it('直接の所属が無いとき（配下配信の受信者）は管理の入口を出さず、ORG だけ返信・リアクションを出す', async () => {
    const view = await render(ACTORS.admin, { authorId: 8, inList: false })
    const expected = scopeType === 'ORGANIZATION'
    expect(view.find('[data-testid="timeline-reply-form"]').exists()).toBe(expected)
    expect(main(view).find('[data-testid="team-timeline-like"]').exists()).toBe(expected)
    expect(menu(main(view), 'delete')).toBe(false)
    expect(menu(main(view), 'pin')).toBe(false)
  })

  it('削除は確認を通す: キャンセルでは DELETE を送らず、承認で送る（FRONTEND_CODING_CONVENTION の削除確認）', async () => {
    const view = await render(ACTORS.member)
    await main(view).get('[data-menu="timelineDashboard.delete"]').trigger('click')
    await flushPromises()
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(mocks.api).not.toHaveBeenCalledWith('/api/v1/timeline/posts/11', { method: 'DELETE' })

    const first = mocks.confirm.mock.calls[0]![0] as { reject?: () => void, accept: () => Promise<void> | void, message: string, header: string }
    expect(first.message).toBe('timelineDashboard.deleteConfirmMessage')
    expect(first.header).toBe('timelineDashboard.deleteConfirmHeader')
    first.reject?.()
    await flushPromises()
    expect(mocks.api).not.toHaveBeenCalledWith('/api/v1/timeline/posts/11', { method: 'DELETE' })

    await main(view).get('[data-menu="timelineDashboard.delete"]').trigger('click')
    await flushPromises()
    await (mocks.confirm.mock.calls[1]![0] as { accept: () => Promise<void> | void }).accept()
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/timeline/posts/11', { method: 'DELETE' })
  })

  it('ピン留め→解除: 次の状態をクエリで送り、応答で表示を切り替える（実機で 400 だった欠陥）', async () => {
    const view = await render(ACTORS.admin, { authorId: 8 })
    let pinned = false
    const main11 = () => {
      const base = timelinePost(11, 8, scopeType, null)
      return { ...base, content: { ...base.content, isPinned: pinned } }
    }
    // BE と同じく、pinned が無ければ 400。
    mocks.api.mockImplementation(async (url: string, options?: { method?: string, query?: { pinned?: boolean } }) => {
      if (url === listUrl) return { data: [{ id: 101, slug: 'scope-a' }] }
      if (url === permissionUrl) return permissionsResponse(ACTORS.admin)
      if (url === '/api/v1/timeline/posts/11' && !options?.method) {
        return { data: { ...main11(), stats: { ...main11().stats, mitayo: false, mitayoCount: 0 }, recentReplies: [] } }
      }
      if (url === '/api/v1/timeline/posts/11/pin' && options?.method === 'POST') {
        if (typeof options.query?.pinned !== 'boolean') throw { statusCode: 400 }
        pinned = options.query.pinned
        return { data: main11() }
      }
      throw new Error(`想定外の API: ${url}`)
    })

    await main(view).get('[data-menu="timelineDashboard.pin"]').trigger('click')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/timeline/posts/11/pin', { method: 'POST', query: { pinned: true } })
    expect(menu(main(view), 'unpin')).toBe(true)

    await main(view).get('[data-menu="timelineDashboard.unpin"]').trigger('click')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/timeline/posts/11/pin', { method: 'POST', query: { pinned: false } })
    expect(menu(main(view), 'pin')).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
  })
})
