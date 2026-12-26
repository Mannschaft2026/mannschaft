// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, toValue, watch } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import ScopeDeniedEntry from './ScopeDeniedEntry.vue'
import en from '~/locales/en/common.json'

/**
 * CMP-261010-1128 AC-1128-30・31・32・33・33b・34（FE 試練）: 詳細が拒否されたときの入口判定の部品 `ScopeDeniedEntry`。
 * 入口カード・取消カード・「見つかりません」の出し分けを、子のカードも実物で描いて確かめる（結合）。
 *
 * 試練が定める契約（実装はこれに合わせる。陣立て書 §2.1-9・10）:
 * - 部品: `components/ScopeDeniedEntry.vue`。props は
 *     `scopeType: 'TEAM' | 'ORGANIZATION'`（必須）、`slug: string`（必須）、
 *     `verifyDetail?: boolean`（既定 false。経路 (b) 親の childNotFound 経由のときだけ true で、まず詳細 GET を 1 回取る）。
 *   emit は `approved`（「状態を更新」で APPROVED になったとき。親は詳細を取り直す）。
 * - 判定は composable `composables/useSupporterEntry.ts` が行い、要求はすべて `useApi()` に次のパスで出す:
 *     入口   GET    /api/v1/{teams|organizations}/{slug}/supporter-entry   → { data: { scopeType, name, followStatus } }
 *     状態   GET    /api/v1/{teams|organizations}/{slug}/follow/status     → { data: { status } }
 *     申請   POST   /api/v1/{teams|organizations}/{slug}/follow
 *     取消   DELETE /api/v1/{teams|organizations}/{slug}/follow
 *     詳細   GET    /api/v1/{teams|organizations}/{slug}                   （verifyDetail のときだけ）
 * - 順序: 未ログイン・閉鎖中（useExtendedScopeOpen が偽）→ 何も呼ばず「見つかりません」。
 *   verifyDetail なら詳細 GET → 200 は「見つかりません」（入口・状態を呼ばない）、403/404 は次へ。
 *   入口 GET → 200 は入口カード。404 は状態 GET → PENDING は取消カード、それ以外は「見つかりません」。
 *   入口 GET の 5xx は再試行できるエラー表示（`scope-denied-entry-error` に loadFailed、`scope-denied-entry-retry` に retry）。429 は同じ枠に rateLimited の文言。
 * - 描画（data-testid）:
 *     入口カード `supporter-entry-card`（名前・title・description）／申請 `supporter-entry-apply`／状態 `supporter-entry-status`／
 *     取消 `supporter-entry-cancel`／状態を更新 `supporter-entry-refresh`／文言 `supporter-entry-message`
 *     取消カード `supporter-pending-cancel-card`（名前を出さない）／取消 `supporter-pending-cancel`／文言 `supporter-entry-message`
 *     見つかりません: 既存の `ScopeNotFound`
 * - 文言は common.json の `common.supporterEntry.*`（キー一覧は tests/unit/i18n/cmp1128-locale-completeness.spec.ts）。
 */

const load = (): Record<string, unknown> => JSON.parse(readFileSync(resolve('app/locales/en/common.json'), 'utf-8'))
/** 生の en の訳（キーが無ければ失敗させる）。 */
function tr(key: string): string {
  const v = key.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), load())
  if (typeof v !== 'string') throw new Error(`en/common.json に ${key} が無い`)
  return v
}

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  handleApiError: vi.fn(),
  gateOpen: { value: true },
  auth: { isAuthenticated: true },
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: mocks.success, error: mocks.error, warn: vi.fn(), info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }) }))
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed } = await import('vue')
  return { useExtendedScopeOpen: () => computed(() => mocks.gateOpen.value) }
})
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => mocks.auth }))
vi.stubGlobal('useApi', () => mocks.api)
vi.stubGlobal('useNotification', () => ({ success: mocks.success, error: mocks.error, warn: vi.fn(), info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }))
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => mocks.gateOpen.value))
vi.stubGlobal('useAuthStore', () => mocks.auth)
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('shallowRef', shallowRef)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('toValue', toValue)
vi.stubGlobal('onMounted', onMounted)
vi.stubGlobal('onBeforeUnmount', onBeforeUnmount)

