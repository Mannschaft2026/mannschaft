// @vitest-environment nuxt
// F10.9 サポート閲覧（本人側）: 依頼理由はプレーンテキスト、許可は再認証（パスワード）が必須でインライン、保護者待ちの表示。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import { useNuxtApp } from '#app'
import SupportAccessSettingsPage from './support-access.vue'

const external = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)

const FUTURE = new Date(Date.now() + 60 * 60 * 1000).toISOString()
const REASON = '不具合の調査です https://example.invalid/phish <b>強調</b>'

function grant(overrides: Record<string, unknown> = {}) {
  return {
    id: '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b',
    role: 'TARGET',
    operatorDisplayName: '運営太郎',
    targetDisplayName: '本人',
    status: 'PENDING',
    requestReason: REASON,
    referenceType: 'FEEDBACK',
    requestedAt: new Date().toISOString(),
    requestExpiresAt: FUTURE,
    decidedAt: null,
    expiresAt: null,
    revokedAt: null,
    endedReason: null,
    guardianApprovalRequired: false,
    targetApproved: false,
    guardianApproved: false,
    canApprove: true,
    ...overrides,
  }
}

function page<T>(data: T[]) {
  return { data, meta: { nextCursor: null, hasNext: false, limit: 20 } }
}

let pending: ReturnType<typeof grant>[] = []
let myLogs: Record<string, unknown>[] = []
const wrappers: VueWrapper[] = []
let originalLocale = 'ja'

beforeEach(async () => {
  const i18n = useNuxtApp().$i18n
  originalLocale = i18n.locale.value
  await i18n.setLocale('ja')
  external.api.mockReset()
  pending = []
  myLogs = []
  external.api.mockImplementation(async (url: string, options?: { query?: { status?: string } }) => {
    if (url.endsWith('/me/support-access/grants')) {
      return page(options?.query?.status === 'PENDING' ? pending : [])
    }
    if (url.endsWith('/me/support-access/logs')) return page(myLogs)
    return { data: grant({ status: 'APPROVED' }) }
  })
})
afterEach(async () => {
  wrappers.splice(0).forEach(w => w.unmount())
  await useNuxtApp().$i18n.setLocale(originalLocale as 'ja' | 'en' | 'zh' | 'ko' | 'es' | 'de')
})

async function mountPage() {
  const wrapper = await mountSuspended(SupportAccessSettingsPage)
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

describe('設定 > サポート閲覧の許可', () => {
  it('依頼理由はプレーンテキストで表示し、リンク化も HTML 解釈もしない', async () => {
    pending = [grant()]
    const wrapper = await mountPage()
    const reason = wrapper.get('[data-testid="support-access-reason-text"]')
    expect(reason.text()).toBe(REASON)
    expect(reason.find('a').exists()).toBe(false)
    expect(reason.find('b').exists()).toBe(false)
  })

  it('許可は再認証（パスワード）が必須で、モーダルを開かずインラインで行う', async () => {
    pending = [grant()]
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="support-access-approve"]').trigger('click')
    expect(wrapper.find('[data-testid="support-access-reauth"]').exists()).toBe(true)
    // 再認証材料が無い間は送れない
    const submit = wrapper.get('[data-testid="support-access-approve-password"]')
    expect(submit.attributes('disabled')).toBeDefined()
    expect(external.api).not.toHaveBeenCalledWith(expect.stringContaining('/approve'), expect.anything())

    await wrapper.get('[data-testid="support-access-password"] input').setValue('correct-horse')
    await wrapper.get('[data-testid="support-access-reauth"]').trigger('submit')
    await flushPromises()
    expect(external.api).toHaveBeenCalledWith(
      '/api/v1/me/support-access/grants/0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b/approve',
      expect.objectContaining({ method: 'POST', body: { currentPassword: 'correct-horse' } }),
    )
  })

  it('許可の再認証に失敗したら BE のメッセージをその場に表示する', async () => {
    pending = [grant()]
    const wrapper = await mountPage()
    external.api.mockImplementation(async (url: string, options?: { query?: { status?: string } }) => {
      if (url.endsWith('/approve')) {
        throw Object.assign(new Error('bad'), { data: { error: { code: 'SUPPORT_ACCESS_013', message: '本人確認に失敗しました' } }, status: 400 })
      }
      if (url.endsWith('/me/support-access/grants')) return page(options?.query?.status === 'PENDING' ? pending : [])
      return page([])
    })
    await wrapper.get('[data-testid="support-access-approve"]').trigger('click')
    await wrapper.get('[data-testid="support-access-password"] input').setValue('wrong')
    await wrapper.get('[data-testid="support-access-reauth"]').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-testid="support-access-panel-error"]').text()).toContain('本人確認に失敗しました')
  })

  it('保護者の承認待ち（未成年・後見下で、本人は許可済み）は許可・拒否ボタンを出さずその旨を表示する', async () => {
    pending = [grant({ guardianApprovalRequired: true, targetApproved: true, canApprove: false })]
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="support-access-guardian-waiting"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="support-access-approve"]').exists()).toBe(false)
  })
})

// アリシゼーション ALIC-3: 開始・終了の行は画面（パス）も対象スコープも持たない（BE は NULL）。種別を出さないと
// 日時と運営者以外が空欄の行になり、本人には何の行か分からない。拒否された操作も閲覧と区別できない。
describe('設定 > サポート閲覧の許可 > 閲覧記録の種別（ALIC-3）', () => {
  function log(eventKind: string, overrides: Record<string, unknown> = {}) {
    return {
      grantId: '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b',
      operatorDisplayName: '運営太郎',
      eventKind,
      requestPath: null,
      scopeType: null,
      scopeId: null,
      occurredAt: new Date().toISOString(),
      ...overrides,
    }
  }

  it('ALIC-3 閲覧記録の表に種別の列があり、開始・閲覧・拒否・終了がそれぞれの名前で出る', async () => {
    myLogs = [
      log('SESSION_END'),
      log('DENIED', { requestPath: '/api/v1/me/profile' }),
      log('VIEW', { requestPath: '/api/v1/me/dashboard' }),
      log('SESSION_START'),
    ]
    const wrapper = await mountPage()
    const table = wrapper.get('[data-testid="support-access-logs"]')
    expect(table.findAll('th').map(th => th.text())).toContain('種別')
    const kinds = table.findAll('[data-testid="support-access-log-kind"]').map(cell => cell.text())
    expect(kinds).toEqual(['閲覧終了', '拒否された操作', '閲覧', '閲覧開始'])
  })

  it('ALIC-3 開始・終了の行は、パスとスコープが無くても種別で何の行か分かる（空欄の行にならない）', async () => {
    myLogs = [log('SESSION_START'), log('SESSION_END')]
    const wrapper = await mountPage()
    const rows = wrapper.get('[data-testid="support-access-logs"]').findAll('tbody tr')
    expect(rows).toHaveLength(2)
    expect(rows[0]!.text()).toContain('閲覧開始')
    expect(rows[1]!.text()).toContain('閲覧終了')
  })
})
