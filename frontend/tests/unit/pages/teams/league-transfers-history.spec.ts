import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { FetchError } from 'ofetch'
import { ref } from 'vue'
import TeamTransfersPage from '~/pages/teams/[slug]/league-transfers.vue'

/** チームの移籍履歴: 取得失敗を「履歴なし」と区別する。 */
const getTeamTransfers = vi.hoisted(() => vi.fn())
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
const markIfDenied = vi.hoisted(() => vi.fn())

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn(),
}))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied }))
vi.mock('~/composables/tournament/useTeamLeagueTransfer', () => ({ useTeamLeagueTransfer: () => ({ getTeamTransfers }) }))

const errorState = '[data-testid="league-transfer-history-error-state"]'
/** 「移籍履歴がありません」の空状態（文言は表示言語で変わるためアイコンで判定する）。 */
const emptyState = '.pi-arrow-right-arrow-left'

async function mountPage() {
  const wrapper = await mountSuspended(TeamTransfersPage)
  await flushPromises()
  return wrapper
}

describe('pages/teams/[slug]/league-transfers.vue', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    markIfDenied.mockReturnValue(false)
    getTeamTransfers.mockResolvedValue({ data: [] })
  })

  it('取得失敗はエラー状態と失敗の文言を出し、「履歴なし」を出さない', async () => {
    getTeamTransfers.mockRejectedValue(new Error('x'))
    const w = await mountPage()

    expect(w.find(errorState).exists()).toBe(true)
    expect(w.find(emptyState).exists()).toBe(false)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.history_load_error')
  })

  // 5xx のトーストは useApi が一元的に出す（規約 §12）
  it('5xx は通知を重ねず、エラー状態と再試行は出す', async () => {
    getTeamTransfers.mockRejectedValue(
      Object.assign(new FetchError('500'), { status: 500, statusCode: 500, response: { status: 500 } }),
    )
    const w = await mountPage()

    expect(notify.error).not.toHaveBeenCalled()
    expect(w.find(`${errorState.slice(0, -2)}-retry"]`).exists()).toBe(true)
  })

  it('再試行で取得し直す', async () => {
    getTeamTransfers.mockRejectedValueOnce(new Error('x'))
    const w = await mountPage()
    await w.find('[data-testid="league-transfer-history-error-state-retry"]').trigger('click')
    await flushPromises()

    expect(getTeamTransfers).toHaveBeenCalledTimes(2)
    expect(w.find(errorState).exists()).toBe(false)
    expect(w.find(emptyState).exists()).toBe(true)
  })

  it('403/404 は従来どおり「見つかりません」へ流し、通知もエラー状態も出さない', async () => {
    markIfDenied.mockReturnValue(true)
    getTeamTransfers.mockRejectedValue(new Error('x'))
    const w = await mountPage()

    expect(markIfDenied).toHaveBeenCalled()
    expect(notify.error).not.toHaveBeenCalled()
    expect(w.find(errorState).exists()).toBe(false)
  })
})