type Scope = 'TEAM' | 'ORGANIZATION'
type Status = 'NONE' | 'PENDING' | 'APPROVED'
const base = (scope: Scope, slug: string) => `/api/v1/${scope === 'TEAM' ? 'teams' : 'organizations'}/${slug}`

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status, status, response: { status }, data: code ? { error: { code } } : undefined,
  })
}

interface Call { url: string, method: string }
function calls(): Call[] {
  return mocks.api.mock.calls.map(c => ({
    url: String(c[0]).split('?')[0]!,
    method: String((c[1] as { method?: string } | undefined)?.method ?? 'GET').toUpperCase(),
  }))
}
const count = (url: string, method = 'GET') => calls().filter(c => c.url === url && c.method === method).length

/** 応答の表（URL+メソッド → 応答関数）。表に無い要求は 500 で落とす（想定外の要求を黙って通さない）。 */
type Handler = () => Promise<unknown>
let routes: Map<string, Handler>
function on(method: string, url: string, h: Handler) {
  routes.set(`${method} ${url}`, h)
}
const ok = (data: unknown): Handler => async () => ({ data })
const fail = (status: number, code?: string): Handler => async () => { throw apiError(status, code) }

function entryOk(scope: Scope, slug: string, name: string, followStatus: Status) {
  on('GET', `${base(scope, slug)}/supporter-entry`, ok({ scopeType: scope, name, followStatus }))
}

const ButtonStub = {
  props: ['label', 'disabled', 'loading'],
  emits: ['click'],
  template: '<button type="button" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>',
}
const NotFoundStub = { template: '<div data-testid="scope-not-found" />' }

function mountEntry(props: { scopeType: Scope, slug: string, verifyDetail?: boolean }) {
  return mount(ScopeDeniedEntry, {
    props,
    global: {
      plugins: [createI18n({ legacy: false, locale: 'en', messages: { en } as never })],
      stubs: { Button: ButtonStub, ScopeNotFound: NotFoundStub, NuxtLink: true },
    },
  })
}
const q = (id: string) => `[data-testid="${id}"]`

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.auth.isAuthenticated = true
  routes = new Map()
  mocks.api.mockImplementation(async (url: unknown, opts?: { method?: string }) => {
    const key = `${String(opts?.method ?? 'GET').toUpperCase()} ${String(url).split('?')[0]}`
    const h = routes.get(key)
    if (!h) throw apiError(500)
    return h()
  })
})

