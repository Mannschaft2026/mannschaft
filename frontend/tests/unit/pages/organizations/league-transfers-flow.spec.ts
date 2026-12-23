import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, type PropType } from 'vue'
import LeagueTransfersPage from '~/pages/organizations/[slug]/league-transfers/index.vue'

/**
 * 組織のリーグ移籍画面の送り出し・承認の一連の操作。
 * モックは実 API の形にする（大会名は content.name、状態は structure.status、
 * 候補取得は direction ごと）。
 */

const api = vi.hoisted(() => ({
  getTournaments: vi.fn(), getDivisions: vi.fn(), getCandidates: vi.fn(), getInboundTransfers: vi.fn(),
  promote: vi.fn(), relegate: vi.fn(), approve: vi.fn(), decline: vi.fn(), cancel: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => notify)
vi.mock('~/composables/tournament/useLeagueTransfer', () => ({ useLeagueTransfer: () => api }))
vi.mock('~/composables/tournament/useTournamentBase', () => ({ useTournamentBase: () => api }))

type Option = Record<string, unknown>

/** PrimeVue の Select と同じく option-label のフィールドを引いて表示する。 */
const SelectStub = defineComponent({
  name: 'Select',
  props: {
    modelValue: { type: Number as PropType<number | null>, default: null },
    options: { type: Array as PropType<Option[]>, default: () => [] },
    optionLabel: { type: [String, Function] as PropType<string | ((o: Option) => string)>, default: 'label' },
  },
  emits: ['update:modelValue', 'change'],
  setup(props) {
    const label = (o: Option) => String((typeof props.optionLabel === 'function' ? props.optionLabel(o) : o[props.optionLabel]) ?? '')
    return () => h('ul', { 'data-select': '' }, props.options.map(o => h('li', label(o))))
  },
})
const stubs = {
  Select: SelectStub,
  Dialog: defineComponent({
    props: { visible: Boolean },
    setup: (props, { slots }) => () => props.visible ? h('div', [slots.default?.(), slots.footer?.()]) : null,
  }),
  Checkbox: defineComponent({
    props: { modelValue: Boolean },
    emits: ['change'],
    setup: (props, { emit }) => () => h('input', { type: 'checkbox', checked: props.modelValue, onChange: () => emit('change') }),
  }),
}

const completed = [
  { id: 1, content: { name: '春季リーグ' }, structure: { status: 'COMPLETED' } },
  { id: 2, structure: { status: 'COMPLETED' } },
]
const allTournaments = [
  ...completed,
  { id: 3, content: { name: '来季リーグ' }, structure: { status: 'DRAFT' } },
  { id: 4, content: { name: '中止大会' }, structure: { status: 'CANCELLED' } },
  { id: 5, content: { name: '保管大会' }, structure: { status: 'ARCHIVED' } },
]
// チーム 10 は昇格・降格の両方の候補に居る
const candidates = {
  PROMOTION: [{ teamId: 10, direction: 'PROMOTION' }, { teamId: 11, direction: 'PROMOTION' }],
  RELEGATION: [{ teamId: 10, direction: 'RELEGATION' }, { teamId: 20, direction: 'RELEGATION' }],
}
const pending = { id: 'tr-1', teamId: 30, status: 'DISPATCHED', direction: 'PROMOTION' }

function resetApi() {
  vi.resetAllMocks()
  api.getTournaments.mockImplementation(async (_org: string, params?: { status?: string }) =>
    ({ data: params?.status === 'COMPLETED' ? completed : allTournaments }))
  api.getCandidates.mockImplementation(async (_tId: number, direction?: 'PROMOTION' | 'RELEGATION') => {
    if (!direction) throw new Error('400 COMMON_001')
    return { data: candidates[direction] }
  })
  api.getInboundTransfers.mockResolvedValue({ data: [pending] })
  api.getDivisions.mockResolvedValue({ data: [{ id: 100, name: '1部' }] })
  for (const fn of [api.promote, api.relegate, api.approve, api.decline, api.cancel])
    fn.mockResolvedValue({ data: [] })
}

async function mountPage() {
  const wrapper = await mountSuspended(LeagueTransfersPage, { global: { stubs } })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof mountPage>>

const selects = (w: Wrapper) => w.findAllComponents(SelectStub)
async function selectTournament(w: Wrapper, id: number) {
  selects(w)[0]!.vm.$emit('update:modelValue', id)
  await flushPromises()
}
/** 表示順は 昇格(10, 11) → 降格(10, 20)。 */
const boxes = (w: Wrapper) => w.findAll<HTMLInputElement>('input[type="checkbox"]')
const buttons = (w: Wrapper, icon: string) => w.findAll('button').filter(b => b.find(`.${icon}`).exists())
/** 画面の送り出しボタンが先、確認ダイアログの実行ボタンが後。 */
async function sendVia(w: Wrapper, icon: string) {
  await buttons(w, icon)[0]!.trigger('click')
  await buttons(w, icon)[1]!.trigger('click')
  await flushPromises()
}
async function openApproveDialog(w: Wrapper) {
  await w.findAll('button')[1]!.trigger('click')
  await buttons(w, 'pi-check')[0]!.trigger('click')
  await flushPromises()
}
async function chooseApproveTournament(w: Wrapper, id: number) {
  const select = selects(w)[0]!
  select.vm.$emit('update:modelValue', id)
  select.vm.$emit('change')
  await flushPromises()
}
async function chooseDivision(w: Wrapper, id: number) {
  selects(w)[1]!.vm.$emit('update:modelValue', id)
  await flushPromises()
}

beforeAll(async () => {
  resetApi()
  const warmup = await mountPage()
  warmup.unmount()
})
beforeEach(resetApi)

describe('大会の選択肢', () => {
  it('送り出しタブ: content.name を出し、無ければ #id を出す', async () => {
    const w = await mountPage()
    expect(selects(w)[0]!.findAll('li').map(li => li.text())).toEqual(['春季リーグ', '#2'])
  })

  it('承認ダイアログ: 開いたときに状態指定なしで取得し、中止・保管を除く', async () => {
    const w = await mountPage()
    expect(api.getTournaments).toHaveBeenCalledTimes(1)
    await openApproveDialog(w)

    expect(api.getTournaments).toHaveBeenCalledTimes(2)
    expect(api.getTournaments.mock.calls[1]![1]?.status).toBeUndefined()
    expect(selects(w)[0]!.findAll('li').map(li => li.text())).toEqual(['春季リーグ', '#2', '来季リーグ'])
  })

  it('承認ダイアログの大会取得に失敗したら通知する', async () => {
    const w = await mountPage()
    api.getTournaments.mockRejectedValue(new Error('x'))
    await openApproveDialog(w)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.tournaments_load_error')
  })
})

describe('承認先の大会と部', () => {
  it('大会を選び直すと部の選択を解除し、承認できなくなる', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    await chooseApproveTournament(w, 1)
    await chooseDivision(w, 100)
    await chooseApproveTournament(w, 3)

    expect(selects(w)[1]!.props('modelValue')).toBeNull()
    expect(buttons(w, 'pi-check').at(-1)!.attributes('disabled')).toBeDefined()
  })

  it('選び直す前の大会の部が遅れて届いても表示しない', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    let resolveOld: (v: unknown) => void = () => {}
    api.getDivisions
      .mockImplementationOnce(() => new Promise((resolve) => { resolveOld = resolve }))
      .mockResolvedValueOnce({ data: [{ id: 300, name: '新' }] })
    await chooseApproveTournament(w, 1)
    await chooseApproveTournament(w, 3)
    resolveOld({ data: [{ id: 100, name: '旧' }] })
    await flushPromises()

    expect(selects(w)[1]!.findAll('li').map(li => li.text())).toEqual(['新'])
  })

  it('部の取得に失敗したら通知する', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    api.getDivisions.mockRejectedValue(new Error('x'))
    await chooseApproveTournament(w, 1)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.divisions_load_error')
  })
})

