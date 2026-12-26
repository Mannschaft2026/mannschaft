// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import type { Slot, VNode } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import { createPinia } from 'pinia'
import dayjs from 'dayjs'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import Dashboard from '~/pages/organizations/[slug]/residence-status/dashboard.vue'
import { useAnnualReviewApi } from '~/composables/useAnnualReviewApi'
import { isScopeNotFound } from '~/utils/loadError'
import ja from '~/locales/ja/residence_status.json'
import en from '~/locales/en/residence_status.json'
import zh from '~/locales/zh/residence_status.json'
import ko from '~/locales/ko/residence_status.json'
import es from '~/locales/es/residence_status.json'
import de from '~/locales/de/residence_status.json'
import commonJa from '~/locales/ja/common.json'
import commonEn from '~/locales/en/common.json'
import commonZh from '~/locales/zh/common.json'
import commonKo from '~/locales/ko/common.json'
import commonEs from '~/locales/es/common.json'
import commonDe from '~/locales/de/common.json'

dayjs.extend(utc)
dayjs.extend(timezone)

/**
 * 年次更新（作成・一覧・締切・自分の回答）の API 契約テスト。
 * useAnnualReviewApi はモックせず通信層（useApi）だけを差し替え、URL・メソッド・本文・応答の項目名を
 * docs/openapi.json と突き合わせる。
 */
const http = vi.hoisted(() => vi.fn())
const notify = vi.hoisted(() => ({ error: vi.fn(), success: vi.fn(), warn: vi.fn(), info: vi.fn() }))
const scope = vi.hoisted(() => ({ markIfDenied: vi.fn(), denied: false }))
const auth = vi.hoisted(() => ({ timezone: 'Asia/Tokyo' }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: scope.markIfDenied }))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 1, timezone: auth.timezone } }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' }, query: {} }))
mockNuxtImport('useApi', () => () => http)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn(), captureQuiet: vi.fn() }))

// ---- openapi.json との突き合わせ ----
interface Schema {
  $ref?: string
  type?: string
  format?: string
  required?: string[]
  properties?: Record<string, Schema>
}
interface Operation { requestBody?: { content: Record<string, { schema: Schema }> } }
const openapi = JSON.parse(readFileSync(resolve(process.cwd(), '../docs/openapi.json'), 'utf8')) as {
  paths: Record<string, Record<string, Operation>>
  components: { schemas: Record<string, Schema> }
}
const schema = (name: string) => openapi.components.schemas[name]!

function operationFor(method: string, url: string): Operation | undefined {
  const path = Object.keys(openapi.paths)
    // 固定パス（/my 等）を {id} より先に照合する
    .sort((a, b) => a.split('{').length - b.split('{').length)
    .find(template => new RegExp(`^${template.replace(/\{[^}]+\}/g, '[^/]+')}$`).test(url)
      && openapi.paths[template]![method.toLowerCase()])
  return path ? openapi.paths[path]![method.toLowerCase()] : undefined
}

/** 必須項目が全てあり、スキーマに無い項目が無く、型が合うこと。 */
function expectMatchesSchema(value: Record<string, unknown>, name: string) {
  const { properties = {}, required = [] } = schema(name)
  expect(Object.keys(value).filter(k => !(k in properties)), `${name} に無い項目`).toEqual([])
  expect(required.filter(k => value[k] === undefined || value[k] === null), `${name} の必須項目の欠落`).toEqual([])
  for (const [key, v] of Object.entries(value)) {
    if (v === null || v === undefined) continue
    const p = properties[key]!
    if (p.type === 'integer') expect(Number.isInteger(v), `${key} は整数`).toBe(true)
    if (p.type === 'string') expect(typeof v, `${key} は文字列`).toBe('string')
    if (p.format === 'date-time') expect(v, `${key} は日時`).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(Z|[+-]\d{2}:\d{2})$/)
  }
}

