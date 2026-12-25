// @vitest-environment nuxt
// F10.9 アリシゼーション ALIC-4: スマホ幅（390/360）で、サポート閲覧の一覧の操作ボタン（詳細・撤回）と見出しが
// 1字ずつ折れて縦書き状になり、表を横に送らないと読めなかった。
// 狭い幅では日時の列を対象者の欄へ畳んで表の列を減らし、ボタンと見出しは折り返さない。
// ボタンの文字は main.css の `.p-button .p-button-label { white-space: normal }` が折り返すため、
// ボタンの外側に whitespace-nowrap を付けても効かない。既存の作法 `[&_.p-button-label]:!whitespace-nowrap` で文字の側に付ける。
// 目安箱の行に戦役Z-B で足した「閲覧許可を依頼」ボタンも、文字を折り返さない。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import { useNuxtApp } from '#app'
import SupportAccessAdminPage from './support-access.vue'
import feedbacksSource from './feedbacks.vue?raw'

const external = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)

const LABEL_NOWRAP = '[&_.p-button-label]:!whitespace-nowrap'
const FUTURE = new Date(Date.now() + 60 * 60 * 1000).toISOString()

function grant(overrides: Record<string, unknown> = {}) {
  return {
    id: '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b',
    role: 'OPERATOR',
    operatorDisplayName: '運営太郎',
    targetUserId: 42,
    targetDisplayName: '山田 花子',
    status: 'PENDING',
    requestReason: '不具合の調査のため画面を確認します',
    referenceType: null,
    referenceId: null,
    requestedAt: new Date().toISOString(),
    requestExpiresAt: FUTURE,
    decidedAt: null,
    expiresAt: null,
    revokedAt: null,
    endedReason: null,
    guardianApprovalRequired: false,
    ...overrides,
  }
}

const wrappers: VueWrapper[] = []
let originalLocale = 'ja'
let rows: ReturnType<typeof grant>[] = []

beforeEach(async () => {
  const i18n = useNuxtApp().$i18n
  originalLocale = i18n.locale.value
  await i18n.setLocale('ja')
  rows = []
  external.api.mockReset()
  external.api.mockImplementation(async () => ({ data: rows, meta: { nextCursor: null, hasNext: false, limit: 20 } }))
})
afterEach(async () => {
  wrappers.splice(0).forEach(w => w.unmount())
  await useNuxtApp().$i18n.setLocale(originalLocale as 'ja' | 'en' | 'zh' | 'ko' | 'es' | 'de')
})

async function mountPage() {
  const wrapper = await mountSuspended(SupportAccessAdminPage)
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

function classesOf(el: Element): string[] {
  return Array.from(el.classList)
}

describe('ALIC-4 運営のサポート閲覧一覧はスマホ幅でも読める', () => {
  it('ALIC-4 行の操作ボタン（詳細・撤回）は文字を折り返さない', async () => {
    rows = [grant()]
    const wrapper = await mountPage()
    const table = wrapper.get('[data-testid="support-access-table"]')
    const buttons = table.findAll('tbody button')
    expect(buttons.length).toBeGreaterThanOrEqual(2)
    for (const button of buttons) {
      expect(classesOf(button.element), button.text()).toContain(LABEL_NOWRAP)
    }
  })

  it('ALIC-4 見出しは文字を折り返さない（空の一覧でも1字ずつ折れない）', async () => {
    rows = []
    const wrapper = await mountPage()
    const headers = wrapper.get('[data-testid="support-access-table"]').findAll('thead th')
    expect(headers.length).toBeGreaterThan(0)
    for (const th of headers) {
      expect(classesOf(th.element), th.text()).toContain('whitespace-nowrap')
    }
  })

  it('ALIC-4 狭い幅では日時の列を隠し（md 以上で出す）、依頼日時は対象者の欄に畳んで出す', async () => {
    rows = [grant()]
    const wrapper = await mountPage()
    const table = wrapper.get('[data-testid="support-access-table"]')
    const headers = table.findAll('thead th')
    const requestedHeader = headers.find(th => th.text() === '依頼日時')
    const expiresHeader = headers.find(th => th.text() === '期限')
    expect(requestedHeader, '依頼日時の見出しが無い').toBeTruthy()
    expect(expiresHeader, '期限の見出しが無い').toBeTruthy()
    for (const th of [requestedHeader!, expiresHeader!]) {
      expect(classesOf(th.element)).toEqual(expect.arrayContaining(['hidden', 'md:table-cell']))
    }
    // 360 幅でも操作の列まで収まるよう、md 未満ではセルの左右の余白を詰める
    expect(classesOf(table.element)).toEqual(expect.arrayContaining(['max-md:[&_td]:!px-2', 'max-md:[&_th]:!px-2']))
    const compact = table.get('[data-testid="support-access-row-compact-dates"]')
    expect(classesOf(compact.element)).toContain('md:hidden')
    expect(compact.text()).toContain('依頼日時')
  })
})

describe('ALIC-4 目安箱の「閲覧許可を依頼」ボタン', () => {
  it('ALIC-4 文字を折り返さない', () => {
    const start = feedbacksSource.indexOf('data-testid="feedback-request-support-access"')
    expect(start).toBeGreaterThan(0)
    const open = feedbacksSource.lastIndexOf('<Button', start)
    const close = feedbacksSource.indexOf('/>', start)
    const block = feedbacksSource.slice(open, close)
    const cls = block.match(/\sclass="([^"]*)"/)
    expect(cls, 'class が無い').not.toBeNull()
    expect(cls![1]!.split(/\s+/)).toContain(LABEL_NOWRAP)
  })
})
