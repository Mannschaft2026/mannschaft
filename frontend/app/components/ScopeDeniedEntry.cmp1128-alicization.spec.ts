// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, toValue, watch, type Ref } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import ScopeDeniedEntry from './ScopeDeniedEntry.vue'
import { TEAM_ACCESS_GATE_RELOAD } from '~/composables/useTeamAccessGate'
import type { SupportedLocale } from '~/utils/normalizeLocale'
import de from '~/locales/de/common.json'
import en from '~/locales/en/common.json'
import es from '~/locales/es/common.json'
import ja from '~/locales/ja/common.json'
import ko from '~/locales/ko/common.json'
import zh from '~/locales/zh/common.json'

/**
 * CMP-261010-1128 アリシゼーション #3・#4（低・FE 試練）: 詳細が拒否されたときの入口判定の部品 `ScopeDeniedEntry`。
 * 子のカード（SupporterEntryCard・SupporterPendingCancelCard）と「見つかりません」（ScopeNotFound）を実物で描く結合。
 *
 * #3（409 `SUPPORTER_001`）: 古いタブの申請が 409 になったら、本人の状態と入口を取り直して承認待ち（承認待ちです・取消・状態を更新）
 *   または取消カードに移る。取り直しに失敗したら「状態を更新」の失敗と同じく、カードのまま理由の文言（role="alert"）を出す。
 *   閉鎖中は取り直さない。契約の詳細は composables/useSupporterEntry.cmp1128-conflict.spec.ts。
 *
 * #4（a11y）: 申請・取消の後の状態の変化を支援技術に伝える。
 * - 状態の文言（「承認待ちです」・取消後の「見つかりません」）は live region（`role="status"` か `aria-live="polite"`）の中に出る。
 *   live region は**変化の前から DOM にある**こと（文言と一緒に差し込まれた live region は読み上げられないスクリーンリーダーがある）。
 * - 操作の後、押したボタンが消えてもフォーカスを BODY に落とさず、新しい状態を表す要素へ移す（tabindex="-1" で受けられるようにする）:
 *     申請 → 承認待ち: 状態の文言 `supporter-entry-status`（「承認待ちです」）
 *     入口カードで取消 → 申請前: カードの見出し（`supporter-entry-card` の h2。スコープの名前）
 *     取消カードで取消 → 見つかりません: `scope-not-found` の見出し（h2）
 *   リポジトリの流儀: 状態が変わった後は、状態の要素（role="status" + tabindex="-1"）か見出し（tabindex="-1"）へ移す
 *   （BillingPlanChangeDialog.vue の AC-132 `plan-change-status`、pages/my/ranch/diagnosis.vue の `tieNotice`、
 *   RanchNaming.vue の確認文、organizations/[slug]/settings/notification-credits.vue の `paymentHeading`）。
 */

const LOCALE: SupportedLocale = 'en'
const messages = { ja, en, zh, ko, es, de }
const t = createI18n({ legacy: false, locale: LOCALE, messages: structuredClone(messages) }).global.t

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  captureQuiet: vi.fn(),
  auth: { isAuthenticated: true },
  gateOpen: null as unknown as Ref<boolean>,
}))
mocks.gateOpen = ref(true)
// Nuxt 4 はテンプレートのリンクを直接生成するため、happy-dom でも既存のリンク stub を使う。
vi.mock('#app/components/nuxt-link', async (importOriginal) => {
  const actual = await importOriginal<typeof import('#app/components/nuxt-link')>()
  const { h } = await import('vue')
  const link = (_component: unknown, props: { to?: string } | null, slots: import('vue').Slots | null) =>
    h('a', { href: props?.to ?? '#' }, slots?.default?.() ?? [])
  return { ...actual, createNuxtLinkVNode: link, createNuxtLinkBlock: link }
})
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed } = await import('vue')
  return { useExtendedScopeOpen: () => computed(() => mocks.gateOpen.value) }
})
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => mocks.auth }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: mocks.captureQuiet }) }))
vi.stubGlobal('useApi', () => mocks.api)
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => mocks.gateOpen.value))
vi.stubGlobal('useAuthStore', () => mocks.auth)
vi.stubGlobal('useErrorReport', () => ({ captureQuiet: mocks.captureQuiet }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('shallowRef', shallowRef)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('toValue', toValue)
vi.stubGlobal('nextTick', nextTick)
vi.stubGlobal('onMounted', onMounted)
vi.stubGlobal('onBeforeUnmount', onBeforeUnmount)

type Scope = 'TEAM' | 'ORGANIZATION'
type Status = 'NONE' | 'PENDING' | 'APPROVED'
const SLUG = 'secret'
const base = (scope: Scope) => `/api/v1/${scope === 'TEAM' ? 'teams' : 'organizations'}/${SLUG}`

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status, status, response: { status }, data: code ? { error: { code } } : undefined,
  })
}

