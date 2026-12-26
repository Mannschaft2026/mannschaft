// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref, toRef } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import SupporterManagementPanel from './SupporterManagementPanel.vue'
import en from '~/locales/en/common.json'
import ja from '~/locales/ja/common.json'

/**
 * CMP-261010-1128 AC-1128-35（FE 試練）: 管理パネルの承認失敗の理由表示と、自動承認スイッチの注記。
 *
 * 試練が定める契約:
 * - 個別承認・一括承認が 403 `TEAM_004`（ブロック済み）・409 `MEMBERSHIP_ACTIVE_EXISTS`（D1: MEMBER 等の正規在籍）で失敗したら、
 *   パネルに理由を `[data-testid="supporter-approve-error"]`（role="alert"）で出し、申請一覧（PENDING）を取り直す。
 *   文言は `scope_settings.applications.approveBlocked`・`scope_settings.applications.approveAlreadyMember`
 *   （i18n は useSupporterManagement の中で useI18n() を使う。トーストの汎用文言 handleApiError には流さない）。
 *   次の承認の成功で表示を消す。それ以外の失敗は従来どおり handleApiError。
 * - 新しい props `restrictedVisibility?: boolean`（限定公開 3 種＝チーム GUESTS_AND_ABOVE・SUPPORTERS_AND_ABOVE、組織 PRIVATE のとき true。
 *   `pages/{teams,organizations}/[slug]/supporters.vue` が渡す）。true のとき自動承認スイッチの近くに
 *   `[data-testid="supporter-auto-approve-restricted-note"]` で `scope_settings.applications.autoApproveRestricted`
 *   （「限定公開では常に承認が必要です」）を出す。false・未指定では出さない。
 */

const load = (l: string): Record<string, unknown> => JSON.parse(readFileSync(resolve('app/locales', l, 'common.json'), 'utf-8'))
function tr(key: string): string {
  const v = key.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), load('en'))
  if (typeof v !== 'string') throw new Error(`en/common.json に ${key} が無い`)
  return v
}

const mocks = vi.hoisted(() => ({
  getApps: vi.fn(),
  getSupporters: vi.fn(),
  getSettings: vi.fn(),
  approve: vi.fn(),
  reject: vi.fn(),
  bulk: vi.fn(),
  handleApiError: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}))
function api() {
  return {
    getSupporterApplications: mocks.getApps,
    getSupporters: mocks.getSupporters,
    getSupporterSettings: mocks.getSettings,
    updateSupporterSettings: vi.fn(),
    approveSupporterApplication: mocks.approve,
    rejectSupporterApplication: mocks.reject,
    bulkApproveSupporterApplications: mocks.bulk,
  }
}
function notification() {
  return { success: mocks.success, error: mocks.error, warn: vi.fn(), info: vi.fn() }
}
vi.mock('~/composables/useScopeNotFound', () => ({ useScopeNotFound: () => ({ markIfDenied: () => false }) }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => api() }))
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => api() }))
vi.mock('~/composables/useNotification', () => ({ useNotification: notification }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.stubGlobal('useTeamApi', api)
vi.stubGlobal('useOrganizationApi', api)
vi.stubGlobal('useScopeNotFound', () => ({ markIfDenied: () => false }))
vi.stubGlobal('useNotification', notification)
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('toRef', toRef)
vi.stubGlobal('onMounted', onMounted)

const app = (id: number) => ({ id, userId: id, fullName: `u${id}`, avatarUrl: null, message: null, status: 'PENDING' as const, createdAt: '2026-01-01T00:00:00Z' })
const page = (ids: number[]) => ({ data: ids.map(app), meta: { page: 0, size: ids.length, total: ids.length, totalPages: 1 } })
function apiError(status: number, code: string) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status }, data: { error: { code } } })
}

const ListStub = {
  props: ['applications'],
  emits: ['approve', 'reject', 'bulk-approve', 'toggle-select-all', 'toggle-select', 'load-more'],
  template: `<div data-testid="app-list">
    <span data-testid="app-count">{{ applications.length }}</span>
    <button data-testid="approve-1" @click="$emit('approve', 1)" />
    <button data-testid="select-all" @click="$emit('toggle-select-all')" />
    <button data-testid="bulk" @click="$emit('bulk-approve')" />
  </div>`,
}

function mountPanel(props: Record<string, unknown> = {}, scopeType: 'team' | 'organization' = 'team') {
  return mount(SupporterManagementPanel, {
    props: { scopeType, scopeId: 's', ...props },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'en', messages: { en, ja } as never })],
      stubs: { ToggleSwitch: true, SupporterListGrid: true, SupporterApplicationList: ListStub, Button: true },
    },
  })
}
const q = (id: string) => `[data-testid="${id}"]`

beforeEach(() => {
  vi.clearAllMocks()
  mocks.getApps.mockReset().mockResolvedValue(page([1, 2]))
  mocks.getSupporters.mockResolvedValue({ data: [] })
  mocks.getSettings.mockResolvedValue({ data: { autoApprove: false } })
  mocks.approve.mockReset().mockResolvedValue({})
  mocks.bulk.mockReset().mockResolvedValue({})
})

