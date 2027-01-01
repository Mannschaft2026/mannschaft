import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ConfirmDialog from 'primevue/confirmdialog'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import TeamSubmissions from '~/pages/teams/[slug]/forms/submissions/[templateId].vue'
import { answerConfirm, apiMock, calls, paged, press, submissionOf, templateOf, useJapanese } from '../../helpers/formsAdmin'

/** CMP-261226-0551: 回答側の一覧と管理側の詳細のつなぎ目を、部品は本物のまま通しで確かめる。 */
const { notify, route } = vi.hoisted(() => ({
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() },
  route: { params: { slug: 'my-scope', templateId: '5' } as Record<string, string>, query: {}, path: '/x', hash: '' },
}))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoute', () => () => route)

const BASE = '/api/v1/teams/42'
let status = 'SUBMITTED'

beforeAll(useJapanese)
beforeEach(() => {
  status = 'SUBMITTED'
  apiMock.mockReset()
  apiMock.mockImplementation(async (url, options) => {
    const path = url.split('?')[0]!
    if (path === '/api/v1/teams/my-scope') return { data: { id: 'my-scope', numericId: 42 } }
    if (path === '/api/v1/teams/my-scope/me/permissions') return { data: { roleName: 'ADMIN', permissions: [], scopeAdminOrDeputy: true } }
    if (options?.method === 'POST') {
      status = 'APPROVED'
      return { data: submissionOf({ status }) }
    }
    if (path === `${BASE}/form-templates/5/submissions`) return paged([submissionOf({ status })])
    if (path === `${BASE}/form-submissions/9`) return { data: submissionOf({ status }) }
    return { data: templateOf({ status: 'PUBLISHED' }) }
  })
})

describe('提出の一覧から承認まで', () => {
  it('一覧の「提出内容を見る」→ 詳細 → 承認の確認 → API → 一覧の取り直し', async () => {
    const Host = defineComponent({ setup: () => () => h('div', [h(TeamSubmissions), h(ConfirmDialog)]) })
    const w = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
    await flushPromises()
    expect(w.find('tbody').text()).toContain('提出済')

    await press(w, '提出内容を見る')
    expect(calls()).toContain(`GET ${BASE}/form-submissions/9`)
    await press(w, '承認')
    expect(calls().filter(c => c.startsWith('POST'))).toEqual([])
    await answerConfirm(w, true)

    expect(calls().filter(c => c.startsWith('POST'))).toEqual([`POST ${BASE}/form-templates/5/submissions/9/approve`])
    expect(calls().filter(c => c === `GET ${BASE}/form-templates/5/submissions`)).toHaveLength(2)
    expect(w.find('tbody').text()).toContain('承認済')
    w.unmount()
  })

  it('確認の「はい」を連打しても承認は1回（M3）', async () => {
    const Host = defineComponent({ setup: () => () => h('div', [h(TeamSubmissions), h(ConfirmDialog)]) })
    const w = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
    await flushPromises()
    await press(w, '提出内容を見る')
    await press(w, '承認')
    const accept = w.find('.p-confirmdialog-accept-button').element as HTMLButtonElement
    accept.click()
    await flushPromises()
    accept.click()
    await flushPromises()
    expect(calls().filter(c => c.startsWith('POST'))).toHaveLength(1)
    w.unmount()
  })
})