describe.each(['TEAM', 'ORGANIZATION'] as const)('ScopeDeniedEntry（%s）出し分け（AC-1128-30・33b・34）', (scope) => {
  it('入口 200 なら入口カードに名前・説明・「サポーター申請」を出し、状態 GET は呼ばない（入口の followStatus を使う）', async () => {
    entryOk(scope, 'secret', 'Hidden Club', 'NONE')
    const wrapper = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()

    const card = wrapper.find(q('supporter-entry-card'))
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('Hidden Club')
    expect(card.text()).toContain(tr('common.supporterEntry.title'))
    expect(card.text()).toContain(tr('common.supporterEntry.description'))
    expect(wrapper.find(q('supporter-entry-apply')).text()).toBe(tr('common.supporterEntry.apply'))
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)
    expect(count(`${base(scope, 'secret')}/supporter-entry`)).toBe(1)
    expect(count(`${base(scope, 'secret')}/follow/status`)).toBe(0)
    // 経路 (a)(c) は詳細の拒否が確定済み。詳細 GET を取り直さない
    expect(count(base(scope, 'secret'))).toBe(0)
  })

  it('入口 200・PENDING なら承認待ちと取消・状態を更新を出し、申請ボタンは出さない（開き直しても状態を保つ）', async () => {
    entryOk(scope, 'secret', 'Hidden Club', 'PENDING')
    const wrapper = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()

    expect(wrapper.find(q('supporter-entry-status')).text()).toContain(tr('common.supporterEntry.statusPending'))
    expect(wrapper.find(q('supporter-entry-cancel')).text()).toBe(tr('common.supporterEntry.cancel'))
    expect(wrapper.find(q('supporter-entry-refresh')).text()).toBe(tr('common.supporterEntry.refresh'))
    expect(wrapper.find(q('supporter-entry-apply')).exists()).toBe(false)
  })

  it('入口 404・状態 PENDING なら取消カード（名前を出さない）。取り消すと「見つかりません」', async () => {
    on('GET', `${base(scope, 'off')}/supporter-entry`, fail(404, scope === 'TEAM' ? 'TEAM_001' : 'ORG_001'))
    on('GET', `${base(scope, 'off')}/follow/status`, ok({ status: 'PENDING' }))
    on('DELETE', `${base(scope, 'off')}/follow`, ok(null))
    const wrapper = mountEntry({ scopeType: scope, slug: 'off' })
    await flushPromises()

    const card = wrapper.find(q('supporter-pending-cancel-card'))
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain(tr('common.supporterEntry.pendingCancelMessage'))
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)

    await wrapper.find(q('supporter-pending-cancel')).trigger('click')
    await flushPromises()
    expect(count(`${base(scope, 'off')}/follow`, 'DELETE')).toBe(1)
    expect(wrapper.find(q('supporter-pending-cancel-card')).exists()).toBe(false)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
  })

  it.each(['NONE', 'APPROVED'] as const)('入口 404・状態 %s なら「見つかりません」（取消カードは出さない）', async (status) => {
    on('GET', `${base(scope, 'gone')}/supporter-entry`, fail(404))
    on('GET', `${base(scope, 'gone')}/follow/status`, ok({ status }))
    const wrapper = mountEntry({ scopeType: scope, slug: 'gone' })
    await flushPromises()

    expect(count(`${base(scope, 'gone')}/supporter-entry`)).toBe(1)
    expect(count(`${base(scope, 'gone')}/follow/status`)).toBe(1)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-pending-cancel-card')).exists()).toBe(false)
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
  })

  it('入口 404・状態も 404（不在 slug）なら「見つかりません」で、メンバー限定・OFF・ブロックと同じ DOM（AC-1128-34）', async () => {
    on('GET', `${base(scope, 'nope')}/supporter-entry`, fail(404))
    on('GET', `${base(scope, 'nope')}/follow/status`, fail(404))
    const missing = mountEntry({ scopeType: scope, slug: 'nope' })
    await flushPromises()

    on('GET', `${base(scope, 'members-only')}/supporter-entry`, fail(404))
    on('GET', `${base(scope, 'members-only')}/follow/status`, ok({ status: 'NONE' }))
    const membersOnly = mountEntry({ scopeType: scope, slug: 'members-only' })
    await flushPromises()

    expect(count(`${base(scope, 'nope')}/supporter-entry`)).toBe(1)
    expect(missing.find(q('scope-not-found')).exists()).toBe(true)
    expect(missing.html()).toBe(membersOnly.html())
  })

  it('閉鎖中は入口・状態を呼ばず「見つかりません」（AC-1128-30 (d)）', async () => {
    mocks.gateOpen.value = false
    entryOk(scope, 'secret', 'Hidden Club', 'NONE')
    const wrapper = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()

    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
    expect(mocks.api).not.toHaveBeenCalled()
    // 開放中なら同じ条件で入口カードが出る（閉鎖が原因で出ないことの対照）
    mocks.gateOpen.value = true
    const open = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()
    expect(open.find(q('supporter-entry-card')).exists()).toBe(true)
  })

  it('未ログインなら入口・状態を呼ばず「見つかりません」で、名前を出さない（AC-1128-31）', async () => {
    mocks.auth.isAuthenticated = false
    entryOk(scope, 'secret', 'Hidden Club', 'NONE')
    const wrapper = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()

    expect(mocks.api).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('Hidden Club')
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
    // ログイン後（同じ URL で開き直す）は入口カード
    mocks.auth.isAuthenticated = true
    const after = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()
    expect(after.find(q('supporter-entry-card')).text()).toContain('Hidden Club')
  })

  it('入口 GET の 5xx は「見つかりません」にせず再試行できるエラー表示。再試行で入口カード', async () => {
    let first = true
    on('GET', `${base(scope, 'secret')}/supporter-entry`, async () => {
      if (first) { first = false; throw apiError(503) }
      return { data: { scopeType: scope, name: 'Hidden Club', followStatus: 'NONE' } }
    })
    const wrapper = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()

    expect(wrapper.find(q('scope-denied-entry-error')).text()).toContain(tr('common.supporterEntry.loadFailed'))
    expect(wrapper.find(q('scope-denied-entry-retry')).text()).toBe(tr('common.supporterEntry.retry'))
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)
    await wrapper.find(q('scope-denied-entry-retry')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('supporter-entry-card')).text()).toContain('Hidden Club')
  })

  it('入口 GET の 429 は「しばらくしてからお試しください」を出す（AC-1128-32）', async () => {
    on('GET', `${base(scope, 'secret')}/supporter-entry`, fail(429))
    const wrapper = mountEntry({ scopeType: scope, slug: 'secret' })
    await flushPromises()

    expect(wrapper.find(q('scope-denied-entry-error')).text()).toContain(tr('common.supporterEntry.rateLimited'))
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(false)
  })
})