// ---- 応答の雛形 ----
const BASE = '/api/v1/organizations/org-1/residence-status/annual-reviews'
const OPEN_ID = '018f0000-0000-7000-8000-000000000001'
const CLOSED_ID = '018f0000-0000-7000-8000-000000000002'
const openReview = {
  id: OPEN_ID, organizationId: 1, reviewYear: 2026, startedAt: '2026-06-01T09:00:00+09:00',
  deadlineAt: '2026-12-31T23:59:59+09:00', targetCount: 100, responseCount: 45, createdBy: 1, createdAt: '2026-06-01T09:00:00+09:00',
}
const closedReview = {
  ...openReview, id: CLOSED_ID, reviewYear: 2025, deadlineAt: '2025-11-30T23:59:59+09:00',
  closedAt: '2025-12-01T00:00:00+09:00', responseCount: 80,
}

interface Call { method: string, url: string, body?: Record<string, unknown> }
const calls: Call[] = []
type Responder = () => unknown
let listResponder: Responder
let createResponder: Responder
let closeResponder: Responder
let dashboardResponder: Responder

function fail(statusCode: number, code: string, message: string) {
  return () => { throw Object.assign(new Error(message), { statusCode, data: { error: { code, message } } }) }
}
const networkDown: Responder = () => { throw new TypeError('Failed to fetch') }

beforeEach(() => {
  vi.resetAllMocks()
  calls.length = 0
  listResponder = () => ({ data: [openReview, closedReview] })
  createResponder = () => ({ data: openReview })
  closeResponder = () => ({ data: closedReview })
  dashboardResponder = () => ({ data: null })
  auth.timezone = 'Asia/Tokyo'
  scope.denied = false
  // 本物と同じ判定で「見つかりません」に寄ったかを記録する
  scope.markIfDenied.mockImplementation((error: unknown) => {
    if (!isScopeNotFound(error)) return false
    scope.denied = true
    return true
  })
  http.mockImplementation(async (url: string, options?: { method?: string, body?: Record<string, unknown> }) => {
    const method = options?.method ?? 'GET'
    calls.push({ method, url, body: options?.body })
    if (url === BASE && method === 'GET') return listResponder()
    if (url === BASE && method === 'POST') return createResponder()
    if (url.endsWith('/close')) return closeResponder()
    if (url.endsWith('/dashboard')) return dashboardResponder()
    return { data: null }
  })
})

// ---- 描画 ----
const messages = {
  ja: { ...commonJa, ...ja }, en: { ...commonEn, ...en }, zh: { ...commonZh, ...zh },
  ko: { ...commonKo, ...ko }, es: { ...commonEs, ...es }, de: { ...commonDe, ...de },
}
type Locale = keyof typeof messages
const locales = Object.keys(messages) as Locale[]
const raw = (locale: Locale) => JSON.parse(
  readFileSync(resolve(process.cwd(), `app/locales/${locale}/residence_status.json`), 'utf8'),
).residence_status as { annual_review: Record<string, string>, common: Record<string, string>, dashboard: Record<string, string> }
const rawCommon = (locale: Locale) => JSON.parse(
  readFileSync(resolve(process.cwd(), `app/locales/${locale}/common.json`), 'utf8'),
) as { button: { create: string }, dialog: { error: string } }
const text = raw('ja')
const common = rawCommon('ja')

