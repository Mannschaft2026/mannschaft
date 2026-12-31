import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive, ref, type Component } from 'vue'
import { readFileSync } from 'node:fs'
import TeamSafety from '~/pages/teams/[slug]/safety.vue'
import OrgSafety from '~/pages/organizations/[slug]/safety.vue'
import { generateRouteKey } from '../../../node_modules/nuxt/dist/pages/runtime/utils'
import { createSafetyCheckServer, FakeApiError, ME, NUMERIC_SCOPE_ID, type FakeCall, type FakeCheck } from './safetyCheckFakeServer'

/**
 * CMP-261226-0027: 安否確認の画面を、実際の API の要求・応答の形（safetyCheckFakeServer.ts）で動かして検証する。
 * useSafetyCheckApi ではなく useApi を差し替えるので、送る URL・本文と受け取る応答の食い違いがここで落ちる。
 */
const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() },
  navigate: vi.fn(),
  captureQuiet: vi.fn(),
  route: undefined as unknown as { path: string, params: { slug: string }, query: Record<string, string> },
}))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useRoute', () => () => mocks.route)
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useNotification', () => () => mocks.notify)
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn(), captureQuiet: mocks.captureQuiet }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))

let server: ReturnType<typeof createSafetyCheckServer>
let wrapper: Awaited<ReturnType<typeof mountSuspended>> | undefined

const SCOPES: Array<[string, Component, 'TEAM' | 'ORGANIZATION']> = [['チーム', TeamSafety, 'TEAM'], ['組織', OrgSafety, 'ORGANIZATION']]

beforeEach(async () => {
  vi.clearAllMocks()
  await useNuxtApp().$i18n.setLocale('ja')
  mocks.route = reactive({ path: '/x/scope-slug/safety', params: { slug: 'scope-slug' }, query: {} })
  mocks.navigate.mockImplementation(async (to: { query: Record<string, string> }) => { mocks.route.query = to.query })
  server = createSafetyCheckServer()
  mocks.api.mockImplementation(server.api)
  vi.stubGlobal('confirm', vi.fn(() => true))
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  document.body.innerHTML = ''
  vi.unstubAllGlobals()
})

const flush = async () => {
  for (let i = 0; i < 5; i++) await flushPromises()
}
async function open(page: Component, query: Record<string, string> = {}) {
  mocks.route.query = query
  wrapper = await mountSuspended(page, { attachTo: document.body })
  await flush()
}
const q = <T extends HTMLElement = HTMLElement>(id: string) => document.body.querySelector<T>(`[data-testid="${id}"]`)
const must = <T extends HTMLElement = HTMLElement>(id: string): T => {
  const found = q<T>(id)
  if (!found) throw new Error(`画面に無い: ${id}`)
  return found
}
const text = (id: string) => must(id).textContent!.replace(/\s+/g, ' ').trim()
const rows = () => [...document.body.querySelectorAll<HTMLButtonElement>('button[data-testid^="safety-check-item-"]')]
const press = async (id: string) => {
  must(id).click()
  await flush()
}
const type = async (id: string, value: string) => {
  const input = must<HTMLInputElement>(id)
  input.value = value
  input.dispatchEvent(new Event('input', { bubbles: true }))
  await flush()
}
const calls = (method: string, suffix: RegExp) => server.state.calls.filter(c => c.method === method && suffix.test(c.path))
/** エラー通知の利用者向け文言（詳細があれば詳細、無ければ見出し）。 */
const lastError = () => mocks.notify.error.mock.lastCall?.at(-1)

const check = (scopeType: string, over: Partial<FakeCheck> = {}): FakeCheck => ({
  id: 5, scopeType, scopeId: NUMERIC_SCOPE_ID, title: '地震の確認', message: '震度5の地震です', isDrill: false, status: 'ACTIVE',
  targets: [1, 2, 3, 4],
  answers: [{ userId: 2, status: 'SAFE', message: '自宅にいます' }, { userId: 3, status: 'NEED_SUPPORT', message: null }],
  ...over,
})

