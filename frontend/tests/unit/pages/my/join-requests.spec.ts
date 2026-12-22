import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import type { MyJoinRequestSummary } from '~/composables/useMyJoinRequests'
import MyJoinRequestsPage from '~/pages/my/join-requests.vue'

/**
 * CMP-260910-1118 自分の参加申請一覧ページ。
 *
 *   MJR-01 申請先の名前（申請先ページへのリンク）・状態・申請日時を行ごとに出す
 *   MJR-02 PENDING の行だけに取消があり、「取り消す → 確認」で withdraw が呼ばれる
 *   MJR-03 削除済みスコープは名前の代わりに代替表示（リンクなし）
 *   MJR-04 申請が無ければ空表示
 */
const requests = ref<MyJoinRequestSummary[]>([])
const withdraw = vi.fn()
vi.mock('~/composables/useMyJoinRequests', () => ({
  useMyJoinRequests: () => ({
    requests,
    loading: ref(false),
    error: ref(null),
    withdrawingId: ref(null),
    load: vi.fn(),
    withdraw,
  }),
}))

function row(overrides: Partial<MyJoinRequestSummary> = {}): MyJoinRequestSummary {
  return {
    id: 'req-1',
    scopeType: 'ORGANIZATION',
    scopeId: 7,
    scopeName: '組織A',
    scopeSlug: 'org-a',
    status: 'PENDING',
    createdAt: '2026-09-01T00:00:00Z',
    ...overrides,
  } as MyJoinRequestSummary
}

describe('pages/my/join-requests', () => {
  beforeEach(() => {
    withdraw.mockReset()
    requests.value = []
  })

  it('MJR-01 申請先へのリンク・状態を行ごとに出す（チーム・組織）', async () => {
    requests.value = [
      row(),
      row({ id: 'req-2', scopeType: 'TEAM', scopeId: 3, scopeName: 'チームB', scopeSlug: 'team-b', status: 'REJECTED' }),
    ]
    const wrapper = await mountSuspended(MyJoinRequestsPage)

    const first = wrapper.find('[data-testid="my-join-request-req-1"]')
    expect(first.find('[data-testid="my-join-request-scope-link"]').attributes('href')).toBe('/organizations/org-a')
    expect(first.text()).toContain('組織A')
    const second = wrapper.find('[data-testid="my-join-request-req-2"]')
    expect(second.find('[data-testid="my-join-request-scope-link"]').attributes('href')).toBe('/teams/team-b')
    expect(second.find('[data-testid="my-join-request-withdraw-button"]').exists()).toBe(false)
  })

  it('MJR-02 PENDING の行は確認してはじめて withdraw を呼ぶ', async () => {
    requests.value = [row()]
    const wrapper = await mountSuspended(MyJoinRequestsPage)

    await wrapper.find('[data-testid="my-join-request-withdraw-button"]').trigger('click')
    expect(withdraw).not.toHaveBeenCalled()
    await wrapper.find('[data-testid="my-join-request-withdraw-confirm-button"]').trigger('click')
    expect(withdraw).toHaveBeenCalledTimes(1)
    expect(withdraw.mock.calls[0]![0].id).toBe('req-1')
  })

  it('MJR-03 削除済みスコープはリンクを出さず代替表示にする', async () => {
    requests.value = [row({ scopeName: null as unknown as string, scopeSlug: null as unknown as string, status: 'WITHDRAWN' })]
    const wrapper = await mountSuspended(MyJoinRequestsPage)

    expect(wrapper.find('[data-testid="my-join-request-scope-link"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="my-join-request-scope-unknown"]').exists()).toBe(true)
  })

  it('MJR-04 申請が無ければ空表示', async () => {
    const wrapper = await mountSuspended(MyJoinRequestsPage)
    expect(wrapper.find('[data-testid^="my-join-request-req"]').exists()).toBe(false)
    expect(wrapper.html()).toContain('pi-user-plus')
  })
})