/** 応答の表（メソッド+URL → 呼ばれた順に使う応答の列。最後の応答を使い回す）。表に無い要求は 500。 */
type Handler = () => Promise<unknown>
let routes: Map<string, Handler[]>
function on(method: string, url: string, ...handlers: Handler[]) {
  routes.set(`${method} ${url}`, handlers)
}
const ok = (data: unknown): Handler => async () => ({ data })
const fail = (status: number, code?: string): Handler => async () => { throw apiError(status, code) }
const entryOk = (scope: Scope, followStatus: Status, name = 'Hidden Club'): Handler =>
  ok({ scopeType: scope, name, followStatus })
const noContent: Handler = async () => undefined

function requests(): string[] {
  return mocks.api.mock.calls.map(c =>
    `${String((c[1] as { method?: string } | undefined)?.method ?? 'GET').toUpperCase()} ${String(c[0]).split('?')[0]}`)
}

const ButtonStub = {
  props: ['label', 'disabled', 'loading'],
  emits: ['click'],
  template: '<button type="button" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>',
}

let wrapper: VueWrapper | undefined
function mountEntry(scope: Scope, options: { verifyDetail?: boolean, reloadGate?: () => Promise<void> } = {}) {
  wrapper = mount(ScopeDeniedEntry, {
    props: { scopeType: scope, slug: SLUG, verifyDetail: options.verifyDetail },
    attachTo: document.body,
    global: {
      plugins: [createI18n({ legacy: false, locale: LOCALE, messages })],
      provide: options.reloadGate ? { [TEAM_ACCESS_GATE_RELOAD]: options.reloadGate } : {},
      stubs: { Button: ButtonStub, NuxtLink: { template: '<a href="#"><slot /></a>' }, LoadingBounce: true },
    },
  })
  return wrapper
}
const q = (id: string) => `[data-testid="${id}"]`
const LIVE = '[role="status"], [aria-live="polite"]'

/** 押す（キーボード利用者と同じく、押す前にフォーカスを置く）。 */
async function press(w: VueWrapper, id: string) {
  const button = w.find(q(id))
  expect(button.exists(), `${id} がある`).toBe(true)
  ;(button.element as HTMLElement).focus()
  expect(document.activeElement).toBe(button.element)
  await button.trigger('click')
  await flushPromises()
  await nextTick()
}