describe('経路 (b) verifyDetail（親の childNotFound 経由。AC-1128-30）', () => {
  it('詳細 GET が 200（閲覧できる所属者で子の機能だけ拒否）なら入口・状態を呼ばず「見つかりません」', async () => {
    on('GET', base('ORGANIZATION', 'mine'), ok({ id: 'mine' }))
    entryOk('ORGANIZATION', 'mine', 'My Org', 'APPROVED')
    const wrapper = mountEntry({ scopeType: 'ORGANIZATION', slug: 'mine', verifyDetail: true })
    await flushPromises()

    expect(count(base('ORGANIZATION', 'mine'))).toBe(1)
    expect(count(`${base('ORGANIZATION', 'mine')}/supporter-entry`)).toBe(0)
    expect(count(`${base('ORGANIZATION', 'mine')}/follow/status`)).toBe(0)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
  })

  it.each([403, 404])('詳細 GET が %i なら入口へ進み、入口カードを出す（詳細 GET は 1 回だけ）', async (status) => {
    on('GET', base('ORGANIZATION', 'secret'), fail(status))
    entryOk('ORGANIZATION', 'secret', 'Hidden Org', 'NONE')
    const wrapper = mountEntry({ scopeType: 'ORGANIZATION', slug: 'secret', verifyDetail: true })
    await flushPromises()

    expect(count(base('ORGANIZATION', 'secret'))).toBe(1)
    expect(count(`${base('ORGANIZATION', 'secret')}/supporter-entry`)).toBe(1)
    expect(wrapper.find(q('supporter-entry-card')).text()).toContain('Hidden Org')
  })

  it('閉鎖中は詳細 GET も含めて何も呼ばない', async () => {
    mocks.gateOpen.value = false
    on('GET', base('ORGANIZATION', 'secret'), fail(403))
    entryOk('ORGANIZATION', 'secret', 'Hidden Org', 'NONE')
    const wrapper = mountEntry({ scopeType: 'ORGANIZATION', slug: 'secret', verifyDetail: true })
    await flushPromises()

    expect(mocks.api).not.toHaveBeenCalled()
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
    mocks.gateOpen.value = true
    const open = mountEntry({ scopeType: 'ORGANIZATION', slug: 'secret', verifyDetail: true })
    await flushPromises()
    expect(open.find(q('supporter-entry-card')).exists()).toBe(true)
  })
})

