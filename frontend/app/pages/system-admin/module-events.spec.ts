// @vitest-environment nuxt
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setActivePinia } from 'pinia'
import { useNuxtApp } from '#app'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import Paginator from 'primevue/paginator'
import ModuleEventsPage from './module-events.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { disarmProactiveRefresh } from '~/composables/useApi'
import type { ModuleEventQuarantine } from '~/composables/useModuleEventAdminApi'

const external = vi.hoisted(() => ({ fetch: vi.fn<typeof fetch>(), report: vi.fn(), success: vi.fn(), error: vi.fn() }))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ success: external.success, error: external.error, warn: vi.fn(), info: vi.fn() }),
}))
mockNuxtImport('useErrorReport', () => () => ({ capture: external.report, captureQuiet: external.report }))
mockNuxtImport('useProxyDeskStore', () => () => ({ isPinned: false }))
mockNuxtImport('useGuardianshipSwitchStore', () => () => ({ isActingAs: false }))
mockNuxtImport('useSupportAccessStore', () => () => ({ isActive: false }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getPublicFlags: async () => [], getAnonymousFlags: async () => [] }))

const id = '00000000-0000-7000-8000-000000000001'
const alpha: ModuleEventQuarantine = {
  publicationId: id, eventType: 'SyntheticEvent', listenerId: 'SyntheticListener',
  failureCode: 'RETRY_LIMIT', retryCount: 0, publicationDate: '2036-01-01T00:00:00Z',
}
const wrappers: { unmount: () => void }[] = []
const pending: ((response: Response) => void)[] = []
let listed: ModuleEventQuarantine[]
let total: number
let getStatus: number
let postStatus: number
let postNetworkFailure: boolean
let holdGet: boolean
let holdPost: boolean
let failGetAfterPost: boolean
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), {
  status, headers: { 'Content-Type': 'application/json' },
})
const pageData = (page = 0) => ({ data: listed, meta: { page, size: 20, total, totalPages: Math.ceil(total / 20) } })
const t = (key: string) => useNuxtApp().$i18n.t(key)
const posts = () => external.fetch.mock.calls.filter(([request, options]) => String(request).includes('/resume') && options?.method === 'POST')
const gets = () => external.fetch.mock.calls.filter(([request]) => new URL(String(request)).pathname === '/api/v1/system-admin/module-events')
const refreshes = () => external.fetch.mock.calls.filter(([request]) => new URL(String(request)).pathname === '/api/v1/auth/refresh')
// 実クライアントはJWTのexpから次回refreshを予約する。期限なしの偽応答では即時更新が循環する。
const syntheticToken = () => `synthetic.${btoa(JSON.stringify({ exp: Math.floor(Date.now() / 1000) + 3600 }))}.signature`

beforeEach(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
  setActivePinia(useNuxtApp().$pinia)
  const auth = useAuthStore()
  auth.$reset()
  vi.spyOn(auth, 'clearUserCaches').mockResolvedValue()
  await auth.setUser({ id: 1, email: 'synthetic@example.invalid', fullName: 'Synthetic', profileImageUrl: null, systemRole: 'SYSTEM_ADMIN' })
  auth.setTokens(syntheticToken(), 'synthetic-refresh')
  external.fetch.mockReset()
  external.success.mockClear()
  external.error.mockClear()
  listed = [{ ...alpha }]
  total = 1
  getStatus = 200
  postStatus = 204
  postNetworkFailure = holdGet = holdPost = failGetAfterPost = false
  external.fetch.mockImplementation(async (request, options) => {
    const url = new URL(String(request))
    if (url.pathname === '/api/v1/system-admin/module-events') {
      if (holdGet) return new Promise<Response>(resolve => pending.push(resolve))
      if (getStatus !== 200) return json({ error: { code: 'COMMON_001' } }, getStatus)
      return json(pageData(Number(url.searchParams.get('page') ?? '0')))
    }
    if (url.pathname.endsWith('/resume') && options?.method === 'POST') {
      if (postNetworkFailure) throw new TypeError('Synthetic POST network failure')
      if (holdPost) return new Promise<Response>(resolve => pending.push(resolve))
      if (postStatus === 204) {
        listed = []
        total = 0
        if (failGetAfterPost) getStatus = 500
        return new Response(null, { status: 204 })
      }
      return json(postStatus >= 400 ? { error: { code: 'COMMON_001' } } : {}, postStatus)
    }
    if (url.pathname === '/api/v1/auth/refresh') {
      return json({ data: { accessToken: syntheticToken(), refreshToken: 'synthetic-next-refresh' } })
    }
    throw new Error('UNEXPECTED_SYNTHETIC_TRANSPORT')
  })
})