/** 要素を囲む live region（自身を含む）。 */
function liveRegionOf(el: Element): Element | null {
  return el.closest(LIVE)
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.auth.isAuthenticated = true
  routes = new Map()
  const used = new Map<string, number>()
  mocks.api.mockImplementation(async (url: unknown, opts?: { method?: string }) => {
    const key = `${String(opts?.method ?? 'GET').toUpperCase()} ${String(url).split('?')[0]}`
    const list = routes.get(key)
    if (!list || list.length === 0) throw apiError(500)
    const n = used.get(key) ?? 0
    used.set(key, n + 1)
    return list[Math.min(n, list.length - 1)]!()
  })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

// ───────── #3 409 SUPPORTER_001 ─────────

describe.each(['TEAM', 'ORGANIZATION'] as const)('#3 申請の 409 SUPPORTER_001 の後に取り直す（%s）', (scope) => {
  it('別タブで申請済み（PENDING）なら、承認待ちです・取消・状態を更新に移り、申請ボタンを消す。文言 alreadyApplied も出す', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'PENDING'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, fail(409, 'SUPPORTER_001'))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')

    expect(requests()).toContain(`GET ${base(scope)}/follow/status`)
    expect(w.find(q('supporter-entry-card')).exists()).toBe(true)
    expect(w.find(q('supporter-entry-apply')).exists(), '申請ボタンは消える').toBe(false)
    expect(w.find(q('supporter-entry-status')).text()).toBe(t('common.supporterEntry.statusPending'))
    expect(w.find(q('supporter-entry-cancel')).exists(), '取り消せる').toBe(true)
    expect(w.find(q('supporter-entry-refresh')).exists()).toBe(true)
    expect(w.find(q('supporter-entry-message')).text()).toBe(t('common.supporterEntry.alreadyApplied'))
  })

  it('入口の資格を失っていても（入口 404）本人が PENDING なら取消カードに移る（名前は出さない）', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, fail(409, 'SUPPORTER_001'))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')

    expect(w.find(q('supporter-pending-cancel-card')).exists()).toBe(true)
    expect(w.find(q('supporter-pending-cancel-card')).text()).not.toContain('Hidden Club')
    expect(w.find(q('supporter-pending-cancel')).exists()).toBe(true)
  })

  it('取り直しに失敗したら（5xx）、「状態を更新」の失敗と同じくカードのまま loadFailed を role="alert" で出す（再試行の全面エラーにしない）', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(500))
    on('GET', `${base(scope)}/follow/status`, fail(500))
    on('POST', `${base(scope)}/follow`, fail(409, 'SUPPORTER_001'))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')

    expect(requests().filter(r => r.startsWith('GET ')).length, '取り直しを試みている（初回の入口 GET を除く）')
      .toBeGreaterThanOrEqual(2)
    expect(w.find(q('scope-denied-entry-error')).exists()).toBe(false)
    expect(w.find(q('supporter-entry-card')).exists()).toBe(true)
    const message = w.find(q('supporter-entry-message'))
    expect(message.text()).toBe(t('common.supporterEntry.loadFailed'))
    expect(message.attributes('role')).toBe('alert')
    expect(w.find(q('supporter-entry-apply')).attributes('disabled'), '送信中を解除して押し直せる').toBeUndefined()
  })

  it('申請の応答待ちの間に閉鎖されたら、409 の後に取り直さず「見つかりません」のまま', async () => {
    let rejectPost!: (e: unknown) => void
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'PENDING'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, () => new Promise((_resolve, reject) => { rejectPost = reject }))
    const w = mountEntry(scope)
    await flushPromises()

    await w.find(q('supporter-entry-apply')).trigger('click')
    await flushPromises()
    mocks.gateOpen.value = false
    await nextTick()
    await flushPromises()
    const before = requests().length

    rejectPost(apiError(409, 'SUPPORTER_001'))
    await flushPromises()

    expect(requests().length, '閉鎖後は何も呼ばない').toBe(before)
    expect(w.find(q('scope-not-found')).exists()).toBe(true)
    expect(w.find(q('supporter-entry-card')).exists()).toBe(false)
  })
})

// ───────── #4 a11y ─────────