describe('昇格と降格の選択', () => {
  it('両方向の候補が出て、同じチームが両方に居ても連動しない', async () => {
    const w = await mountPage()
    await selectTournament(w, 1)
    expect(boxes(w)).toHaveLength(4)
    await boxes(w)[0]!.trigger('change')

    expect(boxes(w).map(b => b.element.checked)).toEqual([true, false, false, false])
    expect(buttons(w, 'pi-arrow-up')[0]!.attributes('disabled')).toBeUndefined()
    expect(buttons(w, 'pi-arrow-down')[0]!.attributes('disabled')).toBeDefined()
  })

  it('昇格送り出しは昇格側、降格送り出しは降格側の選択だけを送る', async () => {
    const w = await mountPage()
    await selectTournament(w, 1)
    await boxes(w)[1]!.trigger('change') // 昇格 11
    await boxes(w)[3]!.trigger('change') // 降格 20
    await sendVia(w, 'pi-arrow-up')
    expect(api.promote).toHaveBeenCalledWith(1, expect.objectContaining({ teamIds: [11] }))

    await boxes(w)[2]!.trigger('change') // 降格 10（再取得で選択は消えている）
    await sendVia(w, 'pi-arrow-down')
    expect(api.relegate).toHaveBeenCalledWith(1, expect.objectContaining({ teamIds: [10] }))
  })

  it('大会を変えると両方の選択を解除する', async () => {
    const w = await mountPage()
    await selectTournament(w, 1)
    await boxes(w)[0]!.trigger('change')
    await boxes(w)[3]!.trigger('change')
    await selectTournament(w, 2)

    expect(boxes(w).map(b => b.element.checked)).toEqual([false, false, false, false])
  })

  it('切り替える前の大会の候補が遅れて届いても表示しない', async () => {
    const w = await mountPage()
    const resolvers: ((v: unknown) => void)[] = []
    api.getCandidates.mockImplementationOnce(() => new Promise((r) => { resolvers.push(r) }))
      .mockImplementationOnce(() => new Promise((r) => { resolvers.push(r) }))
    await selectTournament(w, 1)
    api.getCandidates.mockResolvedValue({ data: [] })
    await selectTournament(w, 2)
    for (const resolve of resolvers) resolve({ data: candidates.PROMOTION })
    await flushPromises()

    expect(boxes(w)).toHaveLength(0)
  })

  it('候補の取得では部を取得しない', async () => {
    const w = await mountPage()
    await selectTournament(w, 1)
    expect(api.getDivisions).not.toHaveBeenCalled()
  })
})

