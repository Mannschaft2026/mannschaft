import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DataTable from 'primevue/datatable'
import Select from 'primevue/select'
import AppealsPage from '~/pages/admin/appeals.vue'
import FeedbacksPage from '~/pages/admin/feedbacks.vue'
import SystemFeedbacksPage from '~/pages/system-admin/feedbacks.vue'
import type { ModerationAppeal } from '~/types/moderation'

/**
 * 異議申立て・フィードバック画面と BE の契約の回帰テスト。
 * composable は差し替えず HTTP 層（useApi）だけを差し替え、URL・body と画面の表示を BE の応答の形で確かめる。
 */
const { apiMock, errorMock } = vi.hoisted(() => ({ apiMock: vi.fn(), errorMock: vi.fn() }))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: errorMock, info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useAdminScopeGuard', () => () => ({ ready: ref(true) }))

type Options = { method?: string; body?: Record<string, unknown> }

const appeal = (over: Partial<ModerationAppeal> = {}): ModerationAppeal => ({
  id: 1, userId: 9, displayName: '山田太郎', reportId: 42, actionId: 77, status: 'PENDING',
  appealReason: '誤通報です', reviewedBy: null, reviewNote: null, reviewedAt: null,
  createdAt: '2026-12-01T01:00:00Z', ...over,
})
const feedback = (over: Record<string, unknown> = {}) => ({
  id: 5, scopeType: 'TEAM', scopeId: 1, category: 'BUG', title: 'ログインできない', body: '本文', isAnonymous: false,
  submittedBy: 9, status: 'OPEN', adminResponse: null, respondedBy: null, respondedAt: null,
  isPublicResponse: false, voteCount: 2, createdAt: '2026-12-01T10:00:00', updatedAt: '2026-12-01T10:00:00', ...over,
})
const paged = (data: unknown[], page = 0, total = data.length) => ({
  data, meta: { total, page, size: 20, totalPages: Math.ceil(total / 20) },
})

/** 一覧の GET で呼ばれた URL のクエリ（呼ばれた順） */
const listQueries = (path: string) =>
  apiMock.mock.calls
    .filter(([url, o]) => String(url).startsWith(`${path}?`) && !(o as Options | undefined)?.method)
    .map(([url]) => Object.fromEntries(new URL(String(url), 'http://localhost').searchParams))
const APPEALS = '/api/v1/system-admin/appeals'
const FEEDBACKS = '/api/v1/admin/feedbacks'

const dialog = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')].at(-1)!
async function click(root: ParentNode, label: string) {
  const found = [...root.querySelectorAll('button')].find((b) => b.textContent!.trim() === label)
  expect(found, label).toBeDefined()
  found!.click()
  await flushPromises()
}
async function mount(page: Parameters<typeof mountSuspended>[0]) {
  const wrapper = await mountSuspended(page, { attachTo: document.body })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof mount>>
async function filterBy(wrapper: Wrapper, value: string) {
  wrapper.findAllComponents(Select)[0]!.vm.$emit('update:modelValue', value)
  await flushPromises()
}
async function nextPage(wrapper: Wrapper) {
  await wrapper.find('.p-paginator-next').trigger('click')
  await flushPromises()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('en')
  await useNuxtApp().$i18n.setLocale('ja')
}, 60_000)

beforeEach(() => {
  apiMock.mockReset().mockResolvedValue(paged([]))
  errorMock.mockReset()
  document.body.innerHTML = ''
  useScopeStore().setTeamScope(1, 'チーム')
})