describe.each(['TEAM', 'ORGANIZATION'] as const)('#4 申請・取消の後の読み上げとフォーカス（%s）', (scope) => {
  it('申請 → 承認待ち: 「承認待ちです」が、申請前から DOM にある live region の中に出る', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, ok({}))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    const w = mountEntry(scope)
    await flushPromises()
    const regionsBefore = w.find(q('supporter-entry-card')).element.querySelectorAll(LIVE)
    const cardRegions = Array.from(regionsBefore)
    const outer = liveRegionOf(w.find(q('supporter-entry-card')).element)

    await press(w, 'supporter-entry-apply')

    const status = w.find(q('supporter-entry-status'))
    expect(status.text()).toBe(t('common.supporterEntry.statusPending'))
    const region = liveRegionOf(status.element)
    expect(region, '「承認待ちです」が role="status" か aria-live="polite" の中にある').not.toBeNull()
    expect(region === outer || cardRegions.includes(region as Element),
      'live region は申請前から DOM にある（文言と一緒に差し込まない）').toBe(true)
  })

  it('申請 → 承認待ち: フォーカスは BODY に落ちず、「承認待ちです」（supporter-entry-status）に移る', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, ok({}))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')

    expect(document.activeElement).not.toBe(document.body)
    const status = w.find(q('supporter-entry-status')).element as HTMLElement
    expect(document.activeElement).toBe(status)
    expect(status.getAttribute('tabindex')).toBe('-1')
  })

  it('入口カードで取消 → 申請前: フォーカスは BODY に落ちず、カードの見出し（h2・名前）に移る', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'PENDING'))
    on('DELETE', `${base(scope)}/follow`, noContent)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-cancel')

    expect(w.find(q('supporter-entry-apply')).exists(), '前提: 申請前に戻った').toBe(true)
    expect(document.activeElement).not.toBe(document.body)
    const heading = w.find(`${q('supporter-entry-card')} h2`).element as HTMLElement
    expect(heading.textContent?.trim()).toBe('Hidden Club')
    expect(document.activeElement).toBe(heading)
    expect(heading.getAttribute('tabindex')).toBe('-1')
  })

  it('取消カードで取消 → 見つかりません: 「見つかりません」が、取消前から DOM にある live region の中に出る', async () => {
    on('GET', `${base(scope)}/supporter-entry`, fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('DELETE', `${base(scope)}/follow`, noContent)
    const w = mountEntry(scope)
    await flushPromises()
    const regionBefore = liveRegionOf(w.find(q('supporter-pending-cancel-card')).element)
    expect(regionBefore, '取消カードを囲む live region が取消前からある').not.toBeNull()

    await press(w, 'supporter-pending-cancel')

    const notFound = w.find(q('scope-not-found'))
    expect(notFound.text()).toContain(t('common.scopeNotFound.title'))
    const region = liveRegionOf(notFound.find('h2').element)
    expect(region, '「見つかりません」が live region の中にある').not.toBeNull()
    expect(region, '取消前と同じ live region（差し替わる中身だけが変わる）').toBe(regionBefore)
    expect(region?.isConnected).toBe(true)
  })

  it('取消カードで取消 → 見つかりません: フォーカスは BODY に落ちず、「見つかりません」の見出し（h2）に移る', async () => {
    on('GET', `${base(scope)}/supporter-entry`, fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('DELETE', `${base(scope)}/follow`, noContent)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-pending-cancel')

    expect(document.activeElement).not.toBe(document.body)
    const heading = w.find(`${q('scope-not-found')} h2`).element as HTMLElement
    expect(heading.textContent?.trim()).toBe(t('common.scopeNotFound.title'))
    expect(document.activeElement).toBe(heading)
    expect(heading.getAttribute('tabindex')).toBe('-1')
  })

  it('対照: 最初の表示（操作の前）ではフォーカスを奪わない', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'PENDING'))
    mountEntry(scope)
    await flushPromises()
    await nextTick()

    expect(document.activeElement).toBe(document.body)
  })
})

// ───────── 検分（Codex）低-1〜低-3 ─────────

function deferred() {
  let resolve!: (v: unknown) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<unknown>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject, handler: (): Promise<unknown> => promise }
}

