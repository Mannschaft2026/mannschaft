import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive, ref, type Component } from 'vue'
import TeamSafety from '~/pages/teams/[slug]/safety.vue'
import OrgSafety from '~/pages/organizations/[slug]/safety.vue'
import { createSafetyCheckServer, FakeApiError, ME, NUMERIC_SCOPE_ID, type FakeCall, type FakeCheck } from './safetyCheckFakeServer'

/**
 * CMP-261225-1334: 安否確認の画面を、実際の API の要求・応答の形（safetyCheckFakeServer.ts）で動かして検証する。
 * useSafetyCheckApi ではなく useApi を差し替えるので、送る URL・本文と受け取る応答の食い違いがここで落ちる。
 */
const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() },
  navigate: vi.fn(),
  route: undefined as unknown as { path: string, params: { slug: string }, query: Record<string, string> },
}))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useRoute', () => () => mocks.route)
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useNotification', () => () => mocks.notify)
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn(), captureQuiet: vi.fn() }))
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
    const adminCalls = () => server.state.calls.filter((c: FakeCall) => /(results|unresponded|remind|close)$/.test(c.path))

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

    it('GUEST は対象外なので、回答フォームを出さず案内を出す', async () => {
      server.state.role = 'GUEST'
      server.state.checks = [check(scopeType)]
      await open(page, { check: '5' })
      expect(q('safety-respond-submit')).toBeNull()
      expect(q('safety-respond-not-target')).not.toBeNull()
    })
  })

  it('役割の取得に失敗したら、一般メンバー扱いにせずエラー表示にし、再試行で戻る', async () => {
    server.state.checks = [check(scopeType)]
    server.state.before = (c) => {
      if (c.path.endsWith('/me/permissions')) throw new FakeApiError(400, 'X')
    }
    await open(page)
    const errorId = scopeType === 'TEAM' ? 'safety-team-list-error-state' : 'safety-org-list-error-state'
    expect(q(errorId)).not.toBeNull()
    server.state.before = undefined
    await press(`${errorId}-retry`)
    expect(rows()).toHaveLength(1)
    expect(q('safety-check-start')).not.toBeNull()
  })
})
