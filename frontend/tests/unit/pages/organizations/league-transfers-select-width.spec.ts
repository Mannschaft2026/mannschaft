import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import LeagueTransfersPage from '~/pages/organizations/[slug]/league-transfers/index.vue'

/**
 * 大会・部の選択肢がスマホ幅からはみ出さないこと。
 * パネルの幅指定と折り返しは実物の PrimeVue Select に渡して確かめる（寸法は実機で確認する）。
 */

const api = vi.hoisted(() => ({
  getTournaments: vi.fn(), getDivisions: vi.fn(), getCandidates: vi.fn(), getInboundTransfers: vi.fn(),
}))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
vi.mock('~/composables/tournament/useLeagueTransfer', () => ({ useLeagueTransfer: () => api }))
vi.mock('~/composables/tournament/useTournamentBase', () => ({ useTournamentBase: () => api }))

const stubs = {
  Dialog: defineComponent({
    props: { visible: Boolean },
    setup: (props, { slots }) => () => props.visible ? h('div', [slots.default?.(), slots.footer?.()]) : null,
  }),
}

const tournamentName = '第42回関東地区社会人サッカー選手権大会兼全国大会予選2026'
const divisionName = '関東地区社会人サッカーリーグ一部南ブロック2026'
const wrapClasses = ['min-w-0', 'whitespace-normal', '[overflow-wrap:anywhere]']

beforeEach(() => {
  vi.resetAllMocks()
  api.getTournaments.mockResolvedValue({
    data: [{ id: 1, content: { name: tournamentName }, structure: { status: 'COMPLETED' } }],
  })
  api.getDivisions.mockResolvedValue({ data: [{ id: 100, name: divisionName }] })
  api.getCandidates.mockResolvedValue({ data: [] })
  api.getInboundTransfers.mockResolvedValue({
    data: [{ id: 'tr-1', teamId: 30, status: 'DISPATCHED', direction: 'PROMOTION' }],
  })
})

// 開いたパネルは body へ移るため、テストごとに外す
let mounted: { unmount: () => void } | null = null
afterEach(() => mounted?.unmount())

async function mountPage() {
  const wrapper = await mountSuspended(LeagueTransfersPage, { global: { stubs } })
  mounted = wrapper
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof mountPage>>

const selects = (w: Wrapper) => w.findAllComponents({ name: 'Select' })

async function openApproveDialog(w: Wrapper) {
  await w.findAll('button')[1]!.trigger('click')
  await w.findAll('button').find(b => b.find('.pi-check').exists())!.trigger('click')
  await flushPromises()
}
async function choose(w: Wrapper, index: number, value: number) {
  const select = selects(w)[index]!
  select.vm.$emit('update:modelValue', value)
  select.vm.$emit('change')
  await flushPromises()
}

const targets = [
  ['送り出しの大会', 0, 1, tournamentName, async (_w: Wrapper) => {}],
  ['承認ダイアログの大会', 0, 1, tournamentName, openApproveDialog],
  ['承認ダイアログの部', 1, 100, divisionName, async (w: Wrapper) => {
    await openApproveDialog(w)
    await choose(w, 0, 1)
  }],
] as const

describe.each(targets)('%s の選択肢の幅', (_label, index, value, name, prepare) => {
  async function setup() {
    const w = await mountPage()
    await prepare(w)
    return w
  }

  it('パネルは画面幅を超えず、長い名前は折り返す', async () => {
    const w = await setup()
    await selects(w)[index]!.trigger('click')
    await flushPromises()

    const overlay = document.body.querySelector('.p-select-overlay')!
    expect([...overlay.classList]).toEqual(expect.arrayContaining(['w-min', 'max-w-[calc(100vw-2rem)]']))
    const text = overlay.querySelector('[role="option"] > *')!
    expect(text.textContent?.trim()).toBe(name)
    expect([...text.classList]).toEqual(expect.arrayContaining(wrapClasses))
  })

  it('選択後の欄も折り返して名前を最後まで出す', async () => {
    const w = await setup()
    await choose(w, index, value)

    const text = selects(w)[index]!.find('.p-select-label > *')
    expect(text.exists()).toBe(true)
    expect(text.text()).toBe(name)
    expect(text.classes()).toEqual(expect.arrayContaining(wrapClasses))
  })

  it('未選択の欄はプレースホルダーを出す', async () => {
    const w = await setup()
    const select = selects(w)[index]!
    const placeholder = select.props('placeholder') as string
    expect(placeholder).toBeTruthy()
    expect(select.find('.p-select-label').text()).toBe(placeholder)
  })
})