/** 部品の外にある、利用者が移ったフォーカスの先。 */
let outside: HTMLButtonElement | undefined
function focusOutside(): HTMLButtonElement {
  outside = document.createElement('button')
  outside.textContent = 'elsewhere'
  document.body.appendChild(outside)
  outside.focus()
  expect(document.activeElement).toBe(outside)
  return outside
}
afterEach(() => {
  outside?.remove()
  outside = undefined
})

describe.each(['TEAM', 'ORGANIZATION'] as const)('検分 低-1: 409 → 入口 404 → 本人 NONE の「見つかりません」でも理由を出す（%s）', (scope) => {
  it('「見つかりません」と並べて alreadyApplied を role="alert" で出す（ScopeNotFound の中ではなく ScopeDeniedEntry の notFound の分岐に）', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'NONE' }))
    on('POST', `${base(scope)}/follow`, fail(409, 'SUPPORTER_001'))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')

    const notFound = w.find(q('scope-not-found'))
    expect(notFound.exists(), '前提: 見つかりませんに移った').toBe(true)
    const message = w.find(q('supporter-entry-message'))
    expect(message.exists(), '理由の文言が消えない').toBe(true)
    expect(message.text()).toBe(t('common.supporterEntry.alreadyApplied'))
    expect(message.attributes('role')).toBe('alert')
    expect(notFound.element.contains(message.element), '共有の ScopeNotFound の中に入れない').toBe(false)
  })

  it('回帰の固定: 共有の ScopeNotFound はサポーター申請の文言を受け取らない（props・キーを持たない）', () => {
    const source = readFileSync(resolve('app/components/ScopeNotFound.vue'), 'utf-8')
    expect(source).not.toMatch(/supporterEntry|messageKey|defineProps/)
  })
})

describe.each(['TEAM', 'ORGANIZATION'] as const)('検分 低-2: APPROVED に移ったらカードの見出しへフォーカス（%s）', (scope) => {
  it('通常の申請で APPROVED（自動承認など）: フォーカスはカードの h2、approved は 1 回', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, ok({}))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    await flushPromises()

    expect(w.emitted('approved')).toHaveLength(1)
    const heading = w.find(`${q('supporter-entry-card')} h2`).element
    expect(document.activeElement).not.toBe(document.body)
    expect(document.activeElement).toBe(heading)
  })

  it('409 の後の取り直しで APPROVED（別タブで承認済み）: フォーカスはカードの h2、approved は 1 回', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'APPROVED'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    on('POST', `${base(scope)}/follow`, fail(409, 'SUPPORTER_001'))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    await flushPromises()

    expect(w.emitted('approved')).toHaveLength(1)
    expect(document.activeElement).toBe(w.find(`${q('supporter-entry-card')} h2`).element)
  })

  it('子ページのゲート配下（TEAM_ACCESS_GATE_RELOAD）で APPROVED: ゲートの取り直しは 1 回、approved は 1 回、フォーカスはカードの h2', async () => {
    const reloadGate = vi.fn(async () => {})
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, ok({}))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    const w = mountEntry(scope, { reloadGate })
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    await flushPromises()

    expect(reloadGate).toHaveBeenCalledTimes(1)
    expect(w.emitted('approved')).toHaveLength(1)
    expect(document.activeElement).toBe(w.find(`${q('supporter-entry-card')} h2`).element)
  })

  it.each([
    ['通常の申請', ok({})],
    ['409 の後の取り直し', fail(409, 'SUPPORTER_001')],
  ] as const)('verifyDetail（親の childNotFound 経由）で %s が APPROVED → 判定し直して「見つかりません」になったら、最終のフォーカスはその h2（approved は 1 回）', async (_label, post) => {
    on('GET', base(scope), fail(404), ok({ id: 1 }))
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'APPROVED'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    on('POST', `${base(scope)}/follow`, post)
    const w = mountEntry(scope, { verifyDetail: true })
    await flushPromises()
    expect(w.find(q('supporter-entry-card')).exists(), '前提: 入口カード').toBe(true)

    await press(w, 'supporter-entry-apply')
    await flushPromises()
    await nextTick()

    expect(w.emitted('approved')).toHaveLength(1)
    const notFound = w.find(q('scope-not-found'))
    expect(notFound.exists(), '前提: 詳細が見えるようになり、判定し直して見つかりませんに移った').toBe(true)
    expect(document.activeElement).not.toBe(document.body)
    expect(document.activeElement).toBe(notFound.find('h2').element)
  })
})

