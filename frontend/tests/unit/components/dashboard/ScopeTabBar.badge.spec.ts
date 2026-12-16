// @vitest-environment nuxt
/**
 * チーム／組織タブのチップのバッジ（CMP-261002-1602 AC2-9）。
 *
 * チップのバッジは BE の ScopeTabItemResponse.unread_count（=ScopeTabItem.unreadCount）をそのまま出す。
 * 「要対応ウィジェットの表示中件数（visibleActionCount）」とは別物。
 * - BE の unread_count → FE の unreadCount への写し（useScopeTabApi.getScopeTabs）
 * - unreadCount > 0 のときだけバッジを出し、0 のときは出さない（ScopeTabBar）
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ScopeTabBar from '~/components/dashboard/ScopeTabBar.vue'
import type { ScopeTabItem } from '~/types/dashboard-scope'

const { api, store, foldersStore } = vi.hoisted(() => ({
  api: vi.fn(),
  store: {
    tabPages: {} as Record<string, unknown>,
    tabOrders: {} as Record<string, unknown>,
    selectedTeamId: 'team-a',
    selectedOrgId: null,
    teamTabPage: 0,
    orgTabPage: 0,
    activeFolderId: null,
    lastError: null,
    persistToStorage: vi.fn(),
    loadTabs: vi.fn(),
    setFolder: vi.fn(),
  },
  foldersStore: { foldersFor: () => [] as unknown[], fetchAll: vi.fn() },
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useScopeDashboardStore', () => () => store)
mockNuxtImport('useScopeFoldersStore', () => () => foldersStore)

function chip(scopeId: string, unreadCount: number): ScopeTabItem {
  return { scopeId, slug: scopeId, scopeType: 'TEAM', name: `チーム${scopeId}`, avatarUrl: null, unreadCount, sortOrder: 0 }
}

describe('スコープタブのチップのバッジ', () => {
  beforeEach(() => {
    api.mockReset()
    store.tabOrders = {}
  })

  it('BE の unread_count を ScopeTabItem.unreadCount に写す', async () => {
    api.mockResolvedValueOnce({
      data: {
        items: [{ scope_id: 7, public_id: 'team-a', scope_type: 'TEAM', name: 'A', avatar_url: null, unread_count: 4, sort_order: 0 }],
        page: 0, page_size: 6, total_pages: 1, has_next: false, has_prev: false,
      },
    })
    const page = await useScopeTabApi().getScopeTabs('TEAM', 0)
    expect(page.items[0]?.unreadCount).toBe(4)
  })

  it('unreadCount が 1 以上のチップだけバッジに件数を出す', async () => {
    store.tabPages = {
      TEAM: { items: [chip('team-a', 3), chip('team-b', 0)], page: 0, pageSize: 6, totalPages: 1, hasNext: false, hasPrev: false },
    }
    const wrapper = await mountSuspended(ScopeTabBar, { props: { scopeType: 'TEAM' } })
    await flushPromises()
    const withUnread = wrapper.get('[data-testid="scope-tab-chip-TEAM-team-a"]')
    const withoutUnread = wrapper.get('[data-testid="scope-tab-chip-TEAM-team-b"]')
    expect(withUnread.find('.p-badge').text()).toBe('3')
    expect(withoutUnread.find('.p-badge').exists()).toBe(false)
    wrapper.unmount()
  })
})
