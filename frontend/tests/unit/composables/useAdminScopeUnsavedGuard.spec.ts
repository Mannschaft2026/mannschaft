// @vitest-environment happy-dom
/**
 * CMP-260902-1016 AC-7（Codex 10 回目検分 P2-b）: 未保存の確認は 1 回の遷移につき 1 回だけ。
 *
 * Nuxt の自動インポートの onBeforeRouteLeave / onBeforeRouteUpdate はどちらもルーターの beforeEach に登録されるため、
 * 両方使うと、別スコープ／別ページへの移動で最初の確認を了承した後に changesAdminScopeQuery も true になり、
 * 同じ確認がもう一度出ていた。登録したガードを個別に呼ばず、実際のルーター遷移（createRouter + memory history）で
 * 確認ダイアログの呼び出し回数を検証する。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import type { VueWrapper } from '@vue/test-utils'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import type { Router } from 'vue-router'
import { useAdminScopeUnsavedGuard } from '~/composables/useAdminScopeUnsavedGuard'

const mounted: VueWrapper[] = []
afterEach(() => {
  while (mounted.length > 0) mounted.pop()?.unmount()
})

async function setup(dirty: boolean, answer: boolean) {
  const confirm = vi.fn(() => answer)
  const isDirty = ref(dirty)
  const Page = defineComponent({
    setup() {
      useAdminScopeUnsavedGuard({ isDirty: () => isDirty.value, confirm })
      return () => h('div', 'page')
    },
  })
  const Other = defineComponent({ render: () => h('div', 'other') })
  const router: Router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/admin/receipt-settings', component: Page },
      { path: '/dashboard', component: Other },
    ],
  })
  await router.push('/admin/receipt-settings?scope=organizations&scopeId=7')
  await router.isReady()
  mounted.push(mount(defineComponent({ render: () => h(RouterView) }), { global: { plugins: [router] } }))
  await flushPromises()
  return { router, confirm }
}

describe('AC-7 Codex10 P2-b: 未保存の確認は 1 回の遷移につき 1 回', () => {
  it('AC-7 Codex10 P2-b: 別スコープへの遷移（了承）で確認は 1 回だけ', async () => {
    const { router, confirm } = await setup(true, true)
    await router.push('/admin/receipt-settings?scope=organizations&scopeId=8')
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.query.scopeId).toBe('8')
  })

  it('AC-7 Codex10 P2-b: 別ページへの離脱（了承）で確認は 1 回だけ', async () => {
    const { router, confirm } = await setup(true, true)
    await router.push('/dashboard')
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.path).toBe('/dashboard')
  })

  it('AC-7 Codex10 P2-b: 拒否すると遷移せず、別スコープ・別ページとも確認は各 1 回', async () => {
    const { router, confirm } = await setup(true, false)
    await router.push('/admin/receipt-settings?scope=organizations&scopeId=8')
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.query.scopeId).toBe('7')
    await router.push('/dashboard')
    expect(confirm).toHaveBeenCalledTimes(2)
    expect(router.currentRoute.value.path).toBe('/admin/receipt-settings')
  })

  it('AC-7 Codex10 P2-b: 種別だけ違うスコープ（組織 7 → チーム 7）でも確認は 1 回', async () => {
    const { router, confirm } = await setup(true, true)
    await router.push('/admin/receipt-settings?scope=teams&scopeId=7')
    expect(confirm).toHaveBeenCalledTimes(1)
  })

  it('AC-7 Codex10 P2-b: スコープが変わらないクエリ変更・未編集なら確認しない', async () => {
    const dirty = await setup(true, false)
    await dirty.router.push('/admin/receipt-settings?scope=organizations&scopeId=7&tab=x')
    expect(dirty.confirm).not.toHaveBeenCalled()
    const clean = await setup(false, false)
    await clean.router.push('/admin/receipt-settings?scope=organizations&scopeId=8')
    await clean.router.push('/dashboard')
    expect(clean.confirm).not.toHaveBeenCalled()
  })
})
