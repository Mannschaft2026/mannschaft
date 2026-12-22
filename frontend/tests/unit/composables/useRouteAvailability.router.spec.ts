// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useRouteAvailability } from '~/composables/useRouteAvailability'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 先行リリース A4-2（CMP-261201-2347）検分指摘 3: ルーターは composable の生成時（setup 文脈）に取り、判定関数の中では
 * 取りに行かない。setup の外（イベントハンドラ・後からの呼び出し）で判定しても、生成時のルーターで名前付きルートを解決できる。
 */

function setup() {
  const pinia = createPinia()
  setActivePinia(pinia)
  useFeatureFlagStore().closureState = 'closed'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/my/charts', name: 'charts', component: { render: () => null } },
      { path: '/todos', name: 'todos', component: { render: () => null } },
    ],
  })
  let api: ReturnType<typeof useRouteAvailability> | undefined
  const Probe = defineComponent({
    setup() {
      api = useRouteAvailability()
      return () => h('div')
    },
  })
  const wrapper = mount(Probe, { global: { plugins: [pinia, router] } })
  return { api: api!, wrapper }
}

describe('useRouteAvailability のルーター取得', () => {
  it('setup の外から呼んでも、生成時のルーターで名前付きルートを解決して判定する', () => {
    const { api, wrapper } = setup()
    wrapper.unmount()
    expect(api.isRouteAvailable({ name: 'charts' })).toBe(false)
    expect(api.isRouteAvailable({ name: 'todos' })).toBe(true)
  })

  it('絶対パスの文字列はルーターを使わずに判定する', () => {
    const { api } = setup()
    expect(api.isRouteAvailable('/my/charts?x=1')).toBe(false)
    expect(api.isRouteAvailable('https://example.com/my/charts')).toBe(true)
  })
})
