// @vitest-environment happy-dom
import { beforeEach, describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, RouterLink } from 'vue-router'
import GuardedLink from '~/components/GuardedLink.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'

/**
 * 先行リリース A4-2 T1（CMP-261201-2347）: `<GuardedLink>` は閉鎖中・不可ならリンクごと描かない。
 */

function mountLink(to: string | { path: string }, closure: ClosureState) {
  const pinia = createPinia()
  setActivePinia(pinia)
  useFeatureFlagStore().closureState = closure
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }],
  })
  return mount(
    {
      components: { GuardedLink },
      template:
        '<div><GuardedLink :to="to" class="link-class" data-testid="guarded">label</GuardedLink></div>',
      data: () => ({ to }),
    },
    { global: { plugins: [pinia, router], stubs: { NuxtLink: RouterLink } } },
  )
}

describe('GuardedLink', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('範囲内のリンクは NuxtLink として描き、属性と中身を渡す', () => {
    const wrapper = mountLink('/todos', 'unknown')
    const a = wrapper.get('[data-testid="guarded"]')
    expect(a.element.tagName).toBe('A')
    expect(a.attributes('href')).toBe('/todos')
    expect(a.classes()).toContain('link-class')
    expect(a.text()).toBe('label')
  })

  it.each<ClosureState>(['closed', 'unknown'])(
    '閉鎖状態 %s では閉鎖先のリンクを描かない',
    (state) => {
      const wrapper = mountLink('/my/charts', state)
      expect(wrapper.find('a').exists()).toBe(false)
      expect(wrapper.text()).toBe('')
    },
  )

  it('(AC-2) 閉鎖が開なら閉鎖先のリンクも描く', () => {
    const wrapper = mountLink({ path: '/my/charts' }, 'open')
    expect(wrapper.get('a').attributes('href')).toBe('/my/charts')
  })
})
