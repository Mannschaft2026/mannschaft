import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import Checkbox from 'primevue/checkbox'
import LeagueTransfersPage from '~/pages/organizations/[slug]/league-transfers/index.vue'

/**
 * 送り先の組織が決まらない候補（resolvedTargetOrganizationId が無い）は送り出せない。
 * BE は該当チームを 422（TOUR_042）にし、同じ要求の全件がロールバックされる（F08.7.1/03 §5.2・§5.3）。
 * 昇格も、親組織が無いと送り先の明示指定は祖先検証を通らないため、降格と同じ扱いにする。
 * Checkbox は実物を使う（行のクリックと無効状態を確かめる）。
 */

const api = vi.hoisted(() => ({
  getTournaments: vi.fn(), getDivisions: vi.fn(), getCandidates: vi.fn(), getInboundTransfers: vi.fn(),
  promote: vi.fn(), relegate: vi.fn(), approve: vi.fn(), decline: vi.fn(), cancel: vi.fn(),
}))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.mock('~/composables/tournament/useLeagueTransfer', () => ({ useLeagueTransfer: () => api }))
vi.mock('~/composables/tournament/useTournamentBase', () => ({ useTournamentBase: () => api }))

const stubs = {
  Select: defineComponent({ name: 'Select', emits: ['update:modelValue'], setup: () => () => h('div') }),
  Dialog: defineComponent({
    props: { visible: Boolean },
    setup: (props, { slots }) => () => props.visible ? h('div', [slots.default?.(), slots.footer?.()]) : null,
  }),
}

type Direction = 'PROMOTION' | 'RELEGATION'
/** BE の TransferCandidateResponse。解決不能は null で返る。 */
const candidate = (teamId: number, direction: Direction, target: number | null) =>
  ({ teamId, direction, resolvedTargetOrganizationId: target })

let candidates: Record<Direction, ReturnType<typeof candidate>[]>

beforeEach(() => {
  vi.resetAllMocks()
  candidates = {
    PROMOTION: [candidate(10, 'PROMOTION', 500), candidate(11, 'PROMOTION', null)],
    RELEGATION: [candidate(20, 'RELEGATION', 600), candidate(21, 'RELEGATION', null)],
  }
  api.getTournaments.mockResolvedValue({ data: [{ id: 1 }], meta: { totalPages: 1 } })
  api.getCandidates.mockImplementation(async (_tId: number, direction: Direction) => ({ data: candidates[direction] }))
  api.getInboundTransfers.mockResolvedValue({ data: [] })
  api.promote.mockResolvedValue({ data: [] })
  api.relegate.mockResolvedValue({ data: [] })
})

async function mountPage() {
  const wrapper = await mountSuspended(LeagueTransfersPage, { global: { stubs } })
  await flushPromises()
  wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 1)
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof mountPage>>

beforeAll(async () => {
  api.getTournaments.mockResolvedValue({ data: [] })
  api.getInboundTransfers.mockResolvedValue({ data: [] })
  const warmup = await mountSuspended(LeagueTransfersPage, { global: { stubs } })
  warmup.unmount()
})

const row = (w: Wrapper, direction: string, id: number) =>
  w.find(`label[for="league-transfer-${direction}-${id}"]`)
const input = (w: Wrapper, direction: string, id: number) =>
  row(w, direction, id).find<HTMLInputElement>('input[type="checkbox"]')
const warning = (w: Wrapper, direction: string, id: number) =>
  row(w, direction, id).find(`[data-testid="league-transfer-unresolved-${direction}-${id}"]`)
const buttons = (w: Wrapper, icon: string) => w.findAll('button').filter(b => b.find(`.${icon}`).exists())
async function sendVia(w: Wrapper, icon: string) {
  await buttons(w, icon)[0]!.trigger('click')
  await buttons(w, icon)[1]!.trigger('click')
  await flushPromises()
}

const cases = [
  { direction: 'relegation', key: 'RELEGATION', ok: 20, ng: 21, icon: 'pi-arrow-down', action: 'relegate', selected: 'selectedRelegationIds', handler: 'doRelegate', open: 'openRelegateDialog' },
  { direction: 'promotion', key: 'PROMOTION', ok: 10, ng: 11, icon: 'pi-arrow-up', action: 'promote', selected: 'selectedPromotionIds', handler: 'doPromote', open: 'openPromoteDialog' },
] as const

describe.each(cases)('送り先が決まらない候補（$direction）', (c) => {
  it('該当の行だけに警告を出し、チェックボックスを無効にする', async () => {
    const w = await mountPage()

    expect(warning(w, c.direction, c.ng).exists()).toBe(true)
    expect(warning(w, c.direction, c.ng).text()).not.toBe('')
    expect(input(w, c.direction, c.ng).element.disabled).toBe(true)
    expect(warning(w, c.direction, c.ok).exists()).toBe(false)
    expect(input(w, c.direction, c.ok).element.disabled).toBe(false)
  })

  it('行のクリックや change が届いても選べない', async () => {
    const w = await mountPage()
    await row(w, c.direction, c.ng).trigger('click')
    const box = w.findAllComponents(Checkbox).find(b => b.props('inputId') === `league-transfer-${c.direction}-${c.ng}`)!
    box.vm.$emit('change')
    await flushPromises()

    expect(input(w, c.direction, c.ng).element.checked).toBe(false)
    expect(buttons(w, c.icon)[0]!.attributes('disabled')).toBeDefined()
  })

  it('処理側でも送らず、解決済みのチームだけを送る', async () => {
    const w = await mountPage()
    const vm = w.vm as unknown as Record<string, unknown>
    ;(vm[c.selected] as number[]).push(c.ng, c.ok)
    ;(vm[c.open] as () => void)()
    await (vm[c.handler] as () => Promise<void>)()

    expect(api[c.action].mock.calls[0]![1].teamIds).toEqual([c.ok])
  })

  it('再取得で解決不能に変わったチームは選択から外す', async () => {
    const w = await mountPage()
    await input(w, c.direction, c.ok).trigger('change')
    expect(buttons(w, c.icon)[0]!.attributes('disabled')).toBeUndefined()
    candidates[c.key] = [candidate(c.ok, c.key, null)]
    await (w.vm as unknown as { loadCandidates: () => Promise<void> }).loadCandidates()
    await flushPromises()

    expect(input(w, c.direction, c.ok).element.checked).toBe(false)
    expect(buttons(w, c.icon)[0]!.attributes('disabled')).toBeDefined()
  })

  it('解決済みのチームを選んで送り出せる', async () => {
    const w = await mountPage()
    await input(w, c.direction, c.ok).trigger('change')
    await sendVia(w, c.icon)

    expect(api[c.action].mock.calls[0]![1].teamIds).toEqual([c.ok])
  })
})

describe('応答に送り先の項目が無い場合', () => {
  it('null と同じく送り出せない', async () => {
    candidates.RELEGATION = [{ teamId: 22, direction: 'RELEGATION' } as ReturnType<typeof candidate>]
    const w = await mountPage()
    expect(input(w, 'relegation', 22).element.disabled).toBe(true)
  })
})
