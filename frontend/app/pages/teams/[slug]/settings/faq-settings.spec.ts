// @vitest-environment happy-dom
import { beforeEach, describe, expect, it } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import TeamPage from './faq-settings.vue'
import OrganizationPage from '~/pages/organizations/[slug]/settings/faq-settings.vue'

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'sample' } }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: async () => ({ data: { id: 'team-one', numericId: 1 } }) }))
const nuxtStates = new Map<string, unknown>()
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!nuxtStates.has(key)) nuxtStates.set(key, ref(init?.()))
  return nuxtStates.get(key)
})

mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: () => {} }))
mockNuxtImport('useToast', () => () => ({ add: () => {} }))
beforeEach(() => nuxtStates.clear())

async function mountPage(scope: 'team' | 'organization') {
  const page = scope === 'team' ? TeamPage : OrganizationPage
  const wrapper = mount(
    defineComponent({
      setup: () => ({ page }),
      template: '<Suspense><component :is="page" /></Suspense>',
    }),
    {
      global: {
        stubs: {
          BackButton: true,
          FaqSettingsEditor: true,
          ScopeNotFound: true,
          LoadingBounce: true,
          DashboardErrorState: true,
        },
      },
    },
  )
  await flushPromises()
  return wrapper
}

for (const scope of ['team', 'organization'] as const) {
  describe(`${scope}の FAQ 設定ページ`, () => {
    it('設定ハブへ戻る導線がある（ハブから入った画面を行き止まりにしない）', async () => {
      const wrapper = await mountPage(scope)
      const prefix = scope === 'team' ? '/teams' : '/organizations'
      expect(wrapper.find('back-button-stub').attributes('to')).toBe(`${prefix}/sample/admin/settings`)
    })
  })
}