describe.each(SCOPES)('%sの安否確認（実際の API の形）', (_, page, scopeType) => {
  const listErrorId = scopeType === 'TEAM' ? 'safety-team-list-error-state' : 'safety-org-list-error-state'

  describe('発動', () => {
    it.each([['本番', false], ['訓練', true]] as const)('AC-1〜3: %sを数値の scopeId で発動し、一覧に出る', async (_label, drill) => {
      await open(page)
      await press('safety-check-start')
      await type('safety-trigger-title', '  津波の確認 ')
      await type('safety-trigger-message', '沿岸の皆さんへ')
      if (drill) {
        must('safety-trigger-drill').querySelector('input')!.click()
        await flush()
      }
      await press('safety-trigger-submit')
      expect(calls('POST', /safety-checks$/).map(c => c.body)).toEqual([
        { title: '津波の確認', message: '沿岸の皆さんへ', scopeType, scopeId: NUMERIC_SCOPE_ID, isDrill: drill },
      ])
      expect(mocks.notify.error).not.toHaveBeenCalled()
      expect(rows()).toHaveLength(1)
      expect(rows()[0]!.textContent).toContain('津波の確認')
      expect(rows()[0]!.textContent!.includes('【訓練】')).toBe(drill)
      expect(q('safety-trigger-title')).toBeNull()
    })

    it('タイトルが空なら送らずに案内を出す', async () => {
      await open(page)
      await press('safety-check-start')
      await type('safety-trigger-title', '   ')
      await press('safety-trigger-submit')
      expect(calls('POST', /safety-checks$/)).toHaveLength(0)
      expect(text('safety-trigger-title-error')).toBe('タイトルを入力してください')
    })

    it('通信に失敗したら入力を残す', async () => {
      await open(page)
      await press('safety-check-start')
      await type('safety-trigger-title', '津波の確認')
      await type('safety-trigger-message', '状況')
      server.state.before = (c) => {
        if (c.method === 'POST') throw new TypeError('Failed to fetch')
      }
      await press('safety-trigger-submit')
      expect(lastError()).toBe('安否確認の発動に失敗しました')
      expect(must<HTMLInputElement>('safety-trigger-title').value).toBe('津波の確認')
      expect(must<HTMLTextAreaElement>('safety-trigger-message').value).toBe('状況')
    })
  })

  describe('管理者の一覧と結果', () => {
    it('AC-5: 一覧に回答率を出す', async () => {
      server.state.checks = [check(scopeType)]
      await open(page)
      expect(rows()).toHaveLength(1)
      expect(rows()[0]!.textContent).toContain('回答率: 50%')
    })

    it.each([
      ['対象0人', { targets: [], answers: [] }, '0%'],
      ['回答0件', { answers: [] }, '0%'],
      ['全員回答済み', { targets: [2, 3] }, '100%'],
      ['対象を超える回答', { targets: [2] }, '100%'],
    ] as const)('AC-4: %sでも崩れない', async (_label, over, rate) => {
      server.state.checks = [check(scopeType, { targets: [...(over as { targets?: readonly number[] }).targets ?? [1, 2, 3, 4]], ...('answers' in over ? { answers: [] } : {}) })]
      await open(page, { check: '5' })
      expect(rows()[0]!.textContent).toContain(`回答率: ${rate}`)
      expect(text('safety-result-rate')).toContain(rate)
      expect(document.body.textContent).not.toMatch(/NaN|Infinity|undefined/)
    })

    it('AC-6・7: 行を選ぶと、件数・回答者の氏名とメッセージ・未回答者が出る', async () => {
      server.state.checks = [check(scopeType)]
      await open(page)
      rows()[0]!.click()
      await flush()
      expect(['rate', 'safe', 'need-support', 'other', 'unresponded'].map(k => text(`safety-result-${k}`)))
        .toEqual(['50%回答率', '1無事', '1支援必要', '0その他', '2未回答'])
      const list = text('safety-result-responses')
      expect(list).toContain('山田 花子')
      expect(list).toContain('自宅にいます')
      expect(list).toContain('田中 次郎')
      const waiting = text('safety-result-unresponded-users')
      expect(waiting).toContain('未回答（2名）')
      expect(waiting).toContain('自分 太郎')
      expect(waiting).toContain('鈴木 一郎')
      expect(text('safety-check-detail')).toContain('震度5の地震です')
    })

    it('一覧の行はキーボードで選べるボタンで、選択中が分かる', async () => {
      server.state.checks = [check(scopeType), check(scopeType, { id: 6, title: '台風の確認' })]
      await open(page, { check: '6' })
      expect(rows().map(r => [r.type, r.getAttribute('aria-current')])).toEqual([['button', null], ['button', 'true']])
    })

    it('選択を切り替えると内容が替わり、遅れて届いた古い応答で上書きしない', async () => {
      server.state.checks = [check(scopeType), check(scopeType, { id: 6, title: '台風の確認', answers: [] })]
      await open(page)
      const releases: Array<() => void> = []
      server.state.before = (c) => {
        if (c.path.includes('/5')) return new Promise<void>(resolve => releases.push(resolve))
      }
      rows()[0]!.click()
      await flush()
      rows()[1]!.click()
      await flush()
      expect(text('safety-check-detail')).toContain('台風の確認')
      expect(releases.length).toBeGreaterThan(0)
      releases.forEach(release => release())
      await flush()
      expect(text('safety-check-detail')).toContain('台風の確認')
      expect(text('safety-check-detail')).not.toContain('地震の確認')
      expect(text('safety-result-unresponded')).toBe('4未回答')
    })

    it('?check= で開くと、その安否確認が選ばれている', async () => {
      server.state.checks = [check(scopeType, { id: 6, title: '台風の確認' }), check(scopeType)]
      await open(page, { check: '5' })
      expect(text('safety-check-detail')).toContain('地震の確認')
    })

    it('別のスコープの安否確認を ?check= で指しても、この画面には出さない', async () => {
      server.state.checks = [check(scopeType, { scopeId: NUMERIC_SCOPE_ID + 1 })]
      await open(page, { check: '5' })
      expect(q('safety-check-detail')).toBeNull()
      expect(q('safety-check-detail-error')).not.toBeNull()
    })

    it('擬似サーバーは、入っていないスコープの ID に実際の API と同じ失敗を返す', async () => {
      server.state.checks = [check(scopeType, { scopeId: NUMERIC_SCOPE_ID + 1, foreign: true })]
      const bulk = { items: [{ userId: 4, status: 'SAFE' }] }
      const failure = (path: string, method = 'GET', body: Record<string, unknown> = path === '/respond/bulk' ? bulk : { status: 'SAFE' }) => server.api(`/api/v1/safety-checks/5${path}`, { method, body })
        .then(() => 'ok', (e: FakeApiError) => `${e.statusCode} ${e.data.error.code}`)
      const operations = [['', 'GET'], ['/respond', 'POST'], ['/results', 'GET'], ['/unresponded', 'GET'], ['/respond/bulk', 'POST'], ['/remind', 'POST'], ['/close', 'POST']] as const
      for (const [path, method] of operations) {
        expect(await failure(path, method), `他スコープ ${method} ${path}`).toBe('404 SAFETY_001')
      }
      server.state.checks = [check(scopeType)]
      server.state.guest = true
      for (const [path, method] of operations) {
        expect(await failure(path, method), `GUEST ${method} ${path}`).toBe('404 SAFETY_001')
      }
      server.state.guest = false
      server.state.role = 'MEMBER'
      for (const [path, method] of [['/results', 'GET'], ['/unresponded', 'GET'], ['/respond/bulk', 'POST'], ['/remind', 'POST'], ['/close', 'POST']] as const) {
        expect(await failure(path, method), `一般メンバー ${method} ${path}`).toBe('403 COMMON_002')
      }
      for (const body of [{}, { items: [] }]) {
        expect(await failure('/respond/bulk', 'POST', body), `items 不備 ${JSON.stringify(body)}`).toBe('400 COMMON_001')
      }
      expect(server.state.checks[0]).toMatchObject({ status: 'ACTIVE', answers: check(scopeType).answers })
      server.state.role = 'ADMIN'
      expect(await failure('/respond/bulk', 'POST')).toBe('ok')
      expect(server.state.checks[0]!.answers).toContainEqual({ userId: 4, status: 'SAFE', message: null })
    })

    it('他のスコープの ID では、詳細の 404 が遅れて届いても「見つからない」と案内し、結果は取りに行かない', async () => {
      server.state.checks = [check(scopeType, { scopeId: NUMERIC_SCOPE_ID + 1, foreign: true })]
      let release = () => {}
      server.state.before = (c) => {
        if (/\/5$/.test(c.path)) return new Promise<void>((resolve) => { release = resolve })
      }
      await open(page, { check: '5' })
      release()
      await flush()
      expect(q('safety-check-detail')).toBeNull()
      expect(text('safety-check-detail-error')).toContain('お探しの情報を表示できませんでした')
      expect(mocks.notify.error.mock.calls).toEqual([['エラーが発生しました', '安否確認が見つかりません']])
      expect(calls('GET', /\/(results|unresponded)$/)).toHaveLength(0)
    })

    it('リマインダーを送れる', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      await press('safety-check-remind')
      expect(calls('POST', /\/5\/remind$/)).toHaveLength(1)
      expect(mocks.notify.success).toHaveBeenLastCalledWith('リマインダーを送信しました')
    })

    it('AC-9: 終了すると、詳細と一覧の札が両方変わり、操作が消える', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(text('safety-check-status')).toBe('受付中')
      await press('safety-check-close')
      expect(calls('POST', /\/5\/close$/)).toHaveLength(1)
      expect(text('safety-check-status')).toBe('終了')
      expect(rows()[0]!.textContent).toContain('終了')
      expect(q('safety-check-remind')).toBeNull()
      expect(q('safety-check-close')).toBeNull()
    })

    it('他の管理者が先に終了していたら、理由を出して最新の状態に取り直す', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      server.state.checks[0]!.status = 'CLOSED'
      await press('safety-check-remind')
      expect(lastError()).toBe('この安否確認はすでに終了しています')
      expect(text('safety-check-status')).toBe('終了')
      expect(rows()[0]!.textContent).toContain('終了')
    })

    it('退会した回答者・未回答者は、空欄ではなく退会済みと分かる名前と頭文字で出す', async () => {
      server.state.checks = [check(scopeType, { targets: [77, 88], answers: [{ userId: 77, status: 'SAFE', message: null }] })]
      await open(page, { check: '5' })
      for (const id of ['safety-result-responses', 'safety-result-unresponded-users']) {
        expect(text(id)).toContain('退会済みユーザー')
        expect(must(id).querySelector('.p-avatar')!.textContent).toBe('退')
      }
    })

    it('発動後の加入者が回答しても、未回答者の数と一覧は発動時点の在籍者だけで数える', async () => {
      server.state.checks = [check(scopeType, { targets: [1, 2], answers: [{ userId: 2, status: 'SAFE', message: null }, { userId: 5, status: 'SAFE', message: null }] })]
      await open(page, { check: '5' })
      expect(text('safety-result-unresponded')).toBe('1未回答')
      expect(text('safety-result-unresponded-users')).toContain('自分 太郎')
      expect(text('safety-result-unresponded-users')).not.toContain('後から 加入')
      expect(text('safety-result-responses')).toContain('後から 加入')
      expect(text('safety-result-rate')).toBe('100%回答率')
    })

    it('5分以内にもう一度リマインダーを送ると、理由を出して最新の内容に取り直す', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      await press('safety-check-remind')
      mocks.notify.success.mockClear()
      server.state.checks[0]!.answers.push({ userId: 4, status: 'SAFE', message: '遅れました' })
      await press('safety-check-remind')
      expect(lastError()).toBe('前回のリマインダーから時間が経っていないため、まだ送信できません')
      expect(mocks.notify.success).not.toHaveBeenCalled()
      expect(text('safety-result-responses')).toContain('遅れました')
      expect(rows()[0]!.textContent).toContain('回答率: 75%')
    })

    it.each([['詳細', /\/5$/], ['結果', /\/results$/], ['未回答者', /\/unresponded$/]] as const)('%sの取得に失敗したらエラー表示にし、再試行で戻る', async (_label, target) => {
      server.state.checks = [check(scopeType)]
      server.state.before = (c) => {
        if (target.test(c.path)) throw new FakeApiError(400, 'X')
      }
      await open(page, { check: '5' })
      expect(q('safety-check-detail-error')).not.toBeNull()
      expect(q('safety-check-detail')).toBeNull()
      server.state.before = undefined
      await press('safety-check-detail-error-retry')
      expect(text('safety-check-detail')).toContain('地震の確認')
    })

    it('管理者も回答でき、結果と一覧に反映される', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      must<HTMLInputElement>('safety-respond-SAFE').click()
      await flush()
      await press('safety-respond-submit')
      expect(text('safety-result-rate')).toBe('75%回答率')
      expect(text('safety-result-responses')).toContain('自分 太郎')
      expect(rows()[0]!.textContent).toContain('回答率: 75%')
    })
  })

  describe('一般メンバー', () => {
    beforeEach(() => { server.state.role = 'MEMBER' })
    const adminCalls = () => server.state.calls.filter((c: FakeCall) => /(results|unresponded|respond\/bulk|remind|close)$/.test(c.path))

    it('AC-10・12: 回答でき、自分の回答と一覧の札に反映される。結果 API は呼ばず、回答率も出さない', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(rows()[0]!.textContent).toContain('未回答')
      expect(document.body.textContent).not.toContain('回答率')
      expect(q('safety-check-start')).toBeNull()
      expect(q('safety-check-remind')).toBeNull()
      must<HTMLInputElement>('safety-respond-NEED_SUPPORT').click()
      await type('safety-respond-message', ' 水が必要です ')
      await press('safety-respond-submit')
      expect(calls('POST', /\/5\/respond$/).map(c => c.body)).toEqual([{ status: 'NEED_SUPPORT', message: '水が必要です' }])
      expect(server.state.checks[0]!.answers.filter(a => a.userId === ME)).toHaveLength(1)
      expect(text('safety-my-response')).toContain('支援必要')
      expect(text('safety-my-response')).toContain('水が必要です')
      expect(q('safety-respond-submit')).toBeNull()
      expect(rows()[0]!.textContent).toContain('回答済み')
      expect(adminCalls()).toEqual([])
    })

    it('状態を選ばずに送ると、送らずに案内を出す', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      await press('safety-respond-submit')
      expect(calls('POST', /respond$/)).toHaveLength(0)
      expect(text('safety-respond-status-error')).toBe('安否の状態を選択してください')
    })

    it('AC-16: メッセージは200字まで', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(must('safety-respond-message').getAttribute('maxlength')).toBe('200')
    })

    it('AC-11: 別の端末で回答済みなら、理由を出して自分の回答を取り直す', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      server.state.checks[0]!.answers.push({ userId: ME, status: 'SAFE', message: '別端末から' })
      must<HTMLInputElement>('safety-respond-OTHER').click()
      await press('safety-respond-submit')
      expect(lastError()).toBe('すでに回答済みです')
      expect(text('safety-my-response')).toContain('別端末から')
      expect(rows()[0]!.textContent).toContain('回答済み')
    })

    it('回答の途中で終了していたら、理由を出して受付終了の案内に替わる', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      server.state.checks[0]!.status = 'CLOSED'
      must<HTMLInputElement>('safety-respond-SAFE').click()
      await press('safety-respond-submit')
      expect(lastError()).toBe('この安否確認はすでに終了しています')
      expect(q('safety-respond-submit')).toBeNull()
      expect(q('safety-respond-closed')).not.toBeNull()
    })

    it('回答の送信に失敗したら、選択と入力を残す', async () => {
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      server.state.before = (c) => {
        if (c.method === 'POST') throw new TypeError('Failed to fetch')
      }
      must<HTMLInputElement>('safety-respond-SAFE').click()
      await type('safety-respond-message', '無事です')
      await press('safety-respond-submit')
      expect(lastError()).toBe('回答の送信に失敗しました')
      expect(must<HTMLInputElement>('safety-respond-SAFE').checked).toBe(true)
      expect(must<HTMLTextAreaElement>('safety-respond-message').value).toBe('無事です')
    })

    it.each([['GUEST', 'GUEST'], ['在籍行の残る GUEST', 'MEMBER']] as const)('%s には記録も回答欄も出さず、拒否の表示と通知1枚だけにする', async (_label, role) => {
      server.state.role = role
      server.state.guest = true
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(q(listErrorId)).not.toBeNull()
      expect(q('safety-check-detail')).toBeNull()
      expect(q('safety-respond-submit')).toBeNull()
      expect(document.body.textContent).not.toContain('地震の確認')
      expect(mocks.notify.error).toHaveBeenCalledTimes(1)
    })
  })

  describe('失敗の知らせ方', () => {
    const fail = (match: RegExp, error: () => Error) => {
      const previous = server.state.before
      server.state.before = (c) => {
        if (match.test(c.path)) throw error()
        return previous?.(c)
      }
    }
    const LIST = /safety-checks$/
    const DETAIL = /safety-checks\/5$/

    it('英語の利用者には、存在しない安否確認を英語で知らせ、エラー報告も送る', async () => {
      await useNuxtApp().$i18n.setLocale('en')
      await open(page, { check: '999999' })
      expect(mocks.notify.error.mock.calls).toEqual([['An error occurred', 'This safety check was not found']])
      expect(mocks.captureQuiet).toHaveBeenCalledTimes(1)
      expect(mocks.captureQuiet.mock.lastCall![0]).toMatchObject({ statusCode: 404 })
    })

    it.each([
      ['SAFETY_010', 403, 'You do not have access to this safety check'],
      ['COMMON_001', 400, 'There are errors in the input'],
      ['COMMON_002', 403, 'You do not have permission to perform this action'],
      ['SAFETY_004', 400, 'Select your status again'],
      ['UNKNOWN_123', 400, 'Failed to load safety checks'],
    ])('BE の %s は英語で出す', async (code, status, expected) => {
      await useNuxtApp().$i18n.setLocale('en')
      fail(LIST, () => new FakeApiError(status, code))
      await open(page)
      expect(mocks.notify.error.mock.calls).toEqual([['An error occurred', expected]])
      expect(mocks.captureQuiet).toHaveBeenCalledTimes(1)
    })

    it.each([['5xx（共通の通知が別に出る）', 500, 'COMMON_999'], ['課金の案内（専用の画面が別に出る）', 402, 'ENTITLEMENT_003']] as const)('%sでは、通知を重ねず報告だけ送る', async (_label, status, code) => {
      fail(LIST, () => new FakeApiError(status, code))
      await open(page)
      expect(q(listErrorId)).not.toBeNull()
      expect(mocks.notify.error).not.toHaveBeenCalled()
      expect(mocks.captureQuiet).toHaveBeenCalledTimes(1)
    })

    it.each([['一覧', LIST], ['詳細', DETAIL]] as const)('権限なしで一覧と詳細がどちらも失敗したら、%sが後から届いても通知は1枚', async (_label, late) => {
      server.state.role = 'MEMBER'
      server.state.guest = true
      server.state.checks = [check(scopeType)]
      let release = () => {}
      server.state.before = (c) => {
        if (late.test(c.path)) return new Promise<void>((resolve) => { release = resolve })
      }
      await open(page, { check: '5' })
      release()
      await flush()
      expect(q(listErrorId)).not.toBeNull()
      expect(q('safety-check-detail-error')).not.toBeNull()
      expect(mocks.notify.error).toHaveBeenCalledTimes(1)
      expect(mocks.captureQuiet).toHaveBeenCalledTimes(2)
    })

    it('通信断で両方が失敗しても通知は1枚、原因の違う失敗はそれぞれ知らせる', async () => {
      server.state.checks = [check(scopeType)]
      fail(/safety-checks/, () => new TypeError('Failed to fetch'))
      await open(page, { check: '5' })
      expect(mocks.notify.error).toHaveBeenCalledTimes(1)
      wrapper!.unmount()
      mocks.notify.error.mockClear()
      server.state.before = undefined
      fail(LIST, () => new TypeError('Failed to fetch'))
      await open(page, { check: '999999' })
      expect(mocks.notify.error).toHaveBeenCalledTimes(2)
    })
  })

  describe('送信中に選択を替える', () => {
    /** POST を止めておき、呼ぶと再開する。 */
    function holdPost() {
      let release = () => {}
      server.state.before = (c) => {
        if (c.method === 'POST') return new Promise<void>((resolve) => { release = resolve })
      }
      return async () => {
        server.state.before = undefined
        release()
        await flush()
      }
    }
    const select = async (id: number) => press(`safety-check-item-${id}`)
    const two = () => [check(scopeType), check(scopeType, { id: 6, title: '台風の確認' })]
    const listCalls = () => calls('GET', /safety-checks$/).length
    const expectOtherRowUntouched = () => {
      expect(text('safety-check-detail')).toContain('台風の確認')
      expect(text('safety-check-status')).toBe('受付中')
      expect(must<HTMLButtonElement>('safety-respond-submit').disabled).toBe(false)
    }

    it.each([['別の行を選ぶ', true], ['選択を外す', false]] as const)('回答中に%sと、送信元の札が更新され、成功を知らせる', async (_label, other) => {
      server.state.role = 'MEMBER'
      server.state.checks = two()
      await open(page, { check: '5' })
      const resume = holdPost()
      must<HTMLInputElement>('safety-respond-SAFE').click()
      await press('safety-respond-submit')
      if (other) await select(6)
      else {
        mocks.route.query = {}
        await flush()
      }
      if (other) expectOtherRowUntouched()
      await resume()
      expect(mocks.notify.success).toHaveBeenLastCalledWith('回答を送信しました')
      expect(rows().map(r => /回答済み|未回答/.exec(r.textContent!)![0])).toEqual(['回答済み', '未回答'])
      if (other) expectOtherRowUntouched()
      else expect(q('safety-check-detail')).toBeNull()
    })

    it.each([['別の行を選ぶ', true], ['選択を外す', false]] as const)('終了中に%sと、送信元の札が終了に替わり、成功を知らせる', async (_label, other) => {
      server.state.checks = two()
      await open(page, { check: '5' })
      const resume = holdPost()
      await press('safety-check-close')
      if (other) {
        await select(6)
        expectOtherRowUntouched()
        expect(must<HTMLButtonElement>('safety-check-close').disabled).toBe(false)
        expect(must<HTMLButtonElement>('safety-check-remind').disabled).toBe(false)
      } else {
        mocks.route.query = {}
        await flush()
      }
      await resume()
      expect(mocks.notify.success).toHaveBeenLastCalledWith('安否確認を終了しました')
      expect(rows().map(r => /受付中|終了/.exec(r.textContent!)![0])).toEqual(['終了', '受付中'])
      if (other) expectOtherRowUntouched()
    })

    it('リマインド中に別の行を選んでも、一覧を取り直し、別の行の詳細は取り直さない', async () => {
      server.state.checks = two()
      await open(page, { check: '5' })
      const resume = holdPost()
      await press('safety-check-remind')
      await select(6)
      expect(must<HTMLButtonElement>('safety-check-remind').disabled).toBe(false)
      const before = [listCalls(), calls('GET', /\/6$/).length]
      await resume()
      expect(mocks.notify.success).toHaveBeenLastCalledWith('リマインダーを送信しました')
      expect([listCalls(), calls('GET', /\/6$/).length]).toEqual([before[0]! + 1, before[1]])
      expectOtherRowUntouched()
    })

    it.each([['回答', 'safety-respond-submit'], ['リマインド', 'safety-check-remind'], ['終了', 'safety-check-close']] as const)('%s中に別の行を選び、先に終了されていたら、理由を出して一覧を取り直す', async (_label, button) => {
      server.state.checks = two()
      await open(page, { check: '5' })
      const resume = holdPost()
      must<HTMLInputElement>('safety-respond-SAFE').click()
      await press(button)
      await select(6)
      server.state.checks[0]!.status = 'CLOSED'
      await resume()
      expect(lastError()).toBe('この安否確認はすでに終了しています')
      expect(rows().map(r => /受付中|終了/.exec(r.textContent!)![0])).toEqual(['終了', '受付中'])
      expectOtherRowUntouched()
    })

    it('元の行に戻っても送信中のままで、二重に送れず、完了すると自分の回答が出る', async () => {
      server.state.checks = two()
      await open(page, { check: '5' })
      const resume = holdPost()
      must<HTMLInputElement>('safety-respond-SAFE').click()
      await press('safety-respond-submit')
      await select(6)
      await select(5)
      expect(must<HTMLButtonElement>('safety-respond-submit').disabled).toBe(true)
      expect(calls('POST', /respond$/)).toHaveLength(1)
      await resume()
      expect(text('safety-my-response')).toContain('無事')
    })
  })

  it('役割の取得に失敗したら、一般メンバー扱いにせずエラー表示にし、再試行で戻る', async () => {
    server.state.checks = [check(scopeType)]
    server.state.before = (c) => {
      if (c.path.endsWith('/me/permissions')) throw new FakeApiError(400, 'X')
    }
    await open(page)
    expect(q(listErrorId)).not.toBeNull()
    server.state.before = undefined
    await press(`${listErrorId}-retry`)
    expect(rows()).toHaveLength(1)
    expect(q('safety-check-start')).not.toBeNull()
  })

  describe('チーム名・組織名の表示（CMP-261229-0547）', () => {
    const [plural, kind] = scopeType === 'TEAM' ? ['teams', 'チーム'] as const : ['organizations', '組織'] as const
    const name = () => server.state.scopeNames[plural]
    const detailCalls = () => calls('GET', /\/(teams|organizations)\/scope-slug$/)

    it.each(['ADMIN', 'MEMBER'] as const)('B-9: 見出しの下に種別と正式名が出る。一覧が0件でも出る（%s）', async (role) => {
      server.state.role = role
      await open(page)
      expect(rows()).toHaveLength(0)
      expect(text('safety-scope-name')).toBe(`${kind} ${name()}`)
      expect(detailCalls()).toHaveLength(1)
    })

    it('B-10: お知らせのリンク（?check=）から開いた詳細にも種別と名前が出る。詳細 API の取得は1回のまま', async () => {
      server.state.role = 'MEMBER'
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(must('safety-check-detail').querySelector('[data-testid="safety-detail-scope-name"]')?.textContent?.replace(/\s+/g, ' ').trim())
        .toBe(`${kind} ${name()}`)
      expect(detailCalls()).toHaveLength(1)
    })

    it('B-11: チーム・組織を見られない人には名前を出さない', async () => {
      server.state.scopeVisible = false
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(q('safety-scope-name')).toBeNull()
      expect(q('safety-detail-scope-name')).toBeNull()
      expect(document.body.textContent).not.toContain(name())
      expect(q(listErrorId)).not.toBeNull()
    })

    it('B-12: 100字の区切りのない名前でも折り返せる指定が付く', async () => {
      server.state.scopeNames[plural] = 'W'.repeat(100)
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      for (const id of ['safety-scope-name', 'safety-detail-scope-name']) {
        expect(text(id)).toContain('W'.repeat(100))
        expect(must(id).closest('[class*="overflow-wrap:anywhere"]'), id).not.toBeNull()
        expect(must(id).closest('.min-w-0'), id).not.toBeNull()
      }
    })

    it('B-9: 種別は表示言語で出る（英語の画面）', async () => {
      await useNuxtApp().$i18n.setLocale('en')
      await open(page)
      expect(text('safety-scope-name')).toBe(`${scopeType === 'TEAM' ? 'Team' : 'Organization'} ${name()}`)
    })

    // 残りの言語は画面を切り替えず文言ファイルで確かめる（言語の読み込みが遅く、時間切れが後続の試験を汚すため）
    it.each([
      ['ja', 'チーム', '組織'], ['en', 'Team', 'Organization'], ['de', 'Team', 'Organisation'],
      ['es', 'Equipo', 'Organización'], ['ko', '팀', '조직'], ['zh', '团队', '组织'],
    ])('B-9: %s に種別の文言がある', (locale, team, organization) => {
      const messages = JSON.parse(readFileSync(`app/locales/${locale}/safety_check.json`, 'utf-8'))
      expect(messages.safetyCheck.scope_type).toEqual({ TEAM: team, ORGANIZATION: organization })
    })
  })
})

/**
 * CMP-261229-0547: SafetyCheckPanel は slug の変化を監視せず、数値 ID と名前を持ち越す。
 * 別のチーム・組織の安否確認へ移るとページが作り直される（NuxtPage の key が slug ごとに変わる）ことが前提なので、ここで固定する。
 */
describe('別のチーム・組織の安否確認へ移るとページが作り直される', () => {
  it.each(['teams', 'organizations'])('/%s/{slug}/safety は、親と子のどちらの key も slug ごとに変わる', (base) => {
    const router = useRouter()
    const keys = (slug: string) => {
      const route = router.resolve(`/${base}/${slug}/safety`)
      expect(route.matched).toHaveLength(2)
      return route.matched.map((record) => {
        const Component = { type: record.components!.default }
        return generateRouteKey({ route, Component } as unknown as Parameters<typeof generateRouteKey>[0])
      })
    }
    const before = keys('scope-a')
    keys('scope-b').forEach((key, depth) => expect(key, `depth ${depth}`).not.toBe(before[depth]))
  })
})
