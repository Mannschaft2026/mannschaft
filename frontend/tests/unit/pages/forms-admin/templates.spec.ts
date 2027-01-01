import type { Component } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import TeamTemplates from '~/pages/teams/[slug]/forms/templates.vue'
import OrgTemplates from '~/pages/organizations/[slug]/forms/templates.vue'
import { apiMock, buttonsOf, calls, deferred, httpError, paged, press, templateOf, useJapanese } from '../../helpers/formsAdmin'

/** CMP-261226-0551: テンプレート管理画面（AC-1, 18, 19, 32）。 */
const { notify, navigate } = vi.hoisted(() => ({
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() },
  navigate: vi.fn(),
}))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'my-scope' }, query: {}, path: '/x', hash: '' }))
mockNuxtImport('navigateTo', () => navigate)

const PAGES: [string, Component, string][] = [
  ['teams', TeamTemplates, 'チーム'],
  ['organizations', OrgTemplates, '組織'],
]

function server(scope: string, role: string | Error | Promise<unknown>, over: { detail?: unknown } = {}) {
  apiMock.mockImplementation(async (url) => {
    const path = url.split('?')[0]!
    if (path === `/api/v1/${scope}/my-scope`) {
      if (over.detail instanceof Error) throw over.detail
      return { data: { id: 'my-scope', numericId: 42 } }
    }
    if (path === `/api/v1/${scope}/my-scope/me/permissions`) {
      if (role instanceof Error) throw role
      if (role instanceof Promise) return role
      return { data: { roleName: role, permissions: [], scopeAdminOrDeputy: role !== 'MEMBER' } }
    }
    if (path.endsWith('/form-templates')) return paged([templateOf({ status: 'PUBLISHED' })])
    return { data: templateOf() }
  })
}
const formCalls = () => calls().filter(c => c.includes('/form-'))

async function render(component: Component) {
  const wrapper = await mountSuspended(component, { global: { stubs: { teleport: true } } })
  await flushPromises()
  return wrapper
}

beforeAll(useJapanese)
beforeEach(() => {
  apiMock.mockReset()
  navigate.mockReset()
  Object.values(notify).forEach(f => f.mockReset())
})

describe.each(PAGES)('%s のテンプレート管理', (scope, component) => {
  const BASE = `/api/v1/${scope}/42/form-templates`

  it('slug ではなく番号を API に渡し、作成ボタンを出す', async () => {
    server(scope, 'ADMIN')
    const w = await render(component)
    expect(formCalls()).toEqual([`GET ${BASE}`])
    expect(buttonsOf(w, 'テンプレート作成')).toHaveLength(1)
  })

  it('番号の解決に失敗したらエラーと再試行を出し、再試行で表示する', async () => {
    server(scope, 'ADMIN', { detail: httpError(500) })
    const w = await render(component)
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(formCalls()).toEqual([])
    server(scope, 'ADMIN')
    await press(w, '再試行')
    expect(formCalls()).toEqual([`GET ${BASE}`])
  })

  it('一般メンバーには forbidden を出し、管理 API を呼ばない', async () => {
    server(scope, 'MEMBER')
    const w = await render(component)
    expect(w.text()).toContain('この画面をご利用いただけません')
    expect(buttonsOf(w, 'テンプレート作成')).toHaveLength(0)
    expect(formCalls()).toEqual([])
  })

  it('権限の取得中と取得失敗では管理 API を呼ばない', async () => {
    const pending = deferred<unknown>()
    server(scope, pending.promise)
    await render(component)
    expect(formCalls()).toEqual([])
    server(scope, httpError(500))
    const failed = await render(component)
    expect(failed.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(formCalls()).toEqual([])
    pending.resolve({ data: { roleName: 'MEMBER', permissions: [] } })
    await flushPromises()
  })

  it('「提出を見る」は提出の画面へ移る', async () => {
    server(scope, 'DEPUTY_ADMIN')
    const w = await render(component)
    await press(w, '提出を見る')
    expect(navigate).toHaveBeenCalledWith(`/${scope}/my-scope/forms/submissions/5`)
  })
})
