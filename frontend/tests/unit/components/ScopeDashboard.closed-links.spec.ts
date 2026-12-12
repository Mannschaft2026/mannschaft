import { beforeEach, describe, expect, it } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ScopeDashboard from '~/components/ScopeDashboard.vue'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 先行リリース A4-2 T4（CMP-261201-2347）: 遷移先が閉鎖先（範囲外）のナビ型ウィジェットは、
 * 閉鎖中・閉鎖状態が未取得のときはカードごと出さない（押しても何も起きないカードを残さない）。開放中は従来どおり。
 */
function widget(key: string) {
  return { key, icon: 'pi pi-star', labelKey: `label.${key}`, descriptionKey: `desc.${key}`, scope: ['team'] }
}
const widgets = ['todos', 'team-match-summary', 'org-tournament-summary'].map(widget)

mockNuxtImport('useDashboardWidgets', () => () => ({
  availableWidgets: ref(widgets),
  sortedWidgets: ref(widgets),
  visibleWidgets: ref(widgets),
  isVisible: () => true,
  toggleWidget: () => {},
  reorder: () => {},
  hiddenKeys: ref(new Set()),
  orderedKeys: ref(widgets.map((w) => w.key)),
  ready: ref(true),
}))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  isVisible: () => true,
  ready: ref(true),
  error: ref(null),
  refresh: () => {},
}))

const stubs = {
  DashboardScopeAccordion: {
    props: ['widgets'],
    template: '<div><slot :widgets="widgets" /></div>',
  },
}

function setClosure(state: ClosureState) {
  const store = useFeatureFlagStore()
  store.closureState = state
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
}

async function mountDashboard() {
  const wrapper = await mountSuspended(ScopeDashboard, {
    props: { scopeType: 'team', scopeId: 'fc' },
    global: { stubs },
  })
  await flushPromises()
  return wrapper
}

describe('ScopeDashboard（閉鎖先へ向くナビ型ウィジェット）', () => {
  beforeEach(() => setClosure('unknown'))

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では閉鎖先のウィジェットを描かず、範囲内のウィジェットは残す', async (state) => {
    setClosure(state)
    const wrapper = await mountDashboard()
    const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
    expect(hrefs).toContain('/teams/fc/todos')
    expect(hrefs).not.toContain('/teams/fc/match-analytics')
    expect(hrefs).not.toContain('/teams/fc/tournaments')
    expect(wrapper.text()).not.toContain('label.team-match-summary')
    expect(wrapper.text()).not.toContain('label.org-tournament-summary')
    expect(wrapper.text()).toContain('label.todos')
  })

  it('閉鎖が開なら閉鎖先のウィジェットも従来どおり出す', async () => {
    setClosure('open')
    const wrapper = await mountDashboard()
    const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
    expect(hrefs).toContain('/teams/fc/match-analytics')
    expect(hrefs).toContain('/teams/fc/tournaments')
    expect(wrapper.text()).toContain('label.team-match-summary')
  })
})
