import { useNuxtApp } from '#app'
import { ref } from 'vue'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import SchedulePage from './schedule.vue'

const role = vi.hoisted(() => ({ admin: true, canManage: false }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' }, query: {} }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: ref(role.admin),
  roleName: ref(role.admin ? 'ADMIN' : 'MEMBER'),
  can: () => role.canManage,
  loadPermissions: vi.fn(),
}))
mockNuxtImport('useCalendarEvents', () => () => ({
  currentYear: ref(2026),
  currentMonth: ref(10),
  events: ref([]),
  loading: ref(false),
  loadEvents: vi.fn(),
  refresh: vi.fn(),
  onPrevMonth: vi.fn(),
  onNextMonth: vi.fn(),
}))
mockNuxtImport('useScheduleApi', () => () => ({}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))

async function mountPage() {
  const wrapper = await mountSuspended(SchedulePage, {
    global: {
      stubs: {
        CalendarGrid: true,
        ScheduleMobileListView: true,
        EventDetailPanel: true,
        ScheduleEventForm: true,
        DashboardEmptyState: true,
      },
    },
  })
  await wrapper.vm.$i18n.setLocale('de')
  await flushPromises()
  return wrapper
}

// 表示の追従を検査するため、辞書のcoldロードはhookで完了させる。
// 実際の言語切替と描画は各case内で行い、cold切替は実機で検証する。
beforeAll(async () => {
  const i18n = useNuxtApp().$i18n
  await Promise.all((['de', 'en', 'ja'] as const).map((locale) => i18n.loadLocaleMessages(locale)))
  // 初回マウント（ページの初回変換）も最初の case の 5 秒に収まらないことがあるため、hook 側で済ませる。
  const warmup = await mountPage()
  warmup.unmount()
})

describe('チーム予定の翻訳（CMP-261017-0854）', () => {
  beforeEach(() => {
    role.admin = true
    role.canManage = false
  })

  it('deの見出しと追加ボタンを表示し、表示中の言語変更に追従する', async () => {
    const wrapper = await mountPage()
    expect(wrapper.get('h1').text()).toBe('Terminplan')
    expect(wrapper.text()).toContain('Termin hinzufügen')

    await wrapper.vm.$i18n.setLocale('en')
    await flushPromises()
    expect(wrapper.get('h1').text()).toBe('Schedule')
    expect(wrapper.text()).toContain('Add event')
  })

  it.each([false, true])(
    'MEMBERの予定管理権限=%sに応じて翻訳済み追加ボタンを出し分ける',
    async (canManage) => {
      role.admin = false
      role.canManage = canManage
      const wrapper = await mountPage()
      expect(wrapper.text().includes('Termin hinzufügen')).toBe(canManage)
    },
  )
})