describe.each(['team', 'organization'] as const)('AC-1128-35 承認失敗の理由表示（%s）', (scopeType) => {
  it.each([
    ['403 TEAM_004（ブロック済み）', () => apiError(403, 'TEAM_004'), 'scope_settings.applications.approveBlocked'],
    ['409 MEMBERSHIP_ACTIVE_EXISTS（正規在籍あり）', () => apiError(409, 'MEMBERSHIP_ACTIVE_EXISTS'), 'scope_settings.applications.approveAlreadyMember'],
  ])('個別承認の %s は理由を出し、一覧を取り直す', async (_label, err, key) => {
    const wrapper = mountPanel({}, scopeType)
    await flushPromises()
    const before = mocks.getApps.mock.calls.length
    mocks.approve.mockRejectedValueOnce(err())
    mocks.getApps.mockResolvedValue(page([1, 2]))

    await wrapper.find(q('approve-1')).trigger('click')
    await flushPromises()

    const msg = wrapper.find(q('supporter-approve-error'))
    expect(msg.exists()).toBe(true)
    expect(msg.attributes('role')).toBe('alert')
    expect(msg.text()).toBe(tr(key))
    expect(mocks.getApps.mock.calls.length).toBeGreaterThan(before)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it.each([
    ['403 TEAM_004', () => apiError(403, 'TEAM_004'), 'scope_settings.applications.approveBlocked'],
    ['409 MEMBERSHIP_ACTIVE_EXISTS', () => apiError(409, 'MEMBERSHIP_ACTIVE_EXISTS'), 'scope_settings.applications.approveAlreadyMember'],
  ])('一括承認の %s は理由を出し、一覧を取り直す（全体が巻き戻るので選択は残りを再送できる）', async (_label, err, key) => {
    const wrapper = mountPanel({}, scopeType)
    await flushPromises()
    await wrapper.find(q('select-all')).trigger('click')
    const before = mocks.getApps.mock.calls.length
    mocks.bulk.mockRejectedValueOnce(err())

    await wrapper.find(q('bulk')).trigger('click')
    await flushPromises()

    expect(mocks.bulk).toHaveBeenCalledTimes(1)
    expect(wrapper.find(q('supporter-approve-error')).text()).toBe(tr(key))
    expect(mocks.getApps.mock.calls.length).toBeGreaterThan(before)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it('理由の表示は次の承認の成功で消える', async () => {
    const wrapper = mountPanel({}, scopeType)
    await flushPromises()
    mocks.approve.mockRejectedValueOnce(apiError(403, 'TEAM_004'))
    await wrapper.find(q('approve-1')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('supporter-approve-error')).exists()).toBe(true)

    await wrapper.find(q('approve-1')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('supporter-approve-error')).exists()).toBe(false)
  })

  it('限定公開（restrictedVisibility）では自動承認スイッチに「限定公開では常に承認が必要です」を出す。公開では出さない', async () => {
    const restricted = mountPanel({ restrictedVisibility: true }, scopeType)
    await flushPromises()
    expect(restricted.find(q('supporter-auto-approve-restricted-note')).text()).toBe(tr('scope_settings.applications.autoApproveRestricted'))

    const open = mountPanel({ restrictedVisibility: false }, scopeType)
    await flushPromises()
    expect(open.find(q('supporter-auto-approve-restricted-note')).exists()).toBe(false)
  })
})

describe('AC-1128-35・39 一覧の取り直しが失敗したときは「更新した」と言わない（6 言語）', () => {
  const REFRESHED = { ja: '更新しました', en: 'refreshed', zh: '刷新', ko: '새로 고쳤', es: 'actualizó', de: 'aktualisiert' } as const

  for (const locale of Object.keys(REFRESHED) as Array<keyof typeof REFRESHED>) {
    const claim = REFRESHED[locale]
    for (const [status, code] of [[403, 'TEAM_004'], [409, 'MEMBERSHIP_ACTIVE_EXISTS']] as const) {
      it(`${locale}: ${code} の理由に一覧の更新成功を含めない`, async () => {
        const wrapper = mount(SupporterManagementPanel, {
          props: { scopeType: 'team', scopeId: 's' },
          global: {
            plugins: [createI18n({ legacy: false, locale, messages: { [locale]: load(locale) } as never })],
            stubs: { ToggleSwitch: true, SupporterListGrid: true, SupporterApplicationList: ListStub, Button: true },
          },
        })
        await flushPromises()
        mocks.approve.mockRejectedValueOnce(apiError(status, code))
        mocks.getApps.mockRejectedValue(apiError(500, 'INTERNAL'))

        await wrapper.find(q('approve-1')).trigger('click')
        await flushPromises()

        const text = wrapper.find(q('supporter-approve-error')).text()
        expect(text).not.toBe('')
        expect(text).not.toContain(claim)
      })
    }
  }
})
