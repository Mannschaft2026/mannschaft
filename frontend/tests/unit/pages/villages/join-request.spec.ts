import { describe, it, expect, beforeAll, beforeEach, afterEach, onTestFinished, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DataTable from 'primevue/datatable'
import TabList from 'primevue/tablist'
import JoinRequestPage from '~/pages/villages/[id]/join-request.vue'

/**
 * CMP-260922-2045 第2陣 G2 の根治テスト。
 *
 * `pages/villages/[id]/join-request.vue` は審査一覧（村長/長老向け）の取得失敗時に
 * `requests` を空配列にリセットするだけで、PrimeVue DataTable の #empty スロット
 * （「申請はありません」）をそのまま描画していた。エラー専用状態
 * （DashboardErrorState / join-request-review-error-state）で修正した。
 * 申請者本人向けの自分の申請取得（loadMyRequest）は「空状態」ではなく申請フォームへ
 * 落ちる別種の挙動であり、本戦役の対象外（別課題として報告）。
 *
 * 検証観点:
 *   JR-001 審査一覧の取得失敗時に join-request-review-error-state が描画される
 *   JR-002（対照）取得成功・0件時はエラー状態を出さない
 *   JR-003 再試行が初回表示と同じ取得関数（loadRequests）を呼ぶ
 *   JR-004 明示的な unmount の後に TabList の遅延処理が例外を投げず、再取得も起きない
 *   JR-005 テスト本体で unmount しなくても、テスト終了時に自動で破棄される
 *          （tests/setup.ts の enableAutoUnmount が外れる回帰を検出する）
 *
 * 待ちは固定回数ではなく画面の状態で行う（CMP-261020-1559 ③-a）。
 */

const listJoinRequests = vi.fn()
const listMyJoinRequests = vi.fn()
const createJoinRequest = vi.fn()
const approveJoinRequest = vi.fn()
const rejectJoinRequest = vi.fn()
const withdrawJoinRequest = vi.fn()

mockNuxtImport('useVillageMembershipApi', () => () => ({
  createJoinRequest,
  listMyJoinRequests,
  listJoinRequests,
  approveJoinRequest,
  rejectJoinRequest,
  withdrawJoinRequest,
}))

vi.mock('~/composables/useVillageContext', async () => {
  const { ref } = await import('vue')
  return {
    useVillageContext: () => ({
      village: ref({ id: 'v1', name: 'テスト村', joinPolicy: 'APPROVAL' }),
      perms: ref({ isMember: false, isAdmin: true, isHeadman: true, myRole: 'HEADMAN' }),
      currentUserId: ref(1),
      refresh: vi.fn(async () => {}),
      myMembership: ref(null),
      openEditDialog: vi.fn(),
    }),
  }
})

// 起動時プラグイン（plugins/extended-scope-closure.ts）が実際の HTTP を出さないようにする。
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: async () => [],
  getAnonymousFlags: async () => [],
}))

const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn(), showSuccess: vi.fn(), showError: vi.fn(), showWarn: vi.fn(), showInfo: vi.fn() }
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))

mockNuxtImport('useRoute', () => () => ({ params: { id: 'v1' } }))

beforeAll(async () => {
  listJoinRequests.mockResolvedValue({ content: [], totalElements: 0 })
  listMyJoinRequests.mockResolvedValue([])
  const warmup = await mountSuspended(JoinRequestPage)
  warmup.unmount()
})

