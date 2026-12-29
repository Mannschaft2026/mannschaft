import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import Page from '~/pages/organizations/[slug]/tournaments/[tId]/index.vue'

const resolved = ref(true)
const canManage = ref(true)
const getTeams = vi.fn()
const getParticipants = vi.fn()
const addParticipant = vi.fn()
const success = vi.fn()
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org', tId: '4' } }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(true), canManageScope: canManage, roleResolved: resolved, loadPermissions: vi.fn() }))
mockNuxtImport('useOrganizationApi', () => () => ({ getTeamsInOrg: getTeams }))
mockNuxtImport('useTournamentApi', () => () => ({
  getTournament: vi.fn().mockResolvedValue({ data: { content: { name: '大会' }, structure: {} } }),
  getDivisions: vi.fn().mockResolvedValue({ data: [{ id: 1, name: 'A' }, { id: 2, name: 'B' }] }),
  getParticipants,
  getEntrySummary: vi.fn().mockResolvedValue({ data: { summary: [] } }),
  addParticipant,
}))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success }))
async function mountPage() { const w = await mountSuspended(Page); await flushPromises(); return w }
async function open(w: Awaited<ReturnType<typeof mountPage>>) { await w.get('[data-testid="participant-add-open"]').trigger('click'); await flushPromises() }
async function select(id: string) { const el = document.querySelector<HTMLSelectElement>('[data-testid="participant-team"]')!; el.value = id; el.dispatchEvent(new Event('change', { bubbles: true })); await flushPromises() }
async function submit() { document.querySelector<HTMLFormElement>('[data-testid="participant-add-form"]')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })); await flushPromises() }
describe('大会詳細の参加チーム追加', () => {
  beforeEach(() => {
    resolved.value = true; canManage.value = true; success.mockReset()
    getTeams.mockReset().mockResolvedValue({ data: [{ id: 'already', numericId: 10, name: '既参加' }, { id: 'new', numericId: 20, name: '新規' }] })
    getParticipants.mockReset().mockResolvedValue({ data: [{ id: 3, teamId: 10, teamName: '既参加' }] })
    addParticipant.mockReset().mockResolvedValue({})
  })
  it('権限未解決・拒否では表示も候補取得もしない', async () => {
    resolved.value = false
    const w = await mountPage()
    expect(w.find('[data-testid="participant-add-open"]').exists()).toBe(false)
    resolved.value = true; canManage.value = false; await flushPromises()
    expect(w.find('[data-testid="participant-add-open"]').exists()).toBe(false)
    expect(getTeams).not.toHaveBeenCalled()
  })
  it('既参加を除外し未選択を拒否、数値IDで送信し参加者を再取得する', async () => {
    const w = await mountPage(); await open(w)
    expect(document.querySelector('[data-testid="participant-team"]')!.textContent).not.toContain('既参加')
    await submit(); expect(addParticipant).not.toHaveBeenCalled()
    await select('20'); await submit()
    expect(addParticipant).toHaveBeenCalledWith('org', 4, 1, { teamId: 20 })
    expect(getParticipants).toHaveBeenCalledTimes(2)
  })
  it('登録後の取得失敗はGETだけ再試行し、古い一覧も成功通知も出さない', async () => {
    // 初回取得は成功、登録後の取得だけ失敗させる。
    getParticipants.mockReset().mockResolvedValueOnce({ data: [{ id: 3, teamId: 10, teamName: '既参加' }] }).mockRejectedValueOnce(new Error('reload failed')).mockResolvedValueOnce({ data: [{ id: 4, teamId: 20, teamName: '新規' }] })
    const w = await mountPage(); await open(w); await select('20'); await submit()
    expect(success).not.toHaveBeenCalled()
    expect(w.find('[data-testid="participant-load-error-1"]').exists()).toBe(true)
    expect(w.text()).not.toContain('既参加')
    await w.get('[data-testid="participant-load-error-1-retry"]').trigger('click'); await flushPromises()
    expect(addParticipant).toHaveBeenCalledTimes(1)
    expect(getParticipants).toHaveBeenCalledTimes(3)
    expect(w.text()).toContain('新規')
  })
  it('別部門表示中に遅れて届いた再取得結果を混入させない', async () => {
    let finish!: (value: unknown) => void
    getParticipants.mockResolvedValueOnce({ data: [] }).mockImplementationOnce(() => new Promise(r => { finish = r })).mockResolvedValue({ data: [{ id: 9, teamId: 40, teamName: '部門B' }] })
    const w = await mountPage(); await open(w); await select('20'); await submit()
    await w.get('[data-testid="tournament-division-tab-2"]').trigger('click'); await flushPromises()
    finish({ data: [{ id: 8, teamId: 20, teamName: '部門A' }] }); await flushPromises()
    const panel = w.findAll('[role="tabpanel"]')[1]!
    expect(panel.text()).toContain('部門B')
    expect(panel.text()).not.toContain('部門A')
  })
  it('候補がない場合は空状態を表示する', async () => {
    getTeams.mockResolvedValue({ data: [] })
    const w = await mountPage(); await open(w)
    expect(document.querySelector('[data-testid="participant-teams-empty"]')).not.toBeNull()
  })
  it('候補取得失敗後に再試行できる', async () => {
    getTeams.mockRejectedValueOnce(new Error('failed'))
    const w = await mountPage(); await open(w)
    expect(document.querySelector('[data-testid="participant-teams-retry"]')).not.toBeNull()
    ;(document.querySelector('[data-testid="participant-teams-retry"]') as HTMLElement).click(); await flushPromises()
    expect(getTeams).toHaveBeenCalledTimes(2)
    expect(document.querySelector('[data-testid="participant-team"]')!.textContent).toContain('新規')
  })
  it('送信中の再入と権限消失後の送信を防ぐ', async () => {
    let finish!: () => void
    addParticipant.mockImplementation(() => new Promise<void>(r => { finish = r }))
    const w = await mountPage(); await open(w); await select('20')
    await submit(); await submit(); expect(addParticipant).toHaveBeenCalledTimes(1)
    finish(); await flushPromises()
    await open(w); await select('20'); canManage.value = false
    await submit(); expect(addParticipant).toHaveBeenCalledTimes(1)
  })
  it('部門変更後に古い候補取得結果を表示しない', async () => {
    let finish!: (v: unknown) => void
    getTeams.mockImplementationOnce(() => new Promise(r => { finish = r }))
    const w = await mountPage(); await open(w)
    await w.get('[data-testid="tournament-division-tab-2"]').trigger('click'); await flushPromises()
    finish({ data: [{ id: 'old', numericId: 30, name: '古い候補' }] }); await flushPromises()
    expect(document.body.textContent).not.toContain('古い候補')
  })
})