const passthrough = defineComponent({
  setup: (_, { slots }) => () => h('div', slots.default?.()),
})
const Button = defineComponent({
  inheritAttrs: false,
  props: { label: { type: String, default: '' }, disabled: { type: Boolean, default: false } },
  emits: ['click'],
  setup: (props, { emit }) => () => h('button', { disabled: props.disabled, onClick: () => emit('click') }, props.label),
})
const InputText = defineComponent({
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', {
    value: props.modelValue,
    onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value),
  }),
})
const Dialog = defineComponent({
  inheritAttrs: false,
  props: { visible: { type: Boolean, default: false } },
  setup: (props, { slots }) => () => props.visible ? h('div', { role: 'dialog' }, [slots.default?.(), slots.footer?.()]) : null,
})
const Tag = defineComponent({
  props: { value: { type: String, default: '' } },
  setup: props => () => h('span', { 'data-tag': '' }, props.value),
})
const DataTable = defineComponent({
  inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => {
    const rows = attrs.value as Array<Record<string, unknown>>
    const columns = (slots.default?.() ?? []).filter(v => v.props?.header) as VNode[]
    return h('table', [
      h('tr', columns.map(c => h('th', String(c.props!.header)))),
      ...rows.map(data => h('tr', { 'data-row': String(data.id) }, columns.map((c) => {
        const body = (c.children as { body?: Slot } | null)?.body
        return h('td', body ? body({ data }) : String(data[c.props!.field as string] ?? ''))
      }))),
      rows.length ? null : h('tr', [h('td', slots.empty?.())]),
    ])
  },
})
const DashboardErrorState = defineComponent({
  props: { testid: { type: String, default: 'load-error-state' } },
  emits: ['retry'],
  setup: (props, { emit }) => () => h('div', { 'data-testid': props.testid }, [h('button', { 'data-testid': 'retry', onClick: () => emit('retry') })]),
})

async function render(locale: Locale = 'ja') {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages })
  const wrapper = mount(Dashboard, { global: {
    plugins: [i18n, createPinia()],
    stubs: { Button, InputText, Dialog, Tag, DataTable, DashboardErrorState, TabView: passthrough, TabPanel: passthrough, Textarea: passthrough, LoadingBounce: passthrough },
  } })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof render>>

const button = (wrapper: Wrapper, label: string) => wrapper.findAll('button').find(b => b.text() === label)!
const dialog = (wrapper: Wrapper) => wrapper.find('[role="dialog"]')
const yearInput = (wrapper: Wrapper) => dialog(wrapper).find<HTMLInputElement>('input[type="number"]')
const dateInput = (wrapper: Wrapper) => dialog(wrapper).find<HTMLInputElement>('input[type="date"]')
const submitButton = (wrapper: Wrapper) => dialog(wrapper).findAll('button').find(b => b.text() === common.button.create)!
const row = (wrapper: Wrapper, id: string) => wrapper.find(`[data-row="${id}"]`)
const closeButton = (wrapper: Wrapper, id: string) => row(wrapper, id).find<HTMLButtonElement>('button')

async function openDialog(wrapper: Wrapper, year = '2027', date = '2099-06-30') {
  await button(wrapper, text.annual_review.create!).trigger('click')
  await yearInput(wrapper).setValue(year)
  await dateInput(wrapper).setValue(date)
}
async function submit(wrapper: Wrapper) {
  await submitButton(wrapper).trigger('click')
  await flushPromises()
}
const postCalls = () => calls.filter(c => c.method === 'POST')

const REVIEWS_ERROR = '[data-testid="annual-review-load-error"]'
const DASHBOARD_ERROR = '[data-testid="residence-dashboard-load-error"]'
const forbidden = fail(403, 'COMMON_002', '権限がありません')
const notFoundError = fail(404, 'COMMON_004', '見つかりません')
const serverError = fail(500, 'COMMON_999', 'サーバーエラー')

describe('雛形と openapi.json', () => {
  it('応答の雛形は AnnualReviewDto の項目だけを持つ', () => {
    expectMatchesSchema(openReview, 'AnnualReviewDto')
    expectMatchesSchema(closedReview, 'AnnualReviewDto')
  })
})