describe.each(['TEAM', 'ORGANIZATION'] as const)('検分 低-3: 失効した操作の完了でフォーカスを奪わない（%s）', (scope) => {
  it.each([
    ['409 SUPPORTER_001', (d: ReturnType<typeof deferred>) => d.reject(apiError(409, 'SUPPORTER_001'))],
    ['201', (d: ReturnType<typeof deferred>) => d.resolve({})],
  ] as const)('申請の応答待ちの間に閉鎖 → 見つかりません → 利用者が別の要素へ移った後に、古い %s が届いてもフォーカスを動かさない', async (_label, settle) => {
    const post = deferred()
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'PENDING'))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('POST', `${base(scope)}/follow`, post.handler)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    mocks.gateOpen.value = false
    await nextTick()
    await flushPromises()
    expect(w.find(q('scope-not-found')).exists(), '前提: 閉鎖で見つかりませんに移った').toBe(true)
    const elsewhere = focusOutside()

    settle(post)
    await flushPromises()
    await nextTick()
    await flushPromises()

    expect(document.activeElement, '利用者が移したフォーカスのまま').toBe(elsewhere)
  })

  it('回帰の固定: 申請の応答待ちの間に slug を切り替え → 利用者が別の要素へ移った後に、古い 409 が届いてもフォーカスを動かさない', async () => {
    const post = deferred()
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, post.handler)
    on('GET', `/api/v1/${scope === 'TEAM' ? 'teams' : 'organizations'}/other-scope/supporter-entry`, entryOk(scope, 'NONE', 'Other Club'))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    await w.setProps({ slug: 'other-scope' })
    await flushPromises()
    expect(w.find(q('supporter-entry-card')).text()).toContain('Other Club')
    const elsewhere = focusOutside()

    post.reject(apiError(409, 'SUPPORTER_001'))
    await flushPromises()
    await nextTick()

    expect(document.activeElement).toBe(elsewhere)
  })
})

// ───────── 検分（Codex 第2回）低-2・低-3: 操作の完了時に今のフォーカスを見て決める ─────────
//
// 殿の裁定（フォーカスの契約）: 失効していない操作が完了したら、nextTick の後に document.activeElement を見る。
// BODY・null・外れた要素（DOM から消えた・disabled）なら契約上の先へ移し、利用者がほかの有効な要素に置いていれば動かさない。
// 契約上の先: 入口カード NONE → カードの h2／PENDING → supporter-entry-status／取消カード → 取消カードの文言（tabindex="-1"）／
// 見つかりません → ScopeNotFound の h2。verifyDetail で判定し直した後も同じ規則。

const entryHeading = (w: VueWrapper) => w.find(`${q('supporter-entry-card')} h2`).element
const pendingCancelText = (w: VueWrapper) => w.find(`${q('supporter-pending-cancel-card')} p[tabindex="-1"]`).element
const notFoundHeading = (w: VueWrapper) => w.find(`${q('scope-not-found')} h2`).element

/**
 * 送信中にボタンが disabled になり、フォーカスが外れた（BODY に落ちた）状態を作る（実ブラウザの挙動を再現）。
 * happy-dom は disabled のボタンの blur() を無視し、disabled にしてもフォーカスを外さないので、
 * 一時的な要素へフォーカスを移してからその要素を取り除き、activeElement を BODY に落とす。
 */