describe('申請・取消・状態の更新（AC-1128-32・33）', () => {
  it('申請で POST follow を 1 回だけ送り（連打しても二重送信しない）、承認待ちを出す', async () => {
    entryOk('TEAM', 'secret', 'Hidden Club', 'NONE')
    let resolvePost: (v: unknown) => void = () => {}
    on('POST', `${base('TEAM', 'secret')}/follow`, () => new Promise((r) => { resolvePost = r }))
    on('GET', `${base('TEAM', 'secret')}/follow/status`, ok({ status: 'PENDING' }))
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'secret' })
    await flushPromises()

    const apply = wrapper.find(q('supporter-entry-apply'))
    await apply.trigger('click')
    await apply.trigger('click')
    await wrapper.find(q('supporter-entry-apply')).trigger('click')
    await flushPromises()
    expect(count(`${base('TEAM', 'secret')}/follow`, 'POST')).toBe(1)

    resolvePost({ data: null })
    await flushPromises()
    expect(wrapper.find(q('supporter-entry-status')).text()).toContain(tr('common.supporterEntry.statusPending'))
    expect(wrapper.find(q('supporter-entry-cancel')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-apply')).exists()).toBe(false)
    expect(count(`${base('TEAM', 'secret')}/follow`, 'POST')).toBe(1)
  })

  it('取消で DELETE follow を送り、申請前（NONE）の表示に戻る', async () => {
    entryOk('ORGANIZATION', 'secret', 'Hidden Org', 'PENDING')
    on('DELETE', `${base('ORGANIZATION', 'secret')}/follow`, ok(null))
    on('GET', `${base('ORGANIZATION', 'secret')}/follow/status`, ok({ status: 'NONE' }))
    const wrapper = mountEntry({ scopeType: 'ORGANIZATION', slug: 'secret' })
    await flushPromises()

    await wrapper.find(q('supporter-entry-cancel')).trigger('click')
    await flushPromises()
    expect(count(`${base('ORGANIZATION', 'secret')}/follow`, 'DELETE')).toBe(1)
    expect(wrapper.find(q('supporter-entry-apply')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-status')).exists()).toBe(false)
    expect(wrapper.find(q('supporter-entry-card')).text()).toContain('Hidden Org')
  })

  it.each([
    ['429', () => apiError(429), 'common.supporterEntry.rateLimited'],
    ['403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN（SYSTEM_ADMIN 単独）', () => apiError(403, 'MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN'), 'common.supporterEntry.applyFailed'],
  ])('申請の %s は理由の文言を出し、申請ボタンを残す', async (_label, err, key) => {
    entryOk('TEAM', 'secret', 'Hidden Club', 'NONE')
    on('POST', `${base('TEAM', 'secret')}/follow`, async () => { throw err() })
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'secret' })
    await flushPromises()

    await wrapper.find(q('supporter-entry-apply')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('supporter-entry-message')).text()).toBe(tr(key))
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-apply')).exists()).toBe(true)
  })

  it('申請の 409 SUPPORTER_001 は理由の文言を出し、入口と状態を取り直して承認待ちに移る（申請ボタンは残さない）', async () => {
    entryOk('TEAM', 'secret', 'Hidden Club', 'NONE')
    on('POST', `${base('TEAM', 'secret')}/follow`, async () => {
      entryOk('TEAM', 'secret', 'Hidden Club', 'PENDING')
      throw apiError(409, 'SUPPORTER_001')
    })
    on('GET', `${base('TEAM', 'secret')}/follow/status`, ok({ status: 'PENDING' }))
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'secret' })
    await flushPromises()

    await wrapper.find(q('supporter-entry-apply')).trigger('click')
    await flushPromises()
    expect(count(`${base('TEAM', 'secret')}/follow`, 'POST')).toBe(1)
    expect(count(`${base('TEAM', 'secret')}/supporter-entry`)).toBe(2)
    expect(count(`${base('TEAM', 'secret')}/follow/status`)).toBe(1)
    expect(wrapper.find(q('supporter-entry-message')).text()).toBe(tr('common.supporterEntry.alreadyApplied'))
    expect(wrapper.find(q('supporter-entry-status')).text()).toBe(tr('common.supporterEntry.statusPending'))
    expect(wrapper.find(q('supporter-entry-cancel')).exists()).toBe(true)
    expect(wrapper.find(q('supporter-entry-apply')).exists()).toBe(false)
  })

  it('「状態を更新」で APPROVED なら approved を emit する（親が詳細を取り直してシェルを通常表示に戻す）', async () => {
    entryOk('TEAM', 'secret', 'Hidden Club', 'PENDING')
    on('GET', `${base('TEAM', 'secret')}/follow/status`, ok({ status: 'APPROVED' }))
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'secret' })
    await flushPromises()

    await wrapper.find(q('supporter-entry-refresh')).trigger('click')
    await flushPromises()
    expect(count(`${base('TEAM', 'secret')}/follow/status`)).toBe(1)
    expect(wrapper.emitted('approved')).toHaveLength(1)
  })

  it('「状態を更新」で PENDING のままなら emit せず承認待ちのまま', async () => {
    entryOk('TEAM', 'secret', 'Hidden Club', 'PENDING')
    on('GET', `${base('TEAM', 'secret')}/follow/status`, ok({ status: 'PENDING' }))
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'secret' })
    await flushPromises()

    await wrapper.find(q('supporter-entry-refresh')).trigger('click')
    await flushPromises()
    expect(wrapper.emitted('approved')).toBeUndefined()
    expect(wrapper.find(q('supporter-entry-status')).text()).toContain(tr('common.supporterEntry.statusPending'))
  })
})