describe('異議申立て（/admin/appeals）', () => {
  it('UTC の作成日時を JST で一覧に出す', async () => {
    apiMock.mockResolvedValue(paged([appeal({ createdAt: '2026-12-01T01:00:00Z' })]))
    const wrapper = await mount(AppealsPage)
    expect(wrapper.find('tbody tr').text()).toContain('2026/12/01 10:00')
    wrapper.unmount()
  })

  it('通報番号・申請者名・理由が一覧とダイアログに出る', async () => {
    apiMock.mockResolvedValue(paged([appeal()]))
    const wrapper = await mount(AppealsPage)
    const row = wrapper.find('tbody tr')
    for (const text of ['通報 #42', '山田太郎', '(ID: 9)', '誤通報です']) expect(row.text()).toContain(text)
    await click(row.element, '承認')
    for (const text of ['通報 #42', '山田太郎', '誤通報です']) expect(dialog().textContent).toContain(text)
    wrapper.unmount()
  })

  it('退会者（displayName が null）は退会者向けの文言を出し、ID は残す', async () => {
    apiMock.mockResolvedValue(paged([appeal({ displayName: null })]))
    const wrapper = await mount(AppealsPage)
    const row = wrapper.find('tbody tr')
    expect(row.text()).toContain('退会済みユーザー')
    expect(row.text()).toContain('(ID: 9)')
    wrapper.unmount()
  })

  it('INVITED は申立て待ちと表示し、審査ボタンも「対応済み」も出さない', async () => {
    apiMock.mockResolvedValue(paged([appeal({ status: 'INVITED', appealReason: null })]))
    const wrapper = await mount(AppealsPage)
    const row = wrapper.find('tbody tr')
    expect(row.find('.p-tag').text()).toBe('申立て待ち')
    expect(row.findAll('button')).toHaveLength(0)
    expect(row.text()).not.toContain('対応済み')
    expect(row.findAll('td')[3]!.text()).toBe('-')
    const options = wrapper.findAllComponents(Select)[0]!.props('options') as { value?: string }[]
    expect(options.map((o) => o.value)).toEqual([undefined, 'INVITED', 'PENDING', 'ACCEPTED', 'REJECTED'])
    wrapper.unmount()
  })

  it('status・page・size を送り、ページ送りは page=1、絞り込みを変えると1ページ目に戻る', async () => {
    apiMock.mockResolvedValue(paged([appeal()], 0, 45))
    const wrapper = await mount(AppealsPage)
    expect(listQueries(APPEALS)).toEqual([{ page: '0', size: '20' }])
    await nextPage(wrapper)
    expect(listQueries(APPEALS).at(-1)).toEqual({ page: '1', size: '20' })
    await filterBy(wrapper, 'PENDING')
    expect(listQueries(APPEALS).at(-1)).toEqual({ status: 'PENDING', page: '0', size: '20' })
    wrapper.unmount()
  })

  it('最後のページの最後の1件を審査して空になったら前のページへ戻る', async () => {
    let reviewed = false
    apiMock.mockImplementation(async (url: string, o?: Options) => {
      if (o?.method) {
        reviewed = true
        return {}
      }
      const page = Number(new URL(url, 'http://localhost').searchParams.get('page'))
      if (page === 0) return paged([appeal()], 0, reviewed ? 20 : 21)
      return reviewed ? paged([], 1, 20) : paged([appeal({ id: 21 })], 1, 21)
    })
    const wrapper = await mount(AppealsPage)
    await nextPage(wrapper)
    await click(wrapper.find('tbody').element, '却下')
    await click(dialog(), '却下する')
    expect(apiMock).toHaveBeenCalledWith(`${APPEALS}/21/review`, {
      method: 'PATCH', body: { status: 'REJECTED', reviewNote: '' },
    })
    expect(listQueries(APPEALS).at(-1)).toEqual({ page: '0', size: '20' })
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    wrapper.unmount()
  })

  it('絞り込みを素早く変えても、後から届いた古い応答で上書きしない', async () => {
    const pending: ((v: unknown) => void)[] = []
    apiMock.mockImplementation(() => new Promise((resolve) => pending.push(resolve)))
    const wrapper = await mount(AppealsPage)
    await filterBy(wrapper, 'PENDING')
    pending[1]!(paged([appeal({ reportId: 200 })]))
    await flushPromises()
    pending[0]!(paged([appeal({ reportId: 100 })]))
    await flushPromises()
    expect(wrapper.find('tbody').text()).toContain('通報 #200')
    expect(wrapper.find('tbody').text()).not.toContain('通報 #100')
    wrapper.unmount()
  })
})

