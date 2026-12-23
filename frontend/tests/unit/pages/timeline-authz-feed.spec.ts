import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, reactive, ref, type Component } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamTimeline from '~/pages/teams/[slug]/timeline.vue'
import OrgTimeline from '~/pages/organizations/[slug]/timeline.vue'
import { ACTORS, VIEWER_ID, permissionsResponse, timelinePost, timelineStubs, type Actor } from '../helpers/timelineAuthzFixtures'

/**
 * TEAM・ORG タイムライン画面の操作の入口（CMP-261216-0922 AC-24）。BE の資格:
 * 新規投稿=MEMBER 以上、返信・リアクション=GUEST 以外、編集=本人、削除=本人・ADMIN・MANAGE_POSTS 付き DEPUTY、
 * ピン=ADMIN・MANAGE_POSTS 付き DEPUTY。
 */
const mocks = vi.hoisted(() => ({ api: vi.fn(), shell: null as unknown, showError: vi.fn(), confirm: vi.fn() }))
const auth = reactive({ currentUser: { id: 7 }, user: { id: 7 } })
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'scope-a' }, query: {} }))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true, locale: ref('ja') }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError, showSuccess: vi.fn() }))
mockNuxtImport('useUndoToast', () => () => ({ showUndoToast: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.showError }))
mockNuxtImport('useConfirm', () => () => ({ require: mocks.confirm }))
vi.mock('~/composables/useTeamShellContext', () => ({ useTeamShellContext: () => mocks.shell }))
vi.mock('~/composables/useOrgShellContext', () => ({ useOrgShellContext: () => mocks.shell }))

const Form = defineComponent({ name: 'TimelinePostForm', template: '<div data-testid="composer-stub" />' })
const stubs = { ...timelineStubs, TimelinePostForm: Form, PageLoading: true, PageHeader: true, LoadingBounce: true }

let wrapper: VueWrapper | undefined
let current: Actor | 'failure'

