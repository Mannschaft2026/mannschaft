// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createPinia, setActivePinia } from 'pinia'
import { computed, defineComponent, ref } from 'vue'
import Widget from './WidgetAnnouncements.vue'
import AnnouncementItem from './AnnouncementItem.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import type { AnnouncementFeedItem } from '~/types/announcement'

// CMP-261224-0722: ダッシュボードで×を承認して行が消えても、フォーカスを body に落とさない
const state = vi.hoisted(() => ({ api: vi.fn(), confirmRequire: vi.fn() }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => true))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => true,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn() }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: state.confirmRequire }) }))
vi.mock('~/composables/useApi', () => ({ useApi: () => state.api }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: () => '日付', fromNow: () => '現在' }) }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('nuxt/app', () => ({ useNuxtApp: () => ({ $i18n: { t: (key: string) => key }, $toast: { add: vi.fn() } }) }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: vi.fn() }) }))
vi.mock('~/composables/useAnnouncementPreview', () => ({ useAnnouncementPreview: () => ({
  state: ref('CLOSED'), preview: ref(null), paywall: ref(null), item: ref(null), error: ref(null), trigger: ref(null),
  open: vi.fn(), close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
}) }))

const Card = defineComponent({ template: '<div><slot name="header"/><slot /></div>' })
const Button = defineComponent({ template: '<button type="button"><slot /></button>' })

const me = { id: 7, displayName: '私', avatarUrl: null }
const other = { id: 8, displayName: '他人', avatarUrl: null }

function make(id: number, author: AnnouncementFeedItem['author'] = me): AnnouncementFeedItem {
  return {
    id, scopeType: 'TEAM', scopeId: '2', sourceType: 'BLOG_POST', sourceId: id, sourceUrl: null, title: `項目${id}`,
    excerpt: null, priority: 'NORMAL', isPinned: false, pinnedAt: null, visibility: 'PUBLIC', author,
    sourceMeta: null, isRead: true, startsAt: null, expiresAt: null, createdAt: '2026-10-05T12:00:00',
  } as AnnouncementFeedItem
}

let wrapper: VueWrapper | undefined

const row = (id: number) => document.querySelector<HTMLElement>(`[data-announcement-id="${id}"]`)!
const removeButton = (id: number) => row(id).querySelector<HTMLElement>('[data-testid="announcement-remove"]')!
const heading = () => document.querySelector<HTMLElement>('[data-announcement-heading]')!

async function render(items: AnnouncementFeedItem[]) {
  wrapper = mount(Widget, {
    attachTo: document.body,
    props: { scopeType: 'TEAM', scopeId: '2', initialItems: items },
    global: {
      components: { AnnouncementItem },
      stubs: { DashboardWidgetCard: Card, Button, Menu: true, AdLabelBadge: true, AdReportModal: true,
        NuxtLink: true, PageLoading: true, DashboardErrorState: true, DashboardEmptyState: true, AnnouncementDetailModal: true },
    },
  })
  await flushPromises()
}

/** ×にフォーカスして押し、確認ダイアログの承認ボタンへフォーカスが移った状態まで進める */
async function pressRemove(id: number) {
  removeButton(id).focus()
  removeButton(id).click()
  await flushPromises()
  const dialog = document.createElement('div')
  dialog.className = 'p-confirmdialog'
  dialog.innerHTML = '<button type="button"></button>'
  document.body.append(dialog)
  dialog.querySelector('button')!.focus()
  return async () => {
    await state.confirmRequire.mock.calls[0]![0].accept()
    await flushPromises()
  }
}

describe('WidgetAnnouncements: 解除後のフォーカス', () => {
  beforeEach(() => {
    state.api.mockReset()
    state.confirmRequire.mockReset()
    state.api.mockImplementation((url: string) => Promise.resolve(url.endsWith('/me/permissions')
      ? { data: { roleName: 'MEMBER', permissions: [], scopeAdmin: false } }
      : {}))
    setActivePinia(createPinia())
    useAuthStore().user = { id: 7, email: 'a@example.com', fullName: '私', profileImageUrl: null }
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    document.body.innerHTML = ''
  })

  it('途中の行を外したら、次の行の×へ移る', async () => {
    await render([make(1), make(2), make(3)])
    await (await pressRemove(2))()
    expect(document.activeElement).toBe(removeButton(3))
  })

  it('末尾の行を外したら、前の行の×へ移る', async () => {
    await render([make(1), make(2)])
    await (await pressRemove(2))()
    expect(document.activeElement).toBe(removeButton(1))
  })

  it('移る先の行に×が無ければ、その行へ移る', async () => {
    await render([make(1), make(2, other)])
    await (await pressRemove(1))()
    expect(document.activeElement).toBe(row(2))
  })

  it('行が無くなったら、ウィジェットの見出しへ移る', async () => {
    await render([make(1)])
    await (await pressRemove(1))()
    expect(document.activeElement).toBe(heading())
  })

  it('ダイアログが先に閉じて×へ戻った後に行が消えても、次の行の×へ移る', async () => {
    await render([make(1), make(2)])
    await pressRemove(1)
    let finish!: () => void
    state.api.mockReturnValue(new Promise<void>(resolve => { finish = resolve }))
    const accepted = state.confirmRequire.mock.calls[0]![0].accept()
    removeButton(1).focus()
    finish()
    await accepted
    await flushPromises()
    expect(document.activeElement).toBe(removeButton(2))
  })

  it('解除の通信中に利用者が別の場所へ移っていたら奪わない', async () => {
    await render([make(1), make(2)])
    await pressRemove(1)
    let finish!: () => void
    state.api.mockReturnValue(new Promise<void>(resolve => { finish = resolve }))
    const input = document.createElement('input')
    document.body.append(input)
    const accepted = state.confirmRequire.mock.calls[0]![0].accept()
    input.focus()
    finish()
    await accepted
    await flushPromises()
    expect(document.activeElement).toBe(input)
  })

  it('解除に失敗して行が残る場合は、フォーカスを動かさない', async () => {
    await render([make(1), make(2)])
    await pressRemove(1)
    state.api.mockRejectedValue({ statusCode: 500 })
    const accepted = state.confirmRequire.mock.calls[0]![0].accept()
    removeButton(1).focus()
    await accepted
    await flushPromises()
    expect(document.activeElement).toBe(removeButton(1))
  })
})