afterEach(async () => {
  for (const resolve of pending.splice(0)) resolve(json(pageData()))
  await flushPromises()
  disarmProactiveRefresh(useAuthStore())
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
  useAuthStore().$reset()
  localStorage.removeItem('tokenExpiresAt')
  vi.restoreAllMocks()
})

async function mountPage() {
  const wrapper = await mountSuspended(ModuleEventsPage, {
    attachTo: document.body,
    global: { stubs: { transition: false } },
  })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
function element<T extends Element>(testid: string): T {
  const found = document.querySelector(`[data-testid="${testid}"]`)
  if (!found) throw new Error(`TEST_ELEMENT_MISSING: ${testid}`)
  return found as T
}
async function click(testid: string) {
  element<HTMLButtonElement>(testid).click()
  await flushPromises()
}
async function setReason(value: string) {
  const input = element<HTMLTextAreaElement>('module-event-reason')
  input.value = value
  input.dispatchEvent(new Event('input', { bubbles: true }))
  await flushPromises()
}
async function submit(reason = ' 修正反映と業務再実行の安全性を確認 ') {
  await setReason(reason)
  element<HTMLFormElement>('module-event-resume-form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
  await flushPromises()
}

describe('隔離イベントの実画面と外部HTTP境界', () => {
  it('非SYSTEM_ADMINは一覧APIも操作部品も出さない', async () => {
    useAuthStore().user!.systemRole = 'MEMBER'
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="module-event-open-resume"]').exists()).toBe(false)
    expect(external.fetch).not.toHaveBeenCalled()
  })

  it('QUARANTINED固定で20件を取得しnull日時と0回を表示する', async () => {
    const wrapper = await mountPage()
    const url = new URL(String(gets()[0]![0]))
    expect(Object.fromEntries(url.searchParams)).toEqual({ status: 'QUARANTINED', page: '0', size: '20' })
    expect(gets()).toHaveLength(1)
    const row = wrapper.get('[data-testid="module-event-row"]')
    for (const text of [id, 'SyntheticEvent', 'SyntheticListener', 'RETRY_LIMIT', t('moduleEvents.unavailable'), '0']) expect(row.text()).toContain(text)
  })

  it('loadingと成功0件を区別する', async () => {
    holdGet = true
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="module-event-loading"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="module-event-empty"]').exists()).toBe(false)
    pending.shift()!(json({ data: [], meta: { total: 0, totalPages: 0 } }))
    await flushPromises()
    expect(wrapper.find('[data-testid="module-event-empty"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="module-event-total"]').text()).toContain('0')
  })

  it('GET失敗は空状態へ変換せず同じ取得で復旧する', async () => {
    getStatus = 500
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="module-event-list-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="module-event-empty"]').exists()).toBe(false)
    getStatus = 200
    await click('module-event-list-error-retry')
    expect(wrapper.find('[data-testid="module-event-row"]').exists()).toBe(true)
  })

  it('対象IDと注意を示し取消してもPOSTしない', async () => {
    await mountPage()
    await click('module-event-open-resume')
    expect(element('resume-publication-id').textContent).toBe(id)
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain(t('moduleEvents.privateReason'))
    await click('module-event-cancel')
    expect(posts()).toHaveLength(0)
    expect(document.querySelector('[data-testid="module-event-resume-form"]')).toBeNull()
  })

  it.each([{ label: '空', reason: '' }, { label: '空白', reason: '   ' }, { label: '501文字', reason: 'x'.repeat(501) }])('不正な理由ではPOSTしない（$label）', async ({ reason }) => {
    await mountPage()
    await click('module-event-open-resume')
    await submit(reason)
    expect(posts()).toHaveLength(0)
    expect(document.querySelector('#module-event-reason-error')?.textContent).toBeTruthy()
  })

  it.each([{ length: 1, reason: 'x' }, { length: 500, reason: 'x'.repeat(500) }])('trim後の境界理由を1回送り204で一覧を更新する（$length文字）', async ({ reason }) => {
    const wrapper = await mountPage()
    await click('module-event-open-resume')
    await submit(`  ${reason}  `)
    await vi.waitFor(() => expect(posts()).toHaveLength(1))
    expect(JSON.parse(String(posts()[0]![1]?.body))).toEqual({ reason })
    expect(String(posts()[0]![0])).toContain(`/${id}/resume`)
    expect(external.success).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="module-event-accepted"]').exists()).toBe(true)
    expect(wrapper.text()).toContain(t('moduleEvents.acceptedHint'))
    expect(wrapper.find('[data-testid="module-event-empty"]').exists()).toBe(true)
  })

  it('送信中の連打と対象変更を防ぐ', async () => {
    holdPost = true
    const wrapper = await mountPage()
    await click('module-event-open-resume')
    await submit()
    await vi.waitFor(() => expect(posts()).toHaveLength(1))
    await submit()
    expect(element<HTMLButtonElement>('module-event-submit').disabled).toBe(true)
    expect(wrapper.get('[data-testid="module-event-open-resume"]').attributes('disabled')).toBeDefined()
    expect(posts()).toHaveLength(1)
    pending.shift()!(new Response(null, { status: 204 }))
    await flushPromises()
  })

  it.each([200, 400, 401, 403, 404, 409, 500])('POST%sは成功扱いせず理由を残し一覧再確認を要求する', async (status) => {
    postStatus = status
    const wrapper = await mountPage()
    await click('module-event-open-resume')
    await submit('入力を保持する理由')
    await vi.waitFor(() => expect(element('module-event-resume-error').textContent).toBeTruthy())
    expect(posts()).toHaveLength(1)
    if (status === 401) expect(refreshes()).toHaveLength(1)
    expect(external.success).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="module-event-accepted"]').exists()).toBe(false)
    expect(element<HTMLTextAreaElement>('module-event-reason').value).toBe('入力を保持する理由')
    expect(element<HTMLButtonElement>('module-event-submit').disabled).toBe(true)
    await click('module-event-recheck')
    expect(element<HTMLButtonElement>('module-event-submit').disabled).toBe(false)
  })

  it('通信不明はPOSTを自動再送せず理由保持・再確認を要求する', async () => {
    postNetworkFailure = true
    await mountPage()
    await click('module-event-open-resume')
    await submit('通信後の確認理由')
    await vi.waitFor(() => expect(element('module-event-resume-error').textContent).toContain(t('moduleEvents.failures.unknown')))
    expect(posts()).toHaveLength(1)
    expect(element<HTMLTextAreaElement>('module-event-reason').value).toBe('通信後の確認理由')
    expect(external.success).not.toHaveBeenCalled()
  })

  it('204後にGETだけ失敗しても受付成功を維持し再送フォームへ戻さない', async () => {
    failGetAfterPost = true
    const wrapper = await mountPage()
    await click('module-event-open-resume')
    await submit()
    await vi.waitFor(() => expect(wrapper.find('[data-testid="module-event-list-error"]').exists()).toBe(true))
    expect(wrapper.find('[data-testid="module-event-accepted"]').exists()).toBe(true)
    expect(document.querySelector('[data-testid="module-event-resume-form"]')).toBeNull()
    getStatus = 200
    await click('module-event-list-error-retry')
    expect(posts()).toHaveLength(1)
    expect(wrapper.find('[data-testid="module-event-accepted"]').exists()).toBe(true)
  })

  it.each(['unmount', 'permission-loss'])('%s後に戻ったPOSTから通知と再取得を発火しない', async (change) => {
    holdPost = true
    const wrapper = await mountPage()
    await click('module-event-open-resume')
    await submit()
    await vi.waitFor(() => expect(posts()).toHaveLength(1))
    const before = gets().length
    if (change === 'unmount') wrapper.unmount()
    else useAuthStore().user!.systemRole = 'MEMBER'
    await flushPromises()
    pending.shift()!(new Response(null, { status: 204 }))
    await flushPromises()
    expect(gets()).toHaveLength(before)
    expect(external.success).not.toHaveBeenCalled()
  })

  it('再確認で対象が消えていれば理由を保持したまま再送を禁止する', async () => {
    postStatus = 409
    await mountPage()
    await click('module-event-open-resume')
    await submit('安全確認済みの理由')
    await vi.waitFor(() => expect(element<HTMLButtonElement>('module-event-submit').disabled).toBe(true))
    listed = []
    total = 0
    await click('module-event-recheck')
    expect(element<HTMLTextAreaElement>('module-event-reason').value).toBe('安全確認済みの理由')
    expect(element<HTMLButtonElement>('module-event-submit').disabled).toBe(true)
    expect(posts()).toHaveLength(1)
  })

  it('Escapeで閉じてもPOSTしない', async () => {
    await mountPage()
    await click('module-event-open-resume')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }))
    await vi.waitFor(() => expect(document.querySelector('[data-testid="module-event-resume-form"]')).toBeNull())
    expect(posts()).toHaveLength(0)
  })

  it('末尾ページの最後の1件を再開すると0ページへ補正する', async () => {
    total = 21
    const wrapper = await mountPage()
    wrapper.getComponent(Paginator).vm.$emit('page', { page: 1, rows: 20 })
    await flushPromises()
    await click('module-event-open-resume')
    await submit()
    await vi.waitFor(() => expect(wrapper.find('[data-testid="module-event-empty"]').exists()).toBe(true))
    const pages = gets().map(([request]) => new URL(String(request)).searchParams.get('page'))
    expect(pages).toEqual(['0', '1', '1', '0'])
  })

  it.each(['success', 'failure'])('古いGETの%sが最新items・総件数・error・loadingを上書きしない', async (oldResult) => {
    total = 61
    const wrapper = await mountPage()
    const paginator = wrapper.getComponent(Paginator)
    holdGet = true
    // 同じ描画フレーム内で連続したイベント。awaitするとPaginatorが破棄される。
    paginator.vm.$emit('page', { page: 1, rows: 20 })
    paginator.vm.$emit('page', { page: 2, rows: 20 })
    await flushPromises()
    expect(pending).toHaveLength(2)
    const first = pending.shift()!
    const second = pending.shift()!
    second(json({ data: [{ ...alpha, eventType: 'LatestEvent' }], meta: { total: 45, totalPages: 3 } }))
    await flushPromises()
    first(oldResult === 'failure' ? json({}, 500) : json({ data: [], meta: { total: 0, totalPages: 0 } }))
    await flushPromises()
    expect(wrapper.text()).toContain('LatestEvent')
    expect(wrapper.get('[data-testid="module-event-total"]').text()).toContain('45')
    expect(wrapper.find('[data-testid="module-event-list-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="module-event-loading"]').exists()).toBe(false)
    expect(wrapper.getComponent(Paginator).props('first')).toBe(40)
  })
})