beforeEach(() => {
  mocks.showError.mockReset()
  mocks.confirm.mockReset()
  const entity = ref({ id: 'scope-a', slug: 'scope-a', numericId: 101 })
  mocks.shell = { team: entity, org: entity, isAdmin: ref(false), isAdminOrDeputy: ref(false) }
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

const SCREENS = [
  { scopeType: 'TEAM' as const, component: TeamTimeline as Component, permissionUrl: '/api/v1/teams/scope-a/me/permissions' },
  { scopeType: 'ORGANIZATION' as const, component: OrgTimeline as Component, permissionUrl: '/api/v1/organizations/scope-a/me/permissions' },
]

describe.each(SCREENS)('$scopeType タイムライン画面の入口', ({ scopeType, component, permissionUrl }) => {
  async function render(actorValue: Actor | 'failure') {
    current = actorValue
    mocks.api.mockReset().mockImplementation(async (url: string) => {
      if (url === permissionUrl) {
        if (current === 'failure') throw { statusCode: 500 }
        return permissionsResponse(current)
      }
      if (url.startsWith('/api/v1/timeline/feed?')) {
        return {
          data: { pinned: [], posts: [timelinePost(11, VIEWER_ID, scopeType), timelinePost(12, 8, scopeType)] },
          meta: { nextCursor: null, hasNext: false },
        }
      }
      if (url.startsWith('/api/v1/timeline/posts/')) return { data: { posts: [] }, meta: { nextCursor: null, hasNext: false } }
      throw new Error(`想定外の API: ${url}`)
    })
    wrapper = await mountSuspended(component, { global: { stubs } })
    await flushPromises()
    return wrapper
  }
  const cards = (view: VueWrapper) => view.findAll('[data-testid="team-timeline-post"]')
  const own = (view: VueWrapper) => cards(view)[0]!
  const other = (view: VueWrapper) => cards(view)[1]!
  const menu = (card: ReturnType<typeof own>, key: string) => card.find(`[data-menu="timelineDashboard.${key}"]`).exists()

  it.each([
    [ACTORS.admin, true], [ACTORS.deputyWithout, true], [ACTORS.member, true],
    [ACTORS.supporter, false], [ACTORS.guest, false],
  ])('新規投稿欄: $name → %s', async (who, expected) => {
    const view = await render(who)
    expect(view.find('[data-testid="composer-stub"]').exists()).toBe(expected)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.member, true], [ACTORS.supporter, true], [ACTORS.guest, false],
  ])('返信の入力欄: $name → %s', async (who, expected) => {
    const view = await render(who)
    await own(view).get('[data-testid="team-timeline-reply-btn"]').trigger('click')
    await flushPromises()
    expect(view.find('[data-testid="team-timeline-comment-input"]').exists()).toBe(expected)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.member, true], [ACTORS.supporter, true], [ACTORS.guest, false],
  ])('リアクション: $name → %s', async (who, expected) => {
    const view = await render(who)
    expect(own(view).find('[data-testid="team-timeline-like"]').exists()).toBe(expected)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.deputyWithout, true], [ACTORS.member, true],
    [ACTORS.supporter, true], [ACTORS.guest, false],
  ])('本人の編集: $name → %s（他人の投稿には出さない）', async (who, expected) => {
    const view = await render(who)
    expect(own(view).find('[data-testid="timeline-post-edit"]').exists()).toBe(expected)
    expect(other(view).find('[data-testid="timeline-post-edit"]').exists()).toBe(false)
  })

  it.each([ACTORS.member, ACTORS.supporter, ACTORS.deputyWithout])('本人の削除: $name に出す', async (who) => {
    const view = await render(who)
    expect(menu(own(view), 'delete')).toBe(true)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.deputyWith, true], [ACTORS.deputyWithout, false],
    [ACTORS.member, false], [ACTORS.supporter, false], [ACTORS.guest, false],
  ])('他人の削除: $name → %s', async (who, expected) => {
    const view = await render(who)
    expect(menu(other(view), 'delete')).toBe(expected)
  })

  it.each([
    [ACTORS.admin, true], [ACTORS.deputyWith, true], [ACTORS.deputyWithout, false],
    [ACTORS.member, false], [ACTORS.supporter, false], [ACTORS.guest, false],
  ])('ピン留め: $name → %s（本人の投稿でも資格で決まる）', async (who, expected) => {
    const view = await render(who)
    expect(menu(own(view), 'pin')).toBe(expected)
    expect(menu(other(view), 'pin')).toBe(expected)
  })

  it('権限の取得に失敗したら、投稿欄・返信・リアクション・編集・他人削除・ピンを出さず、失敗を知らせる', async () => {
    const view = await render('failure')
    expect(view.find('[data-testid="composer-stub"]').exists()).toBe(false)
    expect(own(view).find('[data-testid="team-timeline-like"]').exists()).toBe(false)
    expect(own(view).find('[data-testid="timeline-post-edit"]').exists()).toBe(false)
    expect(menu(other(view), 'delete')).toBe(false)
    expect(menu(other(view), 'pin')).toBe(false)
    await own(view).get('[data-testid="team-timeline-reply-btn"]').trigger('click')
    await flushPromises()
    expect(view.find('[data-testid="team-timeline-comment-input"]').exists()).toBe(false)
    expect(mocks.showError).toHaveBeenCalled()
  })

  it('権限を外されたあと、手動更新で権限を取り直して入口を消す', async () => {
    const view = await render(ACTORS.deputyWith)
    expect(menu(other(view), 'pin')).toBe(true)
    current = ACTORS.supporter
    await view.get('[data-testid="timeline-refresh"]').trigger('click')
    await flushPromises()
    expect(view.find('[data-testid="composer-stub"]').exists()).toBe(false)
    expect(menu(other(view), 'pin')).toBe(false)
    expect(menu(other(view), 'delete')).toBe(false)
  })

  it('削除は確認を通す: キャンセルでは DELETE を送らず、承認で送る（FRONTEND_CODING_CONVENTION の削除確認）', async () => {
    const view = await render(ACTORS.admin)
    await other(view).get('[data-menu="timelineDashboard.delete"]').trigger('click')
    await flushPromises()
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(mocks.api).not.toHaveBeenCalledWith('/api/v1/timeline/posts/12', { method: 'DELETE' })

    const first = mocks.confirm.mock.calls[0]![0] as { reject?: () => void, accept: () => Promise<void> | void, message: string, header: string }
    expect(first.message).toBe('timelineDashboard.deleteConfirmMessage')
    expect(first.header).toBe('timelineDashboard.deleteConfirmHeader')
    first.reject?.()
    await flushPromises()
    expect(mocks.api).not.toHaveBeenCalledWith('/api/v1/timeline/posts/12', { method: 'DELETE' })

    await other(view).get('[data-menu="timelineDashboard.delete"]').trigger('click')
    await flushPromises()
    await (mocks.confirm.mock.calls[1]![0] as { accept: () => Promise<void> | void }).accept()
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/timeline/posts/12', { method: 'DELETE' })
  })

  it('ピン留め→解除: 次の状態をクエリで送り、応答で表示を切り替える（実機で 400 だった欠陥）', async () => {
    const view = await render(ACTORS.admin)
    let pinned = false
    const target12 = (isPinned: boolean) => {
      const base = timelinePost(12, 8, scopeType)
      return { ...base, content: { ...base.content, isPinned } }
    }
    // BE と同じく、pinned が無ければ 400。フィードはピン留め中の投稿を pinned 側に返す。
    mocks.api.mockImplementation(async (url: string, options?: { method?: string, query?: { pinned?: boolean } }) => {
      if (url === permissionUrl) return permissionsResponse(ACTORS.admin)
      if (url.startsWith('/api/v1/timeline/feed?')) {
        const post11 = timelinePost(11, VIEWER_ID, scopeType)
        return {
          data: pinned ? { pinned: [target12(true)], posts: [post11] } : { pinned: [], posts: [post11, target12(false)] },
          meta: { nextCursor: null, hasNext: false },
        }
      }
      if (url === '/api/v1/timeline/posts/12/pin' && options?.method === 'POST') {
        if (typeof options.query?.pinned !== 'boolean') throw { statusCode: 400 }
        pinned = options.query.pinned
        return { data: target12(pinned) }
      }
      if (url.startsWith('/api/v1/timeline/posts/')) return { data: { posts: [] }, meta: { nextCursor: null, hasNext: false } }
      throw new Error(`想定外の API: ${url}`)
    })
    const target = () => cards(view).find(card => card.text().includes('body-12'))!

    await target().get('[data-menu="timelineDashboard.pin"]').trigger('click')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/timeline/posts/12/pin', { method: 'POST', query: { pinned: true } })
    expect(menu(target(), 'unpin')).toBe(true)

    await target().get('[data-menu="timelineDashboard.unpin"]').trigger('click')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/timeline/posts/12/pin', { method: 'POST', query: { pinned: false } })
    expect(menu(target(), 'pin')).toBe(true)
    expect(mocks.showError).not.toHaveBeenCalled()
  })
})
