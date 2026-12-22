import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, nextTick, reactive } from 'vue'

/**
 * CMP-260910-1118 自分の参加申請一覧（全スコープ横断）と、そこからの取消（CMP-260909-1033）。
 */
const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  captureQuiet: vi.fn(),
  handleApiError: vi.fn(),
  success: vi.fn(),
}))
const auth = reactive<{ user: { id: number } | null }>({ user: { id: 1 } })
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: mocks.captureQuiet }) }))
vi.mock('~/composables/useErrorHandler', () => ({
  useErrorHandler: () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }),
}))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: mocks.success, error: vi.fn() }) }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => auth }))
vi.mock('#app', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return { ...actual, useNuxtApp: () => ({ $i18n: { t: (key: string) => key } }) }
})

const { useMyJoinRequests } = await import('~/composables/useMyJoinRequests')

function row(overrides: Record<string, unknown> = {}) {
  return {
    id: 'req-1',
    scopeType: 'ORGANIZATION',
    scopeId: 7,
    scopeName: '組織A',
    scopeSlug: 'org-a',
    status: 'PENDING',
    createdAt: '2026-09-01T00:00:00Z',
    reviewedAt: null,
    withdrawnAt: null,
    ...overrides,
  }
}

async function flush() {
  for (let i = 0; i < 5; i++) await nextTick()
  await new Promise(resolve => setTimeout(resolve, 0))
}

describe('useMyJoinRequests', () => {
  let scope: ReturnType<typeof effectScope>
  beforeEach(() => {
    mocks.api.mockReset()
    mocks.captureQuiet.mockReset()
    mocks.handleApiError.mockReset()
    mocks.success.mockReset()
    auth.user = { id: 1 }
    scope = effectScope()
  })
  afterEach(() => scope.stop())

  it('マウント時に /api/v1/me/join-requests を取得して一覧にする', async () => {
    mocks.api.mockResolvedValueOnce({ data: [row(), row({ id: 'req-2', scopeType: 'TEAM', status: 'REJECTED' })] })
    const state = scope.run(() => useMyJoinRequests())!
    await flush()

    expect(mocks.api).toHaveBeenCalledWith('/api/v1/me/join-requests')
    expect(state.requests.value.map(r => r.id)).toEqual(['req-1', 'req-2'])
    expect(state.error.value).toBeNull()
  })

  it('取得失敗は空一覧へ潰さず error に保持する', async () => {
    mocks.api.mockRejectedValueOnce(new Error('boom'))
    const state = scope.run(() => useMyJoinRequests())!
    await flush()

    expect(state.error.value).toBeInstanceOf(Error)
    expect(mocks.captureQuiet).toHaveBeenCalled()
  })

  it('PENDING の取消は行のスコープへ withdraw を送り、一覧を取り直す', async () => {
    mocks.api.mockResolvedValueOnce({ data: [row()] })
    const state = scope.run(() => useMyJoinRequests())!
    await flush()

    mocks.api.mockResolvedValueOnce({ data: row({ status: 'WITHDRAWN' }) })
    mocks.api.mockResolvedValueOnce({ data: [row({ status: 'WITHDRAWN', withdrawnAt: '2026-09-02T00:00:00Z' })] })
    await state.withdraw(state.requests.value[0]!)

    expect(mocks.api).toHaveBeenCalledWith('/api/v1/organizations/7/join-requests/req-1/withdraw', { method: 'POST' })
    expect(mocks.success).toHaveBeenCalledWith('joinRequest.withdrawSuccess')
    expect(state.requests.value[0]!.status).toBe('WITHDRAWN')
  })

  it('取消が失敗（例: 先に承認されて409）してもエラーを通知し、一覧を取り直して実態を出す', async () => {
    mocks.api.mockResolvedValueOnce({ data: [row({ scopeType: 'TEAM', scopeId: 12 })] })
    const state = scope.run(() => useMyJoinRequests())!
    await flush()

    mocks.api.mockRejectedValueOnce(new Error('409'))
    mocks.api.mockResolvedValueOnce({ data: [row({ scopeType: 'TEAM', scopeId: 12, status: 'APPROVED' })] })
    await state.withdraw(state.requests.value[0]!)

    expect(mocks.api).toHaveBeenCalledWith('/api/v1/teams/12/join-requests/req-1/withdraw', { method: 'POST' })
    expect(mocks.handleApiError).toHaveBeenCalled()
    expect(state.requests.value[0]!.status).toBe('APPROVED')
  })

  it('PENDING でない行は取消を送らない', async () => {
    mocks.api.mockResolvedValueOnce({ data: [row({ status: 'APPROVED' })] })
    const state = scope.run(() => useMyJoinRequests())!
    await flush()

    await state.withdraw(state.requests.value[0]!)
    expect(mocks.api).toHaveBeenCalledTimes(1)
  })

  it('利用者が切り替わったら旧行を即時に消す', async () => {
    mocks.api.mockResolvedValueOnce({ data: [row()] })
    const state = scope.run(() => useMyJoinRequests())!
    await flush()
    expect(state.requests.value).toHaveLength(1)

    mocks.api.mockResolvedValueOnce({ data: [] })
    auth.user = { id: 2 }
    expect(state.requests.value).toHaveLength(0)
    await flush()
    expect(state.requests.value).toHaveLength(0)
  })
})