describe('slug 切替時の遅れた応答（AC-1128-30 stale）', () => {
  it('旧 slug の入口応答が新 slug の判定の後に届いても捨てる', async () => {
    let resolveOld: (v: unknown) => void = () => {}
    on('GET', `${base('TEAM', 'old')}/supporter-entry`, () => new Promise((r) => { resolveOld = r }))
    on('GET', `${base('TEAM', 'new')}/supporter-entry`, fail(404))
    on('GET', `${base('TEAM', 'new')}/follow/status`, ok({ status: 'NONE' }))
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'old' })
    await flushPromises()

    await wrapper.setProps({ slug: 'new' })
    await flushPromises()
    expect(count(`${base('TEAM', 'new')}/supporter-entry`)).toBe(1)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)

    resolveOld({ data: { scopeType: 'TEAM', name: 'Old Club', followStatus: 'NONE' } })
    await flushPromises()
    expect(wrapper.text()).not.toContain('Old Club')
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(false)
    expect(wrapper.find(q('scope-not-found')).exists()).toBe(true)
  })

  it('旧 slug の状態応答（PENDING）が新 slug の入口カードの後に届いても取消カードにしない', async () => {
    let resolveOldStatus: (v: unknown) => void = () => {}
    on('GET', `${base('TEAM', 'old')}/supporter-entry`, fail(404))
    on('GET', `${base('TEAM', 'old')}/follow/status`, () => new Promise((r) => { resolveOldStatus = r }))
    entryOk('TEAM', 'new', 'New Club', 'NONE')
    const wrapper = mountEntry({ scopeType: 'TEAM', slug: 'old' })
    await flushPromises()

    await wrapper.setProps({ slug: 'new' })
    await flushPromises()
    expect(wrapper.find(q('supporter-entry-card')).text()).toContain('New Club')

    resolveOldStatus({ data: { status: 'PENDING' } })
    await flushPromises()
    expect(wrapper.find(q('supporter-pending-cancel-card')).exists()).toBe(false)
    expect(wrapper.find(q('supporter-entry-card')).text()).toContain('New Club')
  })
})
