// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import jaMessages from '~/locales/ja/admin_console.json'
import { mockComponent, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createPinia, setActivePinia } from 'pinia'
import TeamAdmin from './index.vue'
import OrganizationAdmin from '~/pages/organizations/[slug]/admin/index.vue'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// 陣 A4-7 T12（CMP-261217-2355）: 管理コンソールの見出しの説明と承認待ちカードの説明は、開放中だけ範囲外の機能
// （予約・予算・支払・シフト）に触れる従来の文言を出し、閉鎖中・未取得では範囲外の語を含まない閉鎖用の文言にする。
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'sample' } }))
mockNuxtImport('useAlignedScopeNumericId', () => () => ({
  alignedNumericScopeId: ref(null),
  loadError: ref(null),
  ensureLoaded: vi.fn().mockResolvedValue({ ok: true }),
}))
mockComponent('NuxtLink', async () => (await import('vue-router')).RouterLink)
mockNuxtImport('useRoleAccess', () => () => ({
  isAdmin: ref(true),
  isAdminOrDeputy: ref(true),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useScopeTabApi', () => () => ({
  getAdminActionRequired: vi.fn().mockResolvedValue({ totalPending: 0, domains: [] }),
}))

interface AdminConsoleMessages {
  adminConsole: {
    team: { subtitle: string; subtitle_closed?: string }
    organization: { subtitle: string; subtitle_closed?: string }
    cards: { approvals: { title: string; desc: string; desc_closed?: string } }
  }
}
const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
// 期待値は生の JSON から取る（vite の i18n 変換で import した JSON は AST 化され、createI18n も値を書き換えるため）
const load = (locale: string) =>
  JSON.parse(readFileSync(resolve('app/locales', locale, 'admin_console.json'), 'utf-8')) as AdminConsoleMessages
const ja = load('ja')
const FORBIDDEN = /予約|予算|支払|シフト|決済|請求|料金|有料|プラン/

beforeEach(() => {
  setActivePinia(createPinia())
  useFeatureFlagStore().flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
})

const SCOPES = [
  { name: 'teams', component: TeamAdmin, subtitle: ja.adminConsole.team },
  { name: 'organizations', component: OrganizationAdmin, subtitle: ja.adminConsole.organization },
] as const

async function render(component: typeof TeamAdmin, state: ClosureState) {
  useFeatureFlagStore().closureState = state
  const router = createRouter({ history: createMemoryHistory(), routes: [] })
  const wrapper = mount(component, {
    global: { plugins: [router, createI18n({ legacy: false, locale: 'ja', messages: { ja: jaMessages, en: {}, zh: {}, ko: {}, es: {}, de: {} } })] },
  })
  await flushPromises()
  return wrapper
}

describe('管理コンソールの文言（範囲外の語）', () => {
  it.each(SCOPES)('$name: 開放中は従来の見出しの説明と承認待ちの説明を出す', async ({ component, subtitle }) => {
    const wrapper = await render(component, 'open')
    expect(wrapper.text()).toContain(subtitle.subtitle)
    expect(wrapper.text()).toContain(ja.adminConsole.cards.approvals.desc)
  })

  it.each(SCOPES.flatMap(scope => (['closed', 'unknown'] as const).map(state => ({ ...scope, state }))))(
    '$name: 閉鎖状態 $state では範囲外に触れない閉鎖用の文言を出す', async ({ component, subtitle, state }) => {
      const wrapper = await render(component, state)
      const header = wrapper.get('header').text()
      expect(header).toContain(subtitle.subtitle_closed)
      expect(header).not.toMatch(FORBIDDEN)
      expect(wrapper.text()).toContain(ja.adminConsole.cards.approvals.title)
      expect(wrapper.text()).toContain(ja.adminConsole.cards.approvals.desc_closed)
      expect(wrapper.text()).not.toContain(ja.adminConsole.cards.approvals.desc)
      expect(ja.adminConsole.cards.approvals.desc_closed).not.toMatch(FORBIDDEN)
    })

  it.each(LOCALES)('%s: 閉鎖用の文言が 3 つともある', (locale) => {
    const messages = load(locale).adminConsole
    for (const value of [messages.team.subtitle_closed, messages.organization.subtitle_closed, messages.cards.approvals.desc_closed]) {
      expect(value?.length ?? 0).toBeGreaterThan(0)
    }
  })
})
