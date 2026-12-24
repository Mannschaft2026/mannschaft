// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, ref } from 'vue'
import Widget from './WidgetAnnouncements.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import type { AnnouncementFeedItem } from '~/types/announcement'

// 権限取得は実物の useRoleAccess を通し、/me/permissions の応答（成功・失敗・取得前）を差し替える
const state = vi.hoisted(() => ({ api: vi.fn(), confirmRequire: vi.fn() }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: state.confirmRequire }) }))
vi.mock('~/composables/useApi', () => ({ useApi: () => state.api }))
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
const Item = defineComponent({
  props: { item: { type: Object, required: true }, showPinControl: Boolean, canRemove: Boolean },
  template: '<div :data-testid="`item-${item.id}`" :data-pin="String(showPinControl)" :data-remove="String(canRemove)" />',
})

function make(id: number, author: AnnouncementFeedItem['author'], scopeId: string | number = 2): AnnouncementFeedItem {
  return {
    id, scopeType: 'TEAM', scopeId, sourceType: 'BLOG_POST', sourceId: id, sourceUrl: null, title: `項目${id}`,
    excerpt: null, priority: 'NORMAL', isPinned: false, pinnedAt: null, visibility: 'PUBLIC', author,
    sourceMeta: null, isRead: true, startsAt: null, expiresAt: null, createdAt: '2026-10-05T12:00:00',
  } as AnnouncementFeedItem
}
const me = { id: 7, displayName: '私', avatarUrl: null }
const other = { id: 8, displayName: '他人', avatarUrl: null }

let wrapper: VueWrapper | undefined
function render() {
  wrapper = mount(Widget, {
    props: { scopeType: 'TEAM', scopeId: '2', initialItems: [make(1, me), make(2, other), make(3, null), make(4, me, 99)] },
    global: { stubs: { DashboardWidgetCard: Card, AnnouncementItem: Item, Button: true,
      NuxtLink: true, PageLoading: true, DashboardErrorState: true, DashboardEmptyState: true, AnnouncementDetailModal: true } },
  })
  return wrapper
}
function flags(id: number) {
  const el = wrapper!.get(`[data-testid="item-${id}"]`)
  return { pin: el.attributes('data-pin'), remove: el.attributes('data-remove') }
}

function permissions(roleName: string, list: string[] = [], scopeAdmin = roleName === 'ADMIN') {
  state.api.mockResolvedValue({ data: { roleName, permissions: list, scopeAdmin } })
}

const NONE = { pin: 'false', remove: 'false' }
const OWN = { pin: 'false', remove: 'true' }
const BOTH = { pin: 'true', remove: 'true' }

describe('WidgetAnnouncements: ピン留め/解除の出し分け（CMP-261224-0722 AC10）', () => {
  beforeEach(() => {
    state.api.mockReset()
    state.confirmRequire.mockReset()
    setActivePinia(createPinia())
    useAuthStore().user = { id: 7, email: 'a@example.com', fullName: '私', profileImageUrl: null }
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('初期表示で権限を1回だけ取得する（項目数に比例しない）', async () => {
    permissions('MEMBER')
    render()
    await flushPromises()
    expect(state.api.mock.calls).toEqual([['/api/v1/teams/2/me/permissions']])
  })

  it('非管理者は他人のものに×もピンも無く、自分のものは×のみ、作者 null は無し', async () => {
    permissions('MEMBER')
    render()
    await flushPromises()
    expect(flags(1)).toEqual(OWN)
    expect(flags(2)).toEqual(NONE)
    expect(flags(3)).toEqual(NONE)
  })

  it('ADMIN はスコープ内の全項目（作者 null を含む）でピン留めと解除ができる', async () => {
    permissions('ADMIN')
    render()
    await flushPromises()
    for (const id of [1, 2, 3]) expect(flags(id)).toEqual(BOTH)
  })

  it('D+（MANAGE_CONTENT を持つ DEPUTY_ADMIN）は全項目でピン留めと解除ができる', async () => {
    permissions('DEPUTY_ADMIN', ['MANAGE_CONTENT'])
    render()
    await flushPromises()
    for (const id of [1, 2, 3]) expect(flags(id)).toEqual(BOTH)
  })

  it.each([['D0（DEPUTY_ADMIN で MC 無し）', 'DEPUTY_ADMIN', []], ['M+（MC を持つ MEMBER）', 'MEMBER', ['MANAGE_CONTENT']]])(
    '%s は他人のものに何も出ず、自分のものは×のみ', async (_label, role, list) => {
      permissions(role as string, list as string[])
      render()
      await flushPromises()
      expect(flags(1)).toEqual(OWN)
      expect(flags(2)).toEqual(NONE)
      expect(flags(3)).toEqual(NONE)
    })

  it('権限の取得前は管理系のボタンを出さない（本人の×は出る）', () => {
    state.api.mockReturnValue(new Promise(() => {}))
    render()
    expect(flags(1)).toEqual(OWN)
    expect(flags(2)).toEqual(NONE)
  })

  it('権限の取得に失敗したら管理系のボタンを出さない（本人の×は出る）', async () => {
    state.api.mockRejectedValue({ statusCode: 500 })
    render()
    await flushPromises()
    expect(flags(1)).toEqual(OWN)
    expect(flags(2)).toEqual(NONE)
  })

  it('他スコープの項目には、著者本人・ADMIN でも何も出ない', async () => {
    permissions('ADMIN')
    render()
    await flushPromises()
    expect(flags(4)).toEqual(NONE)
  })

  async function pressRemove(id: number) {
    permissions('MEMBER')
    render()
    await flushPromises()
    state.api.mockClear()
    wrapper!.findAllComponents(Item)[0]!.vm.$emit('delete', id)
    await flushPromises()
  }

  it('×を押すと確認が出て、承認しなければ API を呼ばない', async () => {
    await pressRemove(1)
    expect(state.confirmRequire).toHaveBeenCalledTimes(1)
    expect(state.confirmRequire.mock.calls[0]![0]).toMatchObject({
      message: 'announcement.remove_from_announcements', header: 'dialog.confirm_title',
    })
    expect(state.api).not.toHaveBeenCalled()
    expect(wrapper!.emitted('unavailable')).toBeUndefined()
    expect(flags(1)).toEqual(OWN)
  })

  it('承認すると解除し、親へ反映する', async () => {
    await pressRemove(1)
    state.api.mockResolvedValue({})
    await state.confirmRequire.mock.calls[0]![0].accept()
    await flushPromises()
    expect(state.api.mock.calls).toEqual([['/api/v1/teams/2/announcements/1', { method: 'DELETE' }]])
    expect(wrapper!.emitted('unavailable')).toEqual([[1]])
    expect(wrapper!.find('[data-testid="item-1"]').exists()).toBe(false)
  })
})