describe('通知の文言', () => {
  async function run(action: 'promote' | 'relegate' | 'approve' | 'decline' | 'cancel') {
    const w = await mountPage()
    if (action === 'promote' || action === 'relegate') {
      await selectTournament(w, 1)
      await boxes(w)[action === 'promote' ? 0 : 2]!.trigger('change')
      await sendVia(w, action === 'promote' ? 'pi-arrow-up' : 'pi-arrow-down')
    } else if (action === 'approve') {
      await openApproveDialog(w)
      await chooseApproveTournament(w, 1)
      await chooseDivision(w, 100)
      await buttons(w, 'pi-check').at(-1)!.trigger('click')
    } else if (action === 'decline') {
      await w.findAll('button')[1]!.trigger('click')
      await buttons(w, 'pi-times')[0]!.trigger('click')
    } else {
      // 取消ボタンは現状の一覧では表示される行が無いため、処理を直接呼ぶ
      await (w.vm as unknown as { doCancel: (t: typeof pending) => Promise<void> }).doCancel(pending)
    }
    await flushPromises()
  }

  it.each(['promote', 'relegate', 'approve', 'decline', 'cancel'] as const)('%s: 成功は成功用の文言', async (action) => {
    await run(action)
    expect(api[action]).toHaveBeenCalled()
    expect(notify.success).toHaveBeenCalledWith(`tournament.transfer.${action}_success`)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it.each(['promote', 'relegate', 'approve', 'decline', 'cancel'] as const)('%s: 失敗は失敗用の文言', async (action) => {
    api[action].mockRejectedValue(new Error('x'))
    await run(action)
    expect(notify.error).toHaveBeenCalledWith(`tournament.transfer.${action}_error`)
    expect(notify.success).not.toHaveBeenCalled()
  })

  it.each([
    ['getTournaments', 'tournaments_load_error'],
    ['getInboundTransfers', 'inbound_load_error'],
  ] as const)('%s の失敗は取得失敗の文言', async (fn, key) => {
    api[fn].mockRejectedValue(new Error('x'))
    await mountPage()
    expect(notify.error).toHaveBeenCalledWith(`tournament.transfer.${key}`)
  })

  it('候補の取得失敗は取得失敗の文言', async () => {
    api.getCandidates.mockRejectedValue(new Error('x'))
    const w = await mountPage()
    await selectTournament(w, 1)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.candidates_load_error')
  })
})

describe('通知の文言の辞書', () => {
  const keys = [
    ...['promote', 'relegate', 'approve', 'decline', 'cancel'].flatMap(a => [`${a}_success`, `${a}_error`]),
    'tournaments_load_error', 'candidates_load_error', 'inbound_load_error', 'divisions_load_error', 'history_load_error',
  ]

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s に全キーがあり、互いに別の文言', async (locale) => {
    const dict = (await import(`../../../../app/locales/${locale}/tournament.json`)).default as {
      tournament: { transfer: Record<string, string> }
    }
    const values = keys.map(k => dict.tournament.transfer[k])
    for (const value of values) expect(value).toBeTruthy()
    expect(new Set(values).size).toBe(keys.length)
  })
})