function dropFocusWhileSubmitting(w: VueWrapper, id: string) {
  const button = w.find(q(id))
  expect(button.attributes('disabled'), `前提: 送信中の ${id} は disabled`).toBeDefined()
  const temp = document.createElement('div')
  temp.tabIndex = -1
  document.body.appendChild(temp)
  temp.focus()
  temp.remove()
  expect(document.activeElement).toBe(document.body)
}

async function settleAll() {
  await flushPromises()
  await nextTick()
  await flushPromises()
  await nextTick()
}

describe.each(['TEAM', 'ORGANIZATION'] as const)('検分2 低-2: 送信中にフォーカスが外れ、失敗した後は契約上の先へ戻す（%s）', (scope) => {
  type Case = {
    label: string
    arrange: (post: ReturnType<typeof deferred>) => void
    settle: (post: ReturnType<typeof deferred>) => void
    target: (w: VueWrapper) => Element
  }
  const cases: Case[] = [
    {
      label: '申請の 429',
      arrange: post => on('POST', `${base(scope)}/follow`, post.handler),
      settle: post => post.reject(apiError(429)),
      target: entryHeading,
    },
    {
      label: '申請の 403',
      arrange: post => on('POST', `${base(scope)}/follow`, post.handler),
      settle: post => post.reject(apiError(403, 'MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN')),
      target: entryHeading,
    },
    {
      label: '409 の後の取り直しの 500',
      arrange: (post) => {
        on('POST', `${base(scope)}/follow`, post.handler)
        on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'PENDING'))
        on('GET', `${base(scope)}/follow/status`, fail(500))
      },
      settle: post => post.reject(apiError(409, 'SUPPORTER_001')),
      target: entryHeading,
    },
    {
      label: '409 の後の取り直しの 429',
      arrange: (post) => {
        on('POST', `${base(scope)}/follow`, post.handler)
        on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(429))
      },
      settle: post => post.reject(apiError(409, 'SUPPORTER_001')),
      target: entryHeading,
    },
    {
      label: '409 の後に入口 200・本人 NONE（申請前のまま）',
      arrange: (post) => {
        on('POST', `${base(scope)}/follow`, post.handler)
        on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), entryOk(scope, 'NONE'))
        on('GET', `${base(scope)}/follow/status`, ok({ status: 'NONE' }))
      },
      settle: post => post.reject(apiError(409, 'SUPPORTER_001')),
      target: entryHeading,
    },
    {
      label: '409 の後に入口 404・本人 NONE（見つかりません）',
      arrange: (post) => {
        on('POST', `${base(scope)}/follow`, post.handler)
        on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'), fail(404))
        on('GET', `${base(scope)}/follow/status`, ok({ status: 'NONE' }))
      },
      settle: post => post.reject(apiError(409, 'SUPPORTER_001')),
      target: notFoundHeading,
    },
  ]

  it.each(cases)('$label: 失敗の後、フォーカスは BODY のままにせず契約上の先へ', async ({ arrange, settle, target }) => {
    const post = deferred()
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    arrange(post)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    dropFocusWhileSubmitting(w, 'supporter-entry-apply')

    settle(post)
    await settleAll()

    expect(document.activeElement).not.toBe(document.body)
    expect(document.activeElement).toBe(target(w))
    expect((document.activeElement as Element).isConnected).toBe(true)
  })

  it('入口カードの取消の失敗（500）: 承認待ちのまま、フォーカスは「承認待ちです」へ', async () => {
    const del = deferred()
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'PENDING'))
    on('DELETE', `${base(scope)}/follow`, del.handler)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-cancel')
    dropFocusWhileSubmitting(w, 'supporter-entry-cancel')
    del.reject(apiError(500))
    await settleAll()

    expect(w.find(q('supporter-entry-cancel')).exists(), '前提: 取消ボタンは残る').toBe(true)
    expect(document.activeElement).toBe(w.find(q('supporter-entry-status')).element)
  })

  it('取消カードの取消の失敗（429）: 取消カードのまま、フォーカスは取消カードの文言へ', async () => {
    const del = deferred()
    on('GET', `${base(scope)}/supporter-entry`, fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('DELETE', `${base(scope)}/follow`, del.handler)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-pending-cancel')
    dropFocusWhileSubmitting(w, 'supporter-pending-cancel')
    del.reject(apiError(429))
    await settleAll()

    expect(w.find(q('supporter-pending-cancel')).exists(), '前提: 取消ボタンは残る').toBe(true)
    expect(document.activeElement).toBe(pendingCancelText(w))
  })

  it('回帰の固定: 失敗の後にボタンへフォーカスが残っている（外れていない）なら動かさない', async () => {
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, fail(429))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    await settleAll()

    expect(document.activeElement).toBe(w.find(q('supporter-entry-apply')).element)
  })
})

