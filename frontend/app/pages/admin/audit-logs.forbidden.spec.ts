import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AdminAudit from '~/pages/admin/audit-logs.vue'

// テスト環境の既定ロケールは en（locales/en/common.json の loadErrorState.states.forbidden.title と auditLog.empty）
const FORBIDDEN_TITLE = "This page isn't available for this account"
const EMPTY_TEXT = 'No logs'

/**
 * シスアド監査ログ画面が 403 を「ログがありません」（空の結果）として扱わず、
 * 権限不足として表示すること（CMP-261020-1529）。
 */
const state = vi.hoisted(() => ({ listAll: vi.fn(), notifyError: vi.fn() }))
mockNuxtImport('useAuditLogApi', () => () => ({ listAll: state.listAll, listByTeam: vi.fn(), listByOrg: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ error: state.notifyError }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => value }))

const stubs = { PageHeader: true, Select: true, Badge: true }

function httpError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status,
    data: code ? { error: { code } } : undefined,
  })
}

beforeEach(() => {
  state.listAll.mockReset()
  state.notifyError.mockReset()
})

describe('シスアド監査ログ画面の権限不足表示（CMP-261020-1529）', () => {
  it('AC1: 403 のとき「ログがありません」を出さず、権限不足の表示を出す', async () => {
    state.listAll.mockRejectedValue(httpError(403))
    const wrapper = await mountSuspended(AdminAudit, { global: { stubs } })
    await flushPromises()

    const errorState = wrapper.find('[data-testid="audit-log-load-error"]')
    expect(errorState.exists()).toBe(true)
    expect(errorState.find('.pi-lock').exists()).toBe(true)
    expect(errorState.text()).toContain(FORBIDDEN_TITLE)
    expect(wrapper.text()).not.toContain(EMPTY_TEXT)
    // 権限不足は再試行しても変わらないので再試行ボタンを出さない
    expect(wrapper.find('[data-testid="audit-log-load-error-retry"]').exists()).toBe(false)
  })

  it('AC2: 403 のとき「取得に失敗しました」の汎用トーストを出さない', async () => {
    state.listAll.mockRejectedValue(httpError(403))
    await mountSuspended(AdminAudit, { global: { stubs } })
    await flushPromises()
    expect(state.notifyError).not.toHaveBeenCalled()
  })

  it('AC3: 5xx のときも空表示にせず、再試行できる取得失敗の表示を出す', async () => {
    state.listAll.mockRejectedValue(httpError(500))
    const wrapper = await mountSuspended(AdminAudit, { global: { stubs } })
    await flushPromises()

    expect(wrapper.find('[data-testid="audit-log-load-error"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(EMPTY_TEXT)
    expect(wrapper.find('[data-testid="audit-log-load-error-retry"]').exists()).toBe(true)
  })

  it('AC4: 再試行で取得できたら一覧に戻る', async () => {
    state.listAll.mockRejectedValueOnce(httpError(500))
    state.listAll.mockResolvedValueOnce({ data: [], meta: { total: 0, page: 0, size: 30, totalPages: 0 } })
    const wrapper = await mountSuspended(AdminAudit, { global: { stubs } })
    await flushPromises()

    await wrapper.find('[data-testid="audit-log-load-error-retry"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="audit-log-load-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain(EMPTY_TEXT)
  })

  it('AC5: 200 で 0 件のときは従来どおり「ログがありません」を出す', async () => {
    state.listAll.mockResolvedValue({ data: [], meta: { total: 0, page: 0, size: 30, totalPages: 0 } })
    const wrapper = await mountSuspended(AdminAudit, { global: { stubs } })
    await flushPromises()

    expect(wrapper.find('[data-testid="audit-log-load-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain(EMPTY_TEXT)
  })
})
