// CMP-261201-2347 A4-4: 観戦ビューの CLOSED（機能の閉鎖）表示を DENIED（権限なし）と分ける。
import { describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import MatchConnectionIndicator from '~/components/match/MatchConnectionIndicator.vue'
import MatchSpectatorView from '~/components/match/MatchSpectatorView.vue'

const h = vi.hoisted(() => ({ state: { value: 'CLOSED' } as { value: string } }))

vi.mock('~/composables/match/useMatchLiveSpectator', async () => {
  const { ref: r } = await import('vue')
  return {
    useMatchLiveSpectator: () => {
      h.state = r('CLOSED')
      return {
        snapshot: r({ homeScore: 0, awayScore: 0, homePenaltyScore: 0, awayPenaltyScore: 0, status: null, events: [], lastSeq: 0 }),
        connectionState: h.state,
        hasSnapshot: r(false),
        start: vi.fn().mockResolvedValue(undefined),
        stop: vi.fn(),
        resync: vi.fn().mockResolvedValue(undefined),
      }
    },
  }
})

async function mountView(state: string) {
  const wrapper = await mountSuspended(MatchSpectatorView, {
    props: { orgId: 1, teamId: 2, matchId: 'm-1', ownTeamSide: 'HOME', opponentName: null },
  })
  h.state.value = state
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('MatchSpectatorView: 閉鎖と権限なしの表示分離', () => {
  it('CLOSED は「提供していない」表示（権限なし文言ではない）', async () => {
    const wrapper = await mountView('CLOSED')
    expect(wrapper.find('[data-testid="match-spectator-closed"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('This feature is not currently available')
    expect(wrapper.text()).not.toContain('cannot be spectated')
    wrapper.unmount()
  })
  it('DENIED は従来の権限なし表示のまま（閉鎖表示は出ない）', async () => {
    const wrapper = await mountView('DENIED')
    expect(wrapper.find('[data-testid="match-spectator-closed"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('This feature is not currently available')
    expect(wrapper.text()).toContain('cannot be spectated')
    wrapper.unmount()
  })
})

describe('MatchConnectionIndicator: CLOSED と DENIED のラベル', () => {
  it('CLOSED は pi-ban と「Not available」、DENIED は pi-lock で別ラベル', async () => {
    const closed = await mountSuspended(MatchConnectionIndicator, { props: { state: 'CLOSED' } })
    const denied = await mountSuspended(MatchConnectionIndicator, { props: { state: 'DENIED' } })
    expect(closed.html()).toContain('pi-ban')
    expect(closed.text()).toContain('Not available')
    expect(denied.html()).toContain('pi-lock')
    expect(denied.text()).not.toBe(closed.text())
    closed.unmount()
    denied.unmount()
  })
})