describe('年次更新の作成', () => {
  it('本文は CreateAnnualReviewRequest に一致し、締切は選んだ日の 23:59:59（ユーザーTZ）', async () => {
    const wrapper = await render()
    await openDialog(wrapper)
    await submit(wrapper)

    const [call] = postCalls()
    expect(call!.url).toBe(BASE)
    expect(operationFor('POST', call!.url)).toBeDefined()
    expectMatchesSchema(call!.body!, 'CreateAnnualReviewRequest')
    expect(call!.body).toEqual({ reviewYear: 2027, deadlineAt: '2099-06-30T23:59:59+09:00' })
    expect(dialog(wrapper).exists()).toBe(false)
    expect(calls.filter(c => c.url === BASE && c.method === 'GET')).toHaveLength(2)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('タイトル欄は無く、締切日は今日より前を選べない', async () => {
    const wrapper = await render()
    await button(wrapper, text.annual_review.create!).trigger('click')
    expect(dialog(wrapper).findAll('input')).toHaveLength(2)
    expect(dateInput(wrapper).attributes('min')).toBe(dayjs().tz('Asia/Tokyo').format('YYYY-MM-DD'))
  })

  it.each([
    ['年度が空', '', '2099-06-30', true],
    ['年度が3桁', '202', '2099-06-30', true],
    ['年度が5桁', '20270', '2099-06-30', true],
    ['年度が小数', '2027.5', '2099-06-30', true],
    ['締切日が空', '2027', '', true],
    ['両方そろう', '2027', '2099-06-30', false],
  ])('%s のとき作成ボタンの無効は %s / %s → %s', async (_, year, date, disabled) => {
    const wrapper = await render()
    await openDialog(wrapper, year, date)
    expect(submitButton(wrapper).element.hasAttribute('disabled')).toBe(disabled)
  })

  it.each([
    ['400', fail(400, 'COMMON_001', '締切日時は未来にしてください'), '締切日時は未来にしてください'],
    ['409', fail(409, 'RESIDENCE_STATUS_003', 'この年度の年次更新は既にあります'), 'この年度の年次更新は既にあります'],
  ])('%s では理由を通知し、ダイアログと入力を保つ', async (_, responder, message) => {
    createResponder = responder
    const wrapper = await render()
    await openDialog(wrapper)
    await submit(wrapper)

    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(notify.error).toHaveBeenCalledWith(common.dialog.error, message)
    expect(yearInput(wrapper).element.value).toBe('2027')
    expect(dateInput(wrapper).element.value).toBe('2099-06-30')
  })

  it.each(locales)('通信断では作成失敗の文言を通知する（%s）', async (locale) => {
    createResponder = networkDown
    const wrapper = await render(locale)
    await button(wrapper, raw(locale).annual_review.create!).trigger('click')
    await yearInput(wrapper).setValue('2027')
    await dateInput(wrapper).setValue('2099-06-30')
    await dialog(wrapper).findAll('button').find(b => b.text() === rawCommon(locale).button.create)!.trigger('click')
    await flushPromises()

    const message = raw(locale).annual_review.create_failed
    expect(message).toBeTruthy()
    expect(notify.error).toHaveBeenCalledWith(rawCommon(locale).dialog.error, message)
    expect(dialog(wrapper).exists()).toBe(true)
  })
})

describe('年次更新の二重送信', () => {
  it('作成ボタンを続けて押しても POST は1回', async () => {
    const wrapper = await render()
    await openDialog(wrapper)
    const target = submitButton(wrapper)
    // await せずに続けて押す（再描画で loading/disabled が反映される前の連打）
    await Promise.all([target.trigger('click'), target.trigger('click'), target.trigger('click')])
    await flushPromises()

    expect(postCalls()).toHaveLength(1)
  })

  it('締め切りボタンを続けて押しても POST は1回', async () => {
    const wrapper = await render()
    const target = closeButton(wrapper, OPEN_ID)
    await Promise.all([target.trigger('click'), target.trigger('click'), target.trigger('click')])
    await flushPromises()

    expect(postCalls()).toHaveLength(1)
  })
})

describe('年次更新の操作後のダッシュボード集計', () => {
  const dashboardData = (openAnnualReviewCount: number) => () => ({ data: {
    organizationId: 1, totalResidents: 10, highRiskCount: 0, midRiskCount: 0, lowRiskCount: 0,
    unresponsiveCount: 0, openAnnualReviewCount, generatedAt: '2026-12-01T00:00:00+09:00',
  } })
  const openCount = (wrapper: Wrapper) => wrapper.findAll('div')
    .find(d => d.text() === text.dashboard.open_annual_reviews)!.element.nextElementSibling!.textContent!.trim()
  const operations: Array<[string, (wrapper: Wrapper) => Promise<void>, string]> = [
    ['作成', async (wrapper) => { await openDialog(wrapper); await submit(wrapper) }, text.annual_review.create_failed!],
    ['締切', async (wrapper) => { await closeButton(wrapper, OPEN_ID).trigger('click'); await flushPromises() }, text.annual_review.close_failed!],
  ]

  it.each(operations)('%sに成功したら集計も取り直す', async (_, operate) => {
    dashboardResponder = dashboardData(1)
    const wrapper = await render()
    expect(openCount(wrapper)).toBe('1')

    dashboardResponder = dashboardData(7)
    await operate(wrapper)
    expect(openCount(wrapper)).toBe('7')
  })

  it.each(operations)('%sに成功して集計の再取得に失敗しても、操作の失敗とは通知しない', async (_, operate, failureMessage) => {
    const wrapper = await render()
    dashboardResponder = networkDown
    await operate(wrapper)

    expect(calls.filter(c => c.url.endsWith('/dashboard'))).toHaveLength(2)
    expect(notify.error).not.toHaveBeenCalledWith(common.dialog.error, failureMessage)
  })
})

describe('年次更新の入力の検証', () => {
  const today = () => dayjs().tz('Asia/Tokyo').format('YYYY-MM-DD')
  const yesterday = () => dayjs().tz('Asia/Tokyo').subtract(1, 'day').format('YYYY-MM-DD')

  /** 欄が aria-invalid になり、aria-describedby の先に理由が出ていること（message が null ならどちらも無い） */
  function expectReason(wrapper: Wrapper, input: ReturnType<typeof yearInput>, message: string | null) {
    const describedBy = input.attributes('aria-describedby')
    if (message === null) {
      expect(input.attributes('aria-invalid')).not.toBe('true')
      expect(describedBy).toBeUndefined()
      return
    }
    expect(input.attributes('aria-invalid')).toBe('true')
    expect(describedBy).toBeTruthy()
    expect(dialog(wrapper).find(`[id="${describedBy}"]`).text()).toBe(message)
  }

  it.each([
    ['1999', false],
    ['2000', true],
    ['2200', true],
    ['2201', false],
    ['9999', false],
  ])('年度 %s の有効性は %s', async (year, valid) => {
    const wrapper = await render()
    await openDialog(wrapper, year)
    expect(submitButton(wrapper).element.hasAttribute('disabled')).toBe(!valid)
    expectReason(wrapper, yearInput(wrapper), valid ? null : text.annual_review.target_year_invalid ?? '(文言なし)')
  })

  it('年度の入力欄に範囲を持たせる', async () => {
    const wrapper = await render()
    await openDialog(wrapper)
    expect(yearInput(wrapper).attributes()).toMatchObject({ min: '2000', max: '2200' })
  })

  it.each([
    ['昨日', yesterday, false],
    ['今日', today, true],
  ])('締切日が%sのときの有効性は %s', async (_, date, valid) => {
    const wrapper = await render()
    await openDialog(wrapper, '2027', date())
    expect(submitButton(wrapper).element.hasAttribute('disabled')).toBe(!valid)
    expectReason(wrapper, dateInput(wrapper), valid ? null : text.annual_review.deadline_invalid ?? '(文言なし)')
  })

  it.each(['61222-02-02', '2027-02-30'])('締切日 %s は無効', async (value) => {
    const wrapper = await render()
    await openDialog(wrapper)
    // happy-dom の date 入力はこの値を捨てるため、入力欄の更新イベントとして渡す（実ブラウザは5桁以上の年を受け付ける）
    wrapper.findAllComponents(InputText).find(c => c.attributes('type') === 'date')!.vm.$emit('update:modelValue', value)
    await flushPromises()

    expect(submitButton(wrapper).element.hasAttribute('disabled')).toBe(true)
    expectReason(wrapper, dateInput(wrapper), text.annual_review.deadline_invalid ?? '(文言なし)')
  })

  it('空欄には理由を出さない', async () => {
    const wrapper = await render()
    await openDialog(wrapper, '', '')
    expectReason(wrapper, yearInput(wrapper), null)
    expectReason(wrapper, dateInput(wrapper), null)
  })

  it('開いたまま日付をまたいで締切日が過去になったら、送らずに理由を出す', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    try {
      vi.setSystemTime(new Date('2026-12-23T23:59:00+09:00'))
      const wrapper = await render()
      await openDialog(wrapper, '2027', '2026-12-23')
      vi.setSystemTime(new Date('2026-12-24T00:01:00+09:00'))
      await submit(wrapper)

      expect(postCalls()).toHaveLength(0)
      expectReason(wrapper, dateInput(wrapper), text.annual_review.deadline_invalid ?? '(文言なし)')
    }
    finally {
      vi.useRealTimers()
    }
  })

  it.each(locales)('理由の文言を出す（%s）', async (locale) => {
    const wrapper = await render(locale)
    await button(wrapper, raw(locale).annual_review.create!).trigger('click')
    await yearInput(wrapper).setValue('1999')
    await dateInput(wrapper).setValue(yesterday())

    const { target_year_invalid: yearMessage, deadline_invalid: dateMessage } = raw(locale).annual_review
    expect(yearMessage).toBeTruthy()
    expect(dateMessage).toBeTruthy()
    expectReason(wrapper, yearInput(wrapper), yearMessage!)
    expectReason(wrapper, dateInput(wrapper), dateMessage!)
    if (locale !== 'ja') expect(`${yearMessage}${dateMessage}`).not.toMatch(/[ぁ-んァ-ヶ]/)
  })
})

describe('年次更新の一覧と締切', () => {
  it('年度・締切日・回答数・状態を出す', async () => {
    const wrapper = await render()
    const open = row(wrapper, OPEN_ID)
    expect(open.text()).toContain('2026')
    expect(open.text()).toContain('2026/12/31')
    expect(open.text()).toContain('45')
    expect(open.find('[data-tag]').text()).toBe(text.annual_review.status_open)
    const closed = row(wrapper, CLOSED_ID)
    expect(closed.text()).toContain('2025/11/30')
    expect(closed.text()).toContain('2025/12/01')
    expect(closed.find('[data-tag]').text()).toBe(text.annual_review.status_closed)
    expect(wrapper.findAll('th').map(th => th.text())).not.toContain('タイトル')
  })

  it('closedAt が null でも受付中', async () => {
    listResponder = () => ({ data: [{ ...openReview, closedAt: null }] })
    const wrapper = await render()
    expect(row(wrapper, OPEN_ID).find('[data-tag]').text()).toBe(text.annual_review.status_open)
    expect(closeButton(wrapper, OPEN_ID).element.disabled).toBe(false)
  })

  it('受付中だけ締め切れて、close を呼ぶ', async () => {
    const wrapper = await render()
    expect(closeButton(wrapper, CLOSED_ID).element.disabled).toBe(true)
    expect(closeButton(wrapper, OPEN_ID).element.disabled).toBe(false)
    await closeButton(wrapper, OPEN_ID).trigger('click')
    await flushPromises()

    const [call] = postCalls()
    expect(call!.url).toBe(`${BASE}/${OPEN_ID}/close`)
    expect(operationFor('POST', call!.url)).toBeDefined()
    expect(notify.error).not.toHaveBeenCalled()
  })

  it.each([
    ['業務エラー', fail(409, 'RESIDENCE_STATUS_002', '既にクローズされています'), '既にクローズされています'],
    ['通信断', networkDown, undefined],
  ])('締切の失敗（%s）を通知する', async (_, responder, message) => {
    closeResponder = responder
    const wrapper = await render()
    await closeButton(wrapper, OPEN_ID).trigger('click')
    await flushPromises()

    const expected = message ?? text.annual_review.close_failed
    expect(expected).toBeTruthy()
    expect(notify.error).toHaveBeenCalledWith(common.dialog.error, expected)
    expect(closeButton(wrapper, OPEN_ID).element.disabled).toBe(false)
  })

  it('締切に成功して一覧の再取得に失敗しても、締切失敗とは通知しない', async () => {
    const wrapper = await render()
    listResponder = networkDown
    await closeButton(wrapper, OPEN_ID).trigger('click')
    await flushPromises()

    expect(notify.error).not.toHaveBeenCalledWith(common.dialog.error, text.annual_review.close_failed)
    expect(wrapper.find(REVIEWS_ERROR).exists()).toBe(true)
  })

  it.each([
    ['500', serverError],
    ['通信断', networkDown],
  ])('一覧の取得失敗（%s）は空表示にせず、再試行で取り直す', async (_, responder) => {
    listResponder = responder
    const wrapper = await render()
    expect(wrapper.find(REVIEWS_ERROR).exists()).toBe(true)
    expect(wrapper.find('table').text()).not.toContain(text.annual_review.status)

    listResponder = () => ({ data: [openReview] })
    await wrapper.find('[data-testid="retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find(REVIEWS_ERROR).exists()).toBe(false)
    expect(row(wrapper, OPEN_ID).exists()).toBe(true)
  })

  it('0件は「データがありません」', async () => {
    listResponder = () => ({ data: [] })
    const wrapper = await render()
    expect(wrapper.find(REVIEWS_ERROR).exists()).toBe(false)
    expect(wrapper.findAll('table')[0]!.text()).toContain(text.common.no_data)
  })
})

describe('初回読込の 403/404（FE 規約: 「見つかりません」に寄せる）', () => {
  it.each([
    ['両方 403', forbidden, forbidden],
    ['両方 404', notFoundError, notFoundError],
    ['403 と 404', forbidden, notFoundError],
  ])('%s は「見つかりません」に寄せ、通知もエラー表示も出さない', async (_, dashboard, list) => {
    dashboardResponder = dashboard
    listResponder = list
    const wrapper = await render()

    expect(scope.denied).toBe(true)
    expect(wrapper.find(DASHBOARD_ERROR).exists()).toBe(false)
    expect(wrapper.find(REVIEWS_ERROR).exists()).toBe(false)
    expect(wrapper.findAll('div').filter(d => d.text() === text.common.no_data)).toHaveLength(0)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it.each([
    ['集計だけ 403', forbidden, null, true, false],
    ['集計だけ 404', notFoundError, null, true, false],
    ['一覧だけ 403', null, forbidden, false, true],
    ['一覧だけ 404', null, notFoundError, false, true],
    ['集計 403・一覧 500', forbidden, serverError, true, true],
    ['集計 通信断・一覧 404', networkDown, notFoundError, true, true],
    ['両方 500', serverError, serverError, true, true],
    ['両方 通信断', networkDown, networkDown, true, true],
  ])('%s では寄せず、失敗した側だけエラー表示を出す', async (_, dashboard, list, dashboardFailed, listFailed) => {
    if (dashboard) dashboardResponder = dashboard
    if (list) listResponder = list
    const wrapper = await render()

    expect(scope.denied).toBe(false)
    expect(wrapper.find(DASHBOARD_ERROR).exists()).toBe(dashboardFailed)
    expect(wrapper.find(REVIEWS_ERROR).exists()).toBe(listFailed)
  })

  it('片方が 403 でも、もう片方の応答が出るまではエラー表示を出さない', async () => {
    dashboardResponder = forbidden
    listResponder = () => new Promise(() => {})
    const wrapper = await render()

    expect(wrapper.find(DASHBOARD_ERROR).exists()).toBe(false)
  })

  it('集計の取得失敗は「データがありません」にせず、再試行で取り直す', async () => {
    dashboardResponder = serverError
    const wrapper = await render()
    const state = wrapper.find(DASHBOARD_ERROR)
    expect(state.exists()).toBe(true)

    dashboardResponder = () => ({ data: null })
    await state.find('[data-testid="retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find(DASHBOARD_ERROR).exists()).toBe(false)
    expect(calls.filter(c => c.url.endsWith('/dashboard'))).toHaveLength(2)
  })

  it('作成の 403 は寄せずに通知する', async () => {
    createResponder = forbidden
    const wrapper = await render()
    await openDialog(wrapper)
    await submit(wrapper)

    expect(scope.denied).toBe(false)
    expect(notify.error).toHaveBeenCalledWith(common.dialog.error, '権限がありません')
  })

  it('締め切りの 403 は寄せずに通知する', async () => {
    closeResponder = forbidden
    const wrapper = await render()
    await closeButton(wrapper, OPEN_ID).trigger('click')
    await flushPromises()

    expect(scope.denied).toBe(false)
    expect(notify.error).toHaveBeenCalledWith(common.dialog.error, '権限がありません')
  })
})

describe('JST 以外の利用者の締切', () => {
  it('「今日」は利用者のタイムゾーンで判定し、締切もそのオフセットで送る', async () => {
    auth.timezone = 'America/Los_Angeles'
    vi.useFakeTimers({ toFake: ['Date'] })
    try {
      // ロサンゼルスは 12/23 23:00、日本は 12/24 16:00
      vi.setSystemTime(new Date('2026-12-23T23:00:00-08:00'))
      const wrapper = await render()
      await openDialog(wrapper, '2027', '2026-12-23')
      expect(dateInput(wrapper).attributes('min')).toBe('2026-12-23')
      await submit(wrapper)

      expect(postCalls()[0]?.body).toEqual({ reviewYear: 2027, deadlineAt: '2026-12-23T23:59:59-08:00' })
    }
    finally {
      vi.useRealTimers()
    }
  })
})

describe('一覧系の取得 API', () => {
  it.each([
    ['listMyReviews', (api: ReturnType<typeof useAnnualReviewApi>) => api.listMyReviews('org-1'), `${BASE}/my`],
    ['listResponses', (api: ReturnType<typeof useAnnualReviewApi>) => api.listResponses('org-1', OPEN_ID), `${BASE}/${OPEN_ID}/responses`],
  ])('%s は openapi.json の URL を GET する', async (_, invoke, url) => {
    await invoke(useAnnualReviewApi())

    const [call] = calls
    expect(call!.method).toBe('GET')
    expect(call!.url).toBe(url)
    expect(operationFor(call!.method, call!.url)).toBeDefined()
  })
})

describe('自分の回答の送信', () => {
  it('PUT …/responses/me に SubmitAnnualResponseRequest を送る', async () => {
    const { submitMyResponse } = useAnnualReviewApi()
    await submitMyResponse('org-1', OPEN_ID, { dwellingUnitId: 201, residentRegistryId: 1001, residenceState: 'OWNER_RESIDING' })

    const [call] = calls
    expect(call!.method).toBe('PUT')
    expect(call!.url).toBe(`${BASE}/${OPEN_ID}/responses/me`)
    expect(operationFor(call!.method, call!.url)).toBeDefined()
    expectMatchesSchema(call!.body!, 'SubmitAnnualResponseRequest')
  })
})