describe('pages/villages/[id]/join-request.vue — 審査一覧の取得失敗時のエラー状態', () => {
  beforeEach(() => {
    listJoinRequests.mockReset()
    listMyJoinRequests.mockReset()
    listMyJoinRequests.mockResolvedValue([])
    notificationMock.showError.mockClear()
    vi.spyOn(console, 'warn')
  })

  afterEach(() => {
    // ref でない mock による「Invalid watch source」などの Vue 警告を0件に保つ。
    const vueWarnings = vi.mocked(console.warn).mock.calls.filter((args) => String(args[0]).includes('[Vue warn]'))
    vi.mocked(console.warn).mockRestore()
    expect(vueWarnings).toEqual([])
  })

  it('JR-001: 取得失敗時に join-request-review-error-state が描画される', async () => {
    listJoinRequests.mockRejectedValue(new Error('network error'))
    const wrapper = await mountSuspended(JoinRequestPage)
    await vi.waitFor(() => {
      expect(wrapper.find('[data-testid="join-request-review-error-state"]').exists()).toBe(true)
    })

    expect(wrapper.find('[data-testid="join-request-review-error-state"]').exists()).toBe(true)
  })

  it('JR-002（対照）: 取得成功・0件時はエラー状態を出さない', async () => {
    listJoinRequests.mockResolvedValue({ content: [], totalElements: 0 })
    const wrapper = await mountSuspended(JoinRequestPage)
    await waitForListLoaded(wrapper)

    expect(wrapper.find('[data-testid="join-request-review-error-state"]').exists()).toBe(false)
    expect(listJoinRequests).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="join-request-review-table"]').text()).toContain(emptyMessage())
  })

  it('JR-003: 再試行が初回表示と同じ取得関数を呼ぶ（成功に回復できる）', async () => {
    listJoinRequests.mockRejectedValueOnce(new Error('network error'))
    listJoinRequests.mockResolvedValueOnce({
      content: [{ id: 'jr1', subjectId: 2, status: 'PENDING', createdAt: '2026-01-01T00:00:00Z' }],
      totalElements: 1,
    })
    const wrapper = await mountSuspended(JoinRequestPage)
    await vi.waitFor(() => {
      expect(wrapper.find('[data-testid="join-request-review-error-state"]').exists()).toBe(true)
    })
    expect(wrapper.find('[data-testid="join-request-review-error-state"]').exists()).toBe(true)

    await wrapper.find('[data-testid="join-request-review-error-state-retry"]').trigger('click')
    await waitForListLoaded(wrapper)

    expect(listJoinRequests).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="join-request-review-error-state"]').exists()).toBe(false)
    const table = wrapper.find('[data-testid="join-request-review-table"]')
    expect(table.text()).toContain('#2')
    expect(table.text()).not.toContain(emptyMessage())
  })

  it('JR-004: unmount 後に TabList の遅延処理・再取得が残らない', async () => {
    listJoinRequests.mockResolvedValue({ content: [], totalElements: 0 })
    // TabList は mounted の 150ms 後に DOM を触る。破棄後に実行されても安全なことを確かめる。
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      const wrapper = await mountSuspended(JoinRequestPage)
      const instance = wrapper.findComponent(TabList).vm as unknown as { $refs: { inkbar: unknown } }
      expect(instance.$refs.inkbar).toBeTruthy()

      wrapper.unmount()
      expect(instance.$refs.inkbar).toBeNull()
      expect(() => vi.advanceTimersByTime(150)).not.toThrow()
      expect(listJoinRequests).toHaveBeenCalledTimes(1)
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('JR-005: テスト本体で unmount しなくても、テスト終了時に自動で破棄される', async () => {
    listJoinRequests.mockResolvedValue({ content: [], totalElements: 0 })
    const wrapper = await mountSuspended(JoinRequestPage)
    const { $: tabList } = wrapper.findComponent(TabList).vm as unknown as { $: { isUnmounted: boolean } }
    expect(tabList.isUnmounted).toBe(false)

    // 破棄されないまま DOM 環境が終わると、TabList の 150ms タイマーが `HTMLElement is not defined` を投げる。
    // onTestFinished は、tests/setup.ts の自動破棄を含むすべての afterEach の後に実行される。
    onTestFinished(() => {
      expect(tabList.isUnmounted).toBe(true)
    })
  })
})

// 表示言語は実行環境に依存するので、実装と同じ翻訳キーから期待値を引く。
function emptyMessage(): string {
  const message = useNuxtApp().$i18n.t('village.joinRequest.empty')
  expect(message).not.toBe('village.joinRequest.empty')
  return message
}

async function waitForListLoaded(wrapper: Awaited<ReturnType<typeof mountSuspended>>) {
  await vi.waitFor(() => {
    const table = wrapper.findComponent(DataTable)
    expect(table.exists()).toBe(true)
    expect(table.props('loading')).toBe(false)
  })
}