describe.each(['TEAM', 'ORGANIZATION'] as const)('検分2 低-3: 有効な操作の応答待ちに利用者が移したフォーカスを奪わない（%s）', (scope) => {
  it('申請の成功（PENDING）: 申請ボタンが消えても、利用者が移した先のまま', async () => {
    const post = deferred()
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, post.handler)
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    const elsewhere = focusOutside()
    post.resolve({})
    await settleAll()

    expect(w.find(q('supporter-entry-status')).exists(), '前提: 承認待ちに移った').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })

  it('入口カードの取消の成功（NONE）: 取消ボタンが消えても、利用者が移した先のまま', async () => {
    const del = deferred()
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'PENDING'))
    on('DELETE', `${base(scope)}/follow`, del.handler)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-entry-cancel')
    const elsewhere = focusOutside()
    del.resolve(undefined)
    await settleAll()

    expect(w.find(q('supporter-entry-apply')).exists(), '前提: 申請前に戻った').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })

  it('取消カードの取消の成功（見つかりません）: 利用者が移した先のまま', async () => {
    const del = deferred()
    on('GET', `${base(scope)}/supporter-entry`, fail(404))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'PENDING' }))
    on('DELETE', `${base(scope)}/follow`, del.handler)
    const w = mountEntry(scope)
    await flushPromises()

    await press(w, 'supporter-pending-cancel')
    const elsewhere = focusOutside()
    del.resolve(undefined)
    await settleAll()

    expect(w.find(q('scope-not-found')).exists(), '前提: 見つかりませんに移った').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })

  it('verifyDetail: 申請の応答待ちに利用者が移した後、APPROVED → 判定し直して見つかりませんになっても、利用者が移した先のまま', async () => {
    const post = deferred()
    on('GET', base(scope), fail(404), ok({ id: 1 }))
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, post.handler)
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    const w = mountEntry(scope, { verifyDetail: true })
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    const elsewhere = focusOutside()
    post.resolve({})
    await settleAll()

    expect(w.emitted('approved')).toHaveLength(1)
    expect(w.find(q('scope-not-found')).exists(), '前提: 判定し直して見つかりませんに移った').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })

  it('verifyDetail: 判定し直しの詳細 GET の保留中に利用者が移したら、その後に見つかりませんになっても動かさない', async () => {
    const detail = deferred()
    on('GET', base(scope), fail(404), detail.handler)
    on('GET', `${base(scope)}/supporter-entry`, entryOk(scope, 'NONE'))
    on('POST', `${base(scope)}/follow`, ok({}))
    on('GET', `${base(scope)}/follow/status`, ok({ status: 'APPROVED' }))
    const w = mountEntry(scope, { verifyDetail: true })
    await flushPromises()

    await press(w, 'supporter-entry-apply')
    await settleAll()
    const elsewhere = focusOutside()
    detail.resolve({ data: { id: 1 } })
    await settleAll()

    expect(w.find(q('scope-not-found')).exists(), '前提: 判定し直して見つかりませんに移った').toBe(true)
    expect(document.activeElement).toBe(elsewhere)
  })
})
