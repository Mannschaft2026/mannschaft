import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent } from 'vue'
import DashboardAnnouncements from './DashboardAnnouncements.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261224-0722 AC10b: ダッシュボード応答（作者 ID を持たず mine を返す形）を、実物の adapter・ウィジェット・
 * 項目・useRoleAccess に通して、×とピンの表示を確かめる。応答の形は BE の
 * AnnouncementDashboardMineIT と DashboardService#toAnnouncementFeedMap に合わせる。
 */
const state = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => state.api)

function notice(id: number, scopeType: 'TEAM' | 'ORGANIZATION', mine: boolean) {
  return {
    id, scope_type: scopeType, scope_id: scopeType === 'TEAM' ? 2 : 9, content_preview_available: false,
    title_cache: `お知らせ${id}`, priority: 'NORMAL', is_pinned: false, is_read: true, expires_at: null,
    created_at: '2026-10-05T12:00:00', access_state: 'FULL', source_type: 'TIMELINE_POST', source_id: id,
    excerpt_cache: null, target_audience: null, mine,
  }
}

const Button = defineComponent({
  props: { icon: { type: String, default: '' } },
  template: '<button type="button" :class="icon"><slot /></button>',
})

let wrapper: Awaited<ReturnType<typeof mountSuspended>> | undefined
async function render(scopeType: 'TEAM' | 'ORGANIZATION') {
  wrapper = await mountSuspended(DashboardAnnouncements, {
    props: {
      scopeType, scopeId: scopeType === 'TEAM' ? '2' : '9', scopeSlug: 's',
      items: [notice(1, scopeType, true), notice(2, scopeType, false)],
    },
    global: { stubs: { Button, Menu: true, AdLabelBadge: true, AdReportModal: true, PaywallLock: true,
      Dialog: true, AnnouncementDetailModal: true, NuxtLink: true } },
  })
  await flushPromises()
}
function buttons(index: number) {
  const card = wrapper!.findAll('[data-announcement-item]')[index]!
  return {
    pin: card.find('[data-testid="announcement-pin"]').exists(),
    remove: card.find('[data-testid="announcement-remove"]').exists(),
  }
}

describe.each(['TEAM', 'ORGANIZATION'] as const)('AC10b ダッシュボード応答→%s のお知らせウィジェット', (scopeType) => {
  beforeEach(() => {
    state.api.mockReset()
    useAuthStore().user = { id: 7, email: 'a@example.com', fullName: '私', profileImageUrl: null }
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('非管理者は mine の項目だけ×が出る（ピンは出ない）', async () => {
    state.api.mockResolvedValue({ data: { roleName: 'MEMBER', permissions: [], scopeAdmin: false } })
    await render(scopeType)
    expect(buttons(0)).toEqual({ pin: false, remove: true })
    expect(buttons(1)).toEqual({ pin: false, remove: false })
  })

  it('MC を持つ DEPUTY_ADMIN は全項目に×とピンが出る', async () => {
    state.api.mockResolvedValue({ data: { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_CONTENT'], scopeAdmin: false } })
    await render(scopeType)
    expect(buttons(0)).toEqual({ pin: true, remove: true })
    expect(buttons(1)).toEqual({ pin: true, remove: true })
  })
})
