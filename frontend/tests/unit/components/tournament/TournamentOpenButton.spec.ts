import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import type { TournamentResponse } from '~/types/tournament'
import TournamentOpenButton from '~/components/tournament/TournamentOpenButton.vue'

const update = vi.fn()
const error = vi.fn()
mockNuxtImport('useTournamentApi', () => () => ({ updateTournamentStatus: update }))
mockNuxtImport('useNotification', () => () => ({ error, success: vi.fn() }))
const draft: TournamentResponse = { id: 4, structure: { status: 'DRAFT' } }
const opened: TournamentResponse = { id: 4, structure: { status: 'OPEN' }, audit: { version: 2 } }
async function mountButton(props = {}) {
  return mountSuspended(TournamentOpenButton, { props: { orgId: 'org', tournamentId: 4, tournament: draft, roleResolved: true, canManageScope: true, ...props } })
}
async function click(selector: string) {
  ;(document.querySelector(selector) as HTMLElement).click()
  await flushPromises()
}
describe('大会の受付開始', () => {
  beforeEach(() => { update.mockReset().mockResolvedValue({ data: opened }); error.mockReset() })
  it('権限確定済みの対象組織管理者に限り準備中の入口を表示する', async () => {
    const w = await mountButton({ roleResolved: false })
    expect(w.find('[data-testid="tournament-open"]').exists()).toBe(false)
    await w.setProps({ roleResolved: true, canManageScope: false })
    expect(w.find('[data-testid="tournament-open"]').exists()).toBe(false)
    await w.setProps({ canManageScope: true, tournament: opened })
    expect(w.find('[data-testid="tournament-open"]').exists()).toBe(false)
  })
  it('取消は通信せず、確認後に権限が失われた場合も送信しない', async () => {
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await click('[data-testid="tournament-open-cancel"]')
    expect(update).not.toHaveBeenCalled()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await w.setProps({ roleResolved: false })
    expect(document.querySelector('[data-testid="tournament-open-confirm"]')).toBeNull()
    expect(update).not.toHaveBeenCalled()
  })
  it('権限または状態の喪失で確認を閉じる', async () => {
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await w.setProps({ canManageScope: false })
    await flushPromises()
    expect(document.querySelector('[data-testid="tournament-open-confirm"]')).toBeNull()
    await w.setProps({ canManageScope: true })
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await w.setProps({ tournament: opened })
    await flushPromises()
    expect(document.querySelector('[data-testid="tournament-open-confirm"]')).toBeNull()
  })
  it('送信中に大会が更新されたら古い応答を反映しない', async () => {
    let finish!: (value: unknown) => void
    update.mockImplementation(() => new Promise(resolve => { finish = resolve }))
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await click('[data-testid="tournament-open-confirm"]')
    const updated: TournamentResponse = { id: 4, structure: { status: 'DRAFT' }, audit: { version: 3 } }
    await w.setProps({ tournament: updated })
    finish({ data: opened })
    await flushPromises()
    expect(w.emitted('updated')).toBeUndefined()
  })
  it('別の大会に切り替えたら確認を閉じる', async () => {
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    const other: TournamentResponse = { id: 5, structure: { status: 'DRAFT' } }
    await w.setProps({ tournamentId: 5, tournament: other })
    await flushPromises()
    expect(document.querySelector('[data-testid="tournament-open-confirm"]')).toBeNull()
    expect(update).not.toHaveBeenCalled()
  })
  it('対象変更後の古い失敗は通知しない', async () => {
    let fail!: (reason: Error) => void
    update.mockImplementation(() => new Promise((_, reject) => { fail = reject }))
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await click('[data-testid="tournament-open-confirm"]')
    const other: TournamentResponse = { id: 5, structure: { status: 'DRAFT' } }
    await w.setProps({ tournamentId: 5, tournament: other })
    fail(new Error('failed'))
    await flushPromises()
    expect(error).not.toHaveBeenCalled()
  })
  it('遅い応答中は二重送信を防ぎ、返却された大会を通知する', async () => {
    let finish!: (value: unknown) => void
    update.mockImplementation(() => new Promise(resolve => { finish = resolve }))
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await click('[data-testid="tournament-open-confirm"]')
    await click('[data-testid="tournament-open-confirm"]')
    expect(update).toHaveBeenCalledTimes(1)
    expect(update).toHaveBeenCalledWith('org', 4, { status: 'OPEN' })
    finish({ data: opened })
    await flushPromises()
    expect(w.emitted('updated')?.[0]).toEqual([opened])
  })
  it('失敗を通知し、再試行できる', async () => {
    update.mockRejectedValueOnce(new Error('failed'))
    const w = await mountButton()
    await w.get('[data-testid="tournament-open"]').trigger('click')
    await click('[data-testid="tournament-open-confirm"]')
    expect(error).toHaveBeenCalled()
    await click('[data-testid="tournament-open-confirm"]')
    expect(update).toHaveBeenCalledTimes(2)
    expect(w.emitted('updated')?.[0]).toEqual([opened])
  })
})