describe('フィードバック（/admin/feedbacks）', () => {
  it('scopeType・scopeId・page・size を送り、OPEN で絞り込める。絞り込みで1ページ目に戻る', async () => {
    apiMock.mockResolvedValue(paged([feedback()], 0, 45))
    const wrapper = await mount(FeedbacksPage)
    const scope = { scopeType: 'TEAM', scopeId: '1', size: '20' }
    expect(listQueries(FEEDBACKS)).toEqual([{ ...scope, page: '0' }])
    await nextPage(wrapper)
    expect(listQueries(FEEDBACKS).at(-1)).toEqual({ ...scope, page: '1' })
    await filterBy(wrapper, 'OPEN')
    expect(listQueries(FEEDBACKS).at(-1)).toEqual({ ...scope, status: 'OPEN', page: '0' })
    wrapper.unmount()
  })

  it('チームを切り替えると1ページ目に戻る', async () => {
    apiMock.mockResolvedValue(paged([feedback()], 0, 45))
    const wrapper = await mount(FeedbacksPage)
    await nextPage(wrapper)
    useScopeStore().setTeamScope(2, '別チーム')
    await flushPromises()
    expect(listQueries(FEEDBACKS).at(-1)).toEqual({ scopeType: 'TEAM', scopeId: '2', page: '0', size: '20' })
    wrapper.unmount()
  })

  it('一覧の状態タグは訳語で出る', async () => {
    const statuses = ['OPEN', 'IN_PROGRESS', 'RESPONDED', 'CLOSED']
    apiMock.mockResolvedValue(paged(statuses.map((status, i) => feedback({ id: i + 1, status }))))
    const wrapper = await mount(FeedbacksPage)
    expect(wrapper.findAll('tbody .p-tag').map((t) => t.text())).toEqual(['未対応', '対応中', '回答済み', 'クローズ'])
    wrapper.unmount()
  })

  it('OPEN の行の状態変更ダイアログは初期値が訳語で出て、status: OPEN を送る', async () => {
    apiMock.mockResolvedValue(paged([feedback()]))
    const wrapper = await mount(FeedbacksPage)
    await click(wrapper.find('tbody').element, 'ステータス')
    expect(dialog().querySelector('.p-select-label')!.textContent!.trim()).toBe('未対応')
    await click(dialog(), '変更する')
    expect(apiMock).toHaveBeenCalledWith(`${FEEDBACKS}/5/status`, { method: 'PATCH', body: { status: 'OPEN' } })
    wrapper.unmount()
  })

  it('絞り込み中に最後のページが空になったら前のページへ戻る', async () => {
    let changed = false
    apiMock.mockImplementation(async (url: string, o?: Options) => {
      if (o?.method) {
        changed = true
        return {}
      }
      const page = Number(new URL(url, 'http://localhost').searchParams.get('page'))
      if (page === 0) return paged([feedback()], 0, changed ? 20 : 21)
      return changed ? paged([], 1, 20) : paged([feedback({ id: 21 })], 1, 21)
    })
    const wrapper = await mount(FeedbacksPage)
    await nextPage(wrapper)
    await click(wrapper.find('tbody').element, 'ステータス')
    await click(dialog(), '変更する')
    expect(listQueries(FEEDBACKS).at(-1)!.page).toBe('0')
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    wrapper.unmount()
  })
})

describe('フィードバック（/admin/feedbacks）の応答順', () => {
  it('絞り込みを素早く変えても、後から届いた古い応答で上書きしない', async () => {
    const pending: ((v: unknown) => void)[] = []
    apiMock.mockImplementation(() => new Promise((resolve) => pending.push(resolve)))
    const wrapper = await mount(FeedbacksPage)
    await filterBy(wrapper, 'OPEN')
    pending[1]!(paged([feedback({ title: '新しい応答' })]))
    await flushPromises()
    pending[0]!(paged([feedback({ title: '古い応答' })]))
    await flushPromises()
    expect(wrapper.find('tbody').text()).toContain('新しい応答')
    expect(wrapper.find('tbody').text()).not.toContain('古い応答')
    wrapper.unmount()
  })
})

describe.each([
  { name: '異議申立て', page: AppealsPage, row: () => appeal(), status: 'PENDING', message: '異議申立て一覧の取得に失敗しました' },
  { name: 'フィードバック', page: FeedbacksPage, row: () => feedback(), status: 'OPEN', message: 'フィードバック一覧の取得に失敗しました' },
])('$name の読み込み失敗', ({ page, row, status, message }) => {
  it('前の一覧と件数を残さず、エラーを通知する', async () => {
    apiMock.mockResolvedValue(paged([row()], 0, 45))
    const wrapper = await mount(page)
    expect(wrapper.findComponent(DataTable).props('totalRecords')).toBe(45)
    apiMock.mockRejectedValue(new Error('500'))
    await filterBy(wrapper, status)
    expect(wrapper.findComponent(DataTable).props('value')).toEqual([])
    expect(wrapper.findComponent(DataTable).props('totalRecords')).toBe(0)
    expect(errorMock).toHaveBeenCalledWith(message)
    wrapper.unmount()
  })
})

describe('目安箱（/system-admin/feedbacks）', () => {
  it('状態の選択肢に存在しない NEW が無い', async () => {
    apiMock.mockResolvedValue(paged([feedback({ scopeType: 'GENERAL', scopeId: null })]))
    const wrapper = await mount(SystemFeedbacksPage)
    const selects = wrapper.findAllComponents(Select).filter((s) => Array.isArray(s.props('options')))
    const values = selects.map((s) => (s.props('options') as { value: string | null }[]).map((o) => o.value))
    // 絞り込み（先頭）と行内の状態選択
    expect(values).toContainEqual([null, 'OPEN', 'IN_PROGRESS', 'RESPONDED', 'CLOSED'])
    expect(values).toContainEqual(['OPEN', 'IN_PROGRESS', 'RESPONDED', 'CLOSED'])
    expect(values.flat()).not.toContain('NEW')
    wrapper.unmount()
  })
})
