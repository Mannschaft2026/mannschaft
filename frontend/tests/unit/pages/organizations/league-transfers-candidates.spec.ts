import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import LeagueTransfersPage from '~/pages/organizations/[slug]/league-transfers/index.vue'

/**
 * CMP-260922-2045 第2陣 G3 の根治テスト。
 *
 * `pages/organizations/[slug]/league-transfers/index.vue` の送り出し候補一覧
 * （getCandidates）は取得失敗時も `candidates` を空配列に戻さず通知するだけで、
 * 昇格・降格それぞれの空状態文言（「候補はいません」等）へそのまま落ちていた。
 * エラー専用状態（DashboardErrorState / league-transfer-candidates-error-state）
 * で修正した。
 *
 * 検証観点:
 *   LTC-001 大会選択後、候補取得失敗時に league-transfer-candidates-error-state が描画される
 *   LTC-002（対照）取得成功・0件時はエラー状態を出さない
 *   LTC-003 再試行は初回と同じ取得処理（getCandidates）を呼ぶ
 *   LTC-004 昇格・降格の両方向を direction 付きで取得する（BE は direction 必須）
 *   LTC-005 片方向だけ失敗してもエラー状態にする（候補なしにしない）
 *
 * モックは実 API と同じ形・同じ条件にする: 大会の名前は content.name にあり、
 * direction なしの候補取得は 400 になる。
 */

const getTournaments = vi.fn()
const getCandidates = vi.fn()
const getDivisions = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.mock('~/composables/tournament/useLeagueTransfer', () => ({
  useLeagueTransfer: () => ({
    getCandidates,
    getInboundTransfers: vi.fn(async () => ({ data: [] })),
    promote: vi.fn(),
    relegate: vi.fn(),
    approve: vi.fn(),
    decline: vi.fn(),
    cancel: vi.fn(),
  }),
}))
vi.mock('~/composables/tournament/useTournamentBase', () => ({
  useTournamentBase: () => ({
    getTournaments,
    getDivisions,
  }),
}))

const tournaments = [{ id: 1, content: { name: '第1回大会' }, structure: { status: 'COMPLETED' } }]

/** BE の getTransferCandidates と同じく、direction が無ければ失敗させる。 */
function candidatesLikeBackend(_tId: number, direction?: string) {
  if (direction !== 'PROMOTION' && direction !== 'RELEGATION')
    return Promise.reject(new Error('400 COMMON_001'))
  return Promise.resolve({ data: [] })
}

beforeAll(async () => {
  getTournaments.mockResolvedValue({ data: tournaments })
  getCandidates.mockImplementation(candidatesLikeBackend)
  getDivisions.mockResolvedValue({ data: [] })
  const warmup = await mountSuspended(LeagueTransfersPage)
  warmup.unmount()
})

async function selectTournament(wrapper: Awaited<ReturnType<typeof mountSuspended>>) {
  const select = wrapper.findComponent({ name: 'Select' })
  await select.vm.$emit('update:modelValue', 1)
  await flushMicrotasks()
}

describe('pages/organizations/[slug]/league-transfers/index.vue — 候補取得失敗時のエラー状態', () => {
  beforeEach(() => {
    getTournaments.mockReset()
    getCandidates.mockReset()
    getDivisions.mockReset()
    getTournaments.mockResolvedValue({ data: tournaments })
    getDivisions.mockResolvedValue({ data: [] })
  })

  it('LTC-001: 候補取得失敗時に league-transfer-candidates-error-state が描画される', async () => {
    getCandidates.mockRejectedValue(new Error('network error'))
    const wrapper = await mountSuspended(LeagueTransfersPage)
    await flushMicrotasks()
    await selectTournament(wrapper)

    expect(wrapper.find('[data-testid="league-transfer-candidates-error-state"]').exists()).toBe(true)
  })

  it('LTC-002（対照）: 取得成功・0件時はエラー状態を出さない', async () => {
    getCandidates.mockImplementation(candidatesLikeBackend)
    const wrapper = await mountSuspended(LeagueTransfersPage)
    await flushMicrotasks()
    await selectTournament(wrapper)

    expect(wrapper.find('[data-testid="league-transfer-candidates-error-state"]').exists()).toBe(false)
  })

  it('LTC-003: 再試行は初回と同じ取得処理を呼ぶ', async () => {
    getCandidates.mockImplementation(candidatesLikeBackend)
    getCandidates.mockRejectedValueOnce(new Error('network error'))
    const wrapper = await mountSuspended(LeagueTransfersPage)
    await flushMicrotasks()
    await selectTournament(wrapper)
    expect(wrapper.find('[data-testid="league-transfer-candidates-error-state"]').exists()).toBe(true)

    getCandidates.mockImplementation(candidatesLikeBackend)
    const callsBefore = getCandidates.mock.calls.length
    await wrapper.find('[data-testid="league-transfer-candidates-error-state-retry"]').trigger('click')
    await flushMicrotasks()

    expect(getCandidates.mock.calls.length).toBe(callsBefore + 2)
    expect(wrapper.find('[data-testid="league-transfer-candidates-error-state"]').exists()).toBe(false)
  })

  it('LTC-004: 昇格・降格の両方向を direction 付きで取得し、エラーにしない', async () => {
    getCandidates.mockImplementation(candidatesLikeBackend)
    const wrapper = await mountSuspended(LeagueTransfersPage)
    await flushMicrotasks()
    await selectTournament(wrapper)

    expect(getCandidates.mock.calls).toEqual([[1, 'PROMOTION'], [1, 'RELEGATION']])
    expect(wrapper.find('[data-testid="league-transfer-candidates-error-state"]').exists()).toBe(false)
  })

  it.each(['PROMOTION', 'RELEGATION'])('LTC-005: %s 側だけ失敗してもエラー状態にする', async (failing) => {
    getCandidates.mockImplementation((tId: number, direction?: string) =>
      direction === failing ? Promise.reject(new Error('network error')) : candidatesLikeBackend(tId, direction))
    const wrapper = await mountSuspended(LeagueTransfersPage)
    await flushMicrotasks()
    await selectTournament(wrapper)

    expect(wrapper.find('[data-testid="league-transfer-candidates-error-state"]').exists()).toBe(true)
  })
})

async function flushMicrotasks() {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
  }
}
