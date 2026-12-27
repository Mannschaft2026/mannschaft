import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { FetchError } from 'ofetch'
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
    loading: { type: Boolean, default: false },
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
// チーム 10 は昇格・降格の両方の候補に居る。送り先は決まっている（未解決は league-transfers-unresolved.spec.ts）
const candidate = (teamId: number, direction: 'PROMOTION' | 'RELEGATION') =>
  ({ teamId, direction, resolvedTargetOrganizationId: 500 })
const candidates = {
  PROMOTION: [candidate(10, 'PROMOTION'), candidate(11, 'PROMOTION')],
  RELEGATION: [candidate(10, 'RELEGATION'), candidate(20, 'RELEGATION')],
}
const pending = { id: 'tr-1', teamId: 30, status: 'DISPATCHED', direction: 'PROMOTION' }

/** BE の PagedResponse と同じ形（data と meta）。 */
function paged<T>(data: T[], page = 0, totalPages = 1, size = 100) {
  return { data, meta: { total: data.length, page, size, totalPages } }
}

/** ofetch が HTTP エラー応答で投げる FetchError の形。 */
function fetchError(status: number) {
  return Object.assign(new FetchError(`${status}`), { status, statusCode: status, response: { status } })
}

function resetApi() {
  vi.resetAllMocks()
  api.getTournaments.mockImplementation(async (_org: string, params?: { status?: string }) =>
    paged(params?.status === 'COMPLETED' ? completed : allTournaments))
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

    // 昇格の送り出しは降格側の選択を消さない
    expect(boxes(w).map(b => b.element.checked)).toEqual([false, false, false, true])
    await sendVia(w, 'pi-arrow-down')
    expect(api.relegate).toHaveBeenCalledWith(1, expect.objectContaining({ teamIds: [20] }))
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

  // 5xx のトーストは useApi が一元的に出す。画面で重ねると同じ失敗で2枚になる（規約 §12）
  it.each(['promote', 'relegate', 'approve', 'decline', 'cancel'] as const)('%s: 5xx は画面固有の通知を出さない', async (action) => {
    api[action].mockRejectedValue(fetchError(500))
    await run(action)
    expect(api[action]).toHaveBeenCalled()
    expect(notify.error).not.toHaveBeenCalled()
    expect(notify.success).not.toHaveBeenCalled()
  })

  it.each(['promote', 'relegate', 'approve', 'decline', 'cancel'] as const)('%s: 4xx は失敗用の文言', async (action) => {
    api[action].mockRejectedValue(fetchError(409))
    await run(action)
    expect(notify.error).toHaveBeenCalledExactlyOnceWith(`tournament.transfer.${action}_error`)
  })

  it.each([
    ['getTournaments', 'league-transfer-tournaments-error-state'],
    ['getInboundTransfers', 'league-transfer-inbound-error-state'],
  ] as const)('%s の 5xx は通知せず、エラー状態と再試行は出す', async (fn, testid) => {
    api[fn].mockRejectedValue(fetchError(500))
    const w = await mountPage()
    if (fn === 'getInboundTransfers') await w.findAll('button')[1]!.trigger('click')

    expect(notify.error).not.toHaveBeenCalled()
    expect(w.find(`[data-testid="${testid}-retry"]`).exists()).toBe(true)
  })

  it('承認ダイアログの大会の 5xx は通知せず、エラー状態を出す', async () => {
    const w = await mountPage()
    api.getTournaments.mockRejectedValue(fetchError(502))
    await openApproveDialog(w)

    expect(notify.error).not.toHaveBeenCalled()
    expect(w.find('[data-testid="league-transfer-approve-tournaments-error-state-retry"]').exists()).toBe(true)
  })

  it('部の取得の 5xx は通知せず、エラー状態を出す', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    api.getDivisions.mockRejectedValue(fetchError(503))
    await chooseApproveTournament(w, 1)

    expect(notify.error).not.toHaveBeenCalled()
    expect(w.find('[data-testid="league-transfer-approve-divisions-error-state-retry"]').exists()).toBe(true)
  })

  it.each([
    ['両方向が 5xx', 500, 500],
    ['昇格側だけ 5xx', 500, 400],
    ['降格側だけ 5xx（先に 4xx が失敗）', 400, 500],
  ] as const)('候補の取得: %s なら画面固有の通知を重ねず、エラー状態を出す', async (_name, promotion, relegation) => {
    api.getCandidates.mockImplementation(async (_tId: number, direction: 'PROMOTION' | 'RELEGATION') => {
      throw fetchError(direction === 'PROMOTION' ? promotion : relegation)
    })
    const w = await mountPage()
    await selectTournament(w, 1)

    expect(notify.error).not.toHaveBeenCalled()
    expect(w.find('[data-testid="league-transfer-candidates-error-state-retry"]').exists()).toBe(true)
  })

  it('候補の取得: 両方向が 4xx なら画面固有の通知は1枚', async () => {
    api.getCandidates.mockRejectedValue(fetchError(400))
    const w = await mountPage()
    await selectTournament(w, 1)
    expect(notify.error).toHaveBeenCalledExactlyOnceWith('tournament.transfer.candidates_load_error')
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
    'empty_tournaments', 'empty_approve_tournaments', 'empty_divisions',
    'unresolved_promotion_target', 'unresolved_relegation_target',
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

describe('二重送信の防止', () => {
  type Transfer = typeof pending
  type Handlers = {
    doPromote: () => Promise<void>
    doRelegate: () => Promise<void>
    doApprove: () => Promise<void>
    doDecline: (t: Transfer) => Promise<void>
    doCancel: (t: Transfer) => Promise<void>
  }
  const handlers = (w: Wrapper) => w.vm as unknown as Handlers

  /** API の応答を保留し、後から成功・失敗させる。 */
  function hold(fn: typeof api.promote) {
    let resolve: () => void = () => {}
    let reject: () => void = () => {}
    fn.mockImplementationOnce(() => new Promise((res, rej) => {
      resolve = () => res({ data: [] })
      reject = () => rej(new Error('x'))
    }))
    return { resolve: () => resolve(), reject: () => reject() }
  }

  const dialogActions = [
    ['promote', 'doPromote', 'pi-arrow-up', 0],
    ['relegate', 'doRelegate', 'pi-arrow-down', 2],
    ['approve', 'doApprove', 'pi-check', null],
  ] as const

  /** 確認ダイアログを開いて入力を済ませ、実行ボタンを返す。 */
  async function openConfirm(w: Wrapper, icon: string, box: number | null) {
    if (box === null) {
      await openApproveDialog(w)
      await chooseApproveTournament(w, 1)
      await chooseDivision(w, 100)
    } else {
      await selectTournament(w, 1)
      await boxes(w)[box]!.trigger('change')
      await buttons(w, icon)[0]!.trigger('click')
    }
    return buttons(w, icon).at(-1)!
  }

  it.each(dialogActions)('%s: 応答待ちの間は続けて呼んでも API も通知も1回', async (action, handler, icon, box) => {
    const w = await mountPage()
    const button = await openConfirm(w, icon, box)
    const response = hold(api[action])

    // 同じ tick の2連続クリック（再描画前なので :loading はまだ効かない）
    const first = button.trigger('click')
    const second = button.trigger('click')
    await Promise.all([first, second])
    void handlers(w)[handler]()
    await flushPromises()
    expect(api[action]).toHaveBeenCalledTimes(1)

    response.resolve()
    await flushPromises()
    expect(notify.success).toHaveBeenCalledTimes(1)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it.each(dialogActions)('%s: 成功してダイアログを閉じた後に呼んでも再送しない', async (action, handler, icon, box) => {
    const w = await mountPage()
    await (await openConfirm(w, icon, box)).trigger('click')
    await flushPromises()
    // 送り出しは再取得で選択が消えるので、選び直してもダイアログ無しでは送らないことを見る
    if (box !== null) await boxes(w)[box]!.trigger('change')
    await handlers(w)[handler]()
    await flushPromises()

    expect(api[action]).toHaveBeenCalledTimes(1)
    expect(notify.success).toHaveBeenCalledTimes(1)
  })

  it.each(dialogActions)('%s: 失敗した後はもう一度送れる', async (action, _handler, icon, box) => {
    const w = await mountPage()
    const button = await openConfirm(w, icon, box)
    api[action].mockRejectedValueOnce(new Error('x'))
    await button.trigger('click')
    await flushPromises()
    await buttons(w, icon).at(-1)!.trigger('click')
    await flushPromises()

    expect(api[action]).toHaveBeenCalledTimes(2)
    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(notify.success).toHaveBeenCalledTimes(1)
  })

  const other: Transfer = { ...pending, id: 'tr-2', teamId: 31 }

  /** 受信箱タブを開き、行ごとの却下ボタンを返す。 */
  async function openInbound() {
    api.getInboundTransfers.mockResolvedValue({ data: [pending, other] })
    const w = await mountPage()
    await w.findAll('button')[1]!.trigger('click')
    return { w, declineButtons: buttons(w, 'pi-times') }
  }

  it('decline: 応答待ちの間は続けて呼んでも API も通知も1回で、ボタンは押せない', async () => {
    const { w, declineButtons } = await openInbound()
    const button = declineButtons[0]!
    const response = hold(api.decline)

    const first = button.trigger('click')
    const second = button.trigger('click')
    await Promise.all([first, second])
    void handlers(w).doDecline(pending)
    await flushPromises()
    expect(api.decline).toHaveBeenCalledTimes(1)
    expect(button.attributes('disabled')).toBeDefined()

    response.resolve()
    await flushPromises()
    expect(notify.success).toHaveBeenCalledTimes(1)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('decline: 失敗した後はもう一度送れる', async () => {
    const { w, declineButtons } = await openInbound()
    api.decline.mockRejectedValueOnce(new Error('x'))
    await declineButtons[0]!.trigger('click')
    await flushPromises()
    await buttons(w, 'pi-times')[0]!.trigger('click')
    await flushPromises()

    expect(api.decline).toHaveBeenCalledTimes(2)
    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(notify.success).toHaveBeenCalledTimes(1)
  })

  it('decline: 別の移籍は処理中でも却下できる', async () => {
    const { declineButtons } = await openInbound()
    hold(api.decline)
    await declineButtons[0]!.trigger('click')
    expect(declineButtons[1]!.attributes('disabled')).toBeUndefined()
    await declineButtons[1]!.trigger('click')
    await flushPromises()

    expect(api.decline.mock.calls).toEqual([['tr-1'], ['tr-2']])
  })

  // 取消ボタンは現状の一覧では表示される行が無いため、処理を直接呼ぶ
  it('cancel: 移籍ごとに、応答待ちの間は再送せず、失敗後は送り直せる', async () => {
    const w = await mountPage()
    const response = hold(api.cancel)
    void handlers(w).doCancel(pending)
    void handlers(w).doCancel(pending)
    void handlers(w).doCancel(other)
    await flushPromises()
    expect(api.cancel.mock.calls).toEqual([['tr-1'], ['tr-2']])

    response.reject()
    await flushPromises()
    await handlers(w).doCancel(pending)
    expect(api.cancel).toHaveBeenCalledTimes(3)
  })
})

const ERROR_IDS = {
  dispatch: 'league-transfer-tournaments-error-state',
  approve: 'league-transfer-approve-tournaments-error-state',
  divisions: 'league-transfer-approve-divisions-error-state',
}
const EMPTY_IDS = {
  dispatch: 'league-transfer-tournaments-empty',
  approve: 'league-transfer-approve-tournaments-empty',
  divisions: 'league-transfer-approve-divisions-empty',
}
const has = (w: Wrapper, testid: string) => w.find(`[data-testid="${testid}"]`).exists()
const optionTexts = (w: Wrapper, index = 0) => selects(w)[index]!.findAll('li').map(li => li.text())
async function retry(w: Wrapper, testid: string) {
  await w.find(`[data-testid="${testid}-retry"]`).trigger('click')
  await flushPromises()
}
async function closeDialog(w: Wrapper) {
  // 承認ダイアログのフッターは「キャンセル」「承認・配属」の順
  await w.findAll('button').at(-2)!.trigger('click')
  await flushPromises()
}
/** 応答を保留する。後から好きな順で成功・失敗させる。 */
function deferred() {
  let resolve: (v: unknown) => void = () => {}
  let reject: (e: unknown) => void = () => {}
  const promise = new Promise((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve: (v: unknown) => resolve(v), reject: (e: unknown = new Error('x')) => reject(e) }
}
const named = (id: number, status = 'COMPLETED') => ({ id, content: { name: `大会${id}` }, structure: { status } })

describe('大会一覧の全ページ取得', () => {
  type Params = { status?: string; page?: number; size?: number }
  // 3ページ。ページの境目で id=2 が重複する
  const pages = [[named(1), named(2)], [named(2), named(3)], [named(4, 'CANCELLED'), named(21)]]
  const servePages = async (_org: string, params?: Params) =>
    paged(pages[params?.page ?? 0] ?? [], params?.page ?? 0, pages.length)

  it('送り出しタブ: 全ページを状態 COMPLETED で取得し、重複は1件にする', async () => {
    api.getTournaments.mockImplementation(servePages)
    const w = await mountPage()

    expect(optionTexts(w)).toEqual(['大会1', '大会2', '大会3', '大会4', '大会21'])
    expect(api.getTournaments.mock.calls.map(c => (c[1] as Params).page)).toEqual([0, 1, 2])
    expect(api.getTournaments.mock.calls.every(c => (c[1] as Params).status === 'COMPLETED')).toBe(true)
  })

  it('承認ダイアログ: 全ページを状態指定なしで取得し、後ろのページの中止も除く', async () => {
    const w = await mountPage()
    api.getTournaments.mockClear()
    api.getTournaments.mockImplementation(servePages)
    await openApproveDialog(w)

    expect(optionTexts(w)).toEqual(['大会1', '大会2', '大会3', '大会21'])
    expect(api.getTournaments.mock.calls.map(c => (c[1] as Params).page)).toEqual([0, 1, 2])
    expect(api.getTournaments.mock.calls.every(c => (c[1] as Params).status === undefined)).toBe(true)
  })

  const failSecondPage = async (_org: string, params?: Params) => {
    if (params?.page === 1) throw new Error('x')
    return paged([named(1)], 0, 3)
  }

  it('送り出しタブ: 途中のページで失敗したら一部だけを出さず、全体を失敗にする', async () => {
    api.getTournaments.mockImplementation(failSecondPage)
    const w = await mountPage()

    expect(optionTexts(w)).toEqual([])
    expect(has(w, ERROR_IDS.dispatch)).toBe(true)
  })

  it('承認ダイアログ: 途中のページで失敗したら一部だけを出さず、全体を失敗にする', async () => {
    const w = await mountPage()
    api.getTournaments.mockImplementation(failSecondPage)
    await openApproveDialog(w)

    expect(optionTexts(w)).toEqual([])
    expect(has(w, ERROR_IDS.approve)).toBe(true)
  })

  it('総ページ数が異常に大きくても打ち切り、一部だけを成功にしない', async () => {
    api.getTournaments.mockImplementation(async (_org: string, params?: Params) =>
      paged([named((params?.page ?? 0) + 1)], params?.page ?? 0, 100000))
    const w = await mountPage()

    expect(api.getTournaments.mock.calls.length).toBeGreaterThan(1)
    expect(api.getTournaments.mock.calls.length).toBeLessThanOrEqual(100)
    expect(optionTexts(w)).toEqual([])
    expect(has(w, ERROR_IDS.dispatch)).toBe(true)
  })
})

describe('大会・部の取得失敗と再試行', () => {
  it('送り出しの大会: エラー状態を出し、再試行で選択肢が出る', async () => {
    api.getTournaments.mockRejectedValueOnce(new Error('x'))
    const w = await mountPage()
    expect(has(w, ERROR_IDS.dispatch)).toBe(true)
    expect(has(w, EMPTY_IDS.dispatch)).toBe(false)

    await retry(w, ERROR_IDS.dispatch)
    expect(has(w, ERROR_IDS.dispatch)).toBe(false)
    expect(optionTexts(w)).toEqual(['春季リーグ', '#2'])
  })

  it('承認ダイアログの大会: 閉じずに再試行できる。送り出し側の状態とは独立', async () => {
    const w = await mountPage()
    api.getTournaments.mockRejectedValueOnce(new Error('x'))
    await openApproveDialog(w)
    expect(has(w, ERROR_IDS.approve)).toBe(true)
    expect(has(w, ERROR_IDS.dispatch)).toBe(false)
    expect(has(w, ERROR_IDS.divisions)).toBe(false)
    expect(has(w, EMPTY_IDS.approve)).toBe(false)

    await retry(w, ERROR_IDS.approve)
    expect(has(w, ERROR_IDS.approve)).toBe(false)
    expect(optionTexts(w)).toEqual(['春季リーグ', '#2', '来季リーグ'])
  })

  it('承認ダイアログの部: 大会を選び直さずに再試行できる', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    api.getDivisions.mockRejectedValueOnce(new Error('x'))
    await chooseApproveTournament(w, 3)
    expect(has(w, ERROR_IDS.divisions)).toBe(true)
    expect(has(w, ERROR_IDS.approve)).toBe(false)
    expect(has(w, EMPTY_IDS.divisions)).toBe(false)

    await retry(w, ERROR_IDS.divisions)
    expect(has(w, ERROR_IDS.divisions)).toBe(false)
    expect(api.getDivisions.mock.calls.map(c => c[1])).toEqual([3, 3])
    expect(selects(w)[0]!.props('modelValue')).toBe(3)
    expect(optionTexts(w, 1)).toEqual(['1部'])
  })

  it('大会を選び直すと、前の大会の部の失敗表示は消える', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    api.getDivisions.mockRejectedValueOnce(new Error('x'))
    await chooseApproveTournament(w, 1)
    await chooseApproveTournament(w, 3)

    expect(has(w, ERROR_IDS.divisions)).toBe(false)
  })
})

describe('取得中と0件の区別', () => {
  it('送り出しの大会: 取得中は0件と出さず、取得できて0件なら0件と出す', async () => {
    const response = deferred()
    api.getTournaments.mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    expect(selects(w)[0]!.props('loading')).toBe(true)
    expect(has(w, EMPTY_IDS.dispatch)).toBe(false)

    response.resolve(paged([]))
    await flushPromises()
    expect(selects(w)[0]!.props('loading')).toBe(false)
    expect(has(w, EMPTY_IDS.dispatch)).toBe(true)
    expect(has(w, ERROR_IDS.dispatch)).toBe(false)
  })

  it('承認ダイアログの大会: 取得中と0件を区別する', async () => {
    const w = await mountPage()
    const response = deferred()
    api.getTournaments.mockImplementationOnce(() => response.promise)
    await openApproveDialog(w)
    expect(selects(w)[0]!.props('loading')).toBe(true)
    expect(has(w, EMPTY_IDS.approve)).toBe(false)

    response.resolve(paged([named(4, 'CANCELLED')]))
    await flushPromises()
    expect(has(w, EMPTY_IDS.approve)).toBe(true)
  })

  it('承認ダイアログの部: 未選択では何も出さず、取得中と0件を区別する', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    expect(has(w, EMPTY_IDS.divisions)).toBe(false)
    const response = deferred()
    api.getDivisions.mockImplementationOnce(() => response.promise)
    await chooseApproveTournament(w, 1)
    expect(selects(w)[1]!.props('loading')).toBe(true)
    expect(has(w, EMPTY_IDS.divisions)).toBe(false)

    response.resolve({ data: [] })
    await flushPromises()
    expect(has(w, EMPTY_IDS.divisions)).toBe(true)
  })
})

describe('古い応答は新しい状態を上書きしない', () => {
  it.each(['成功', '失敗'] as const)('開き直す前の大会の応答が遅れて%sしても無視する', async (outcome) => {
    const w = await mountPage()
    const old = deferred()
    api.getTournaments.mockImplementationOnce(() => old.promise)
    await openApproveDialog(w)
    await closeDialog(w)
    await buttons(w, 'pi-check')[0]!.trigger('click')
    await flushPromises()
    if (outcome === '成功') old.resolve(paged([named(9)]))
    else old.reject()
    await flushPromises()

    expect(optionTexts(w)).toEqual(['春季リーグ', '#2', '来季リーグ'])
    expect(has(w, ERROR_IDS.approve)).toBe(false)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('開き直す前の部の応答が遅れて届いても表示しない', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    const old = deferred()
    api.getDivisions.mockImplementationOnce(() => old.promise)
    await chooseApproveTournament(w, 1)
    await closeDialog(w)
    await buttons(w, 'pi-check')[0]!.trigger('click')
    await flushPromises()
    old.resolve({ data: [{ id: 999, name: '旧' }] })
    await flushPromises()

    expect(optionTexts(w, 1)).toEqual([])
    expect(selects(w)[1]!.props('loading')).toBe(false)
  })

  it('同じ大会に戻したとき、最初の要求の失敗が後から届いても無視する', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    const old = deferred()
    api.getDivisions.mockImplementationOnce(() => old.promise)
    await chooseApproveTournament(w, 1)
    await chooseApproveTournament(w, 3)
    await chooseApproveTournament(w, 1)
    old.reject()
    await flushPromises()

    expect(optionTexts(w, 1)).toEqual(['1部'])
    expect(has(w, ERROR_IDS.divisions)).toBe(false)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('再試行を続けて呼んでも、最後の応答だけを反映する', async () => {
    api.getTournaments.mockRejectedValueOnce(new Error('x'))
    const w = await mountPage()
    notify.error.mockClear()
    const first = deferred()
    api.getTournaments.mockImplementationOnce(() => first.promise)
    const errorState = w.findComponent({ name: 'DashboardErrorState' })
    expect(errorState.exists()).toBe(true)
    errorState.vm.$emit('retry')
    errorState.vm.$emit('retry')
    await flushPromises()
    first.reject()
    await flushPromises()

    expect(optionTexts(w)).toEqual(['春季リーグ', '#2'])
    expect(has(w, ERROR_IDS.dispatch)).toBe(false)
    expect(notify.error).not.toHaveBeenCalled()
  })
})

const spinning = (w: Wrapper) => w.find('i.pi-spinner.text-xl').exists()

describe('候補の応答順（A→B→A と素早く切り替える）', () => {
  const stale = { data: [candidate(99, 'PROMOTION')] }
  const fresh = (i: number) => ({ data: i === 0 ? candidates.PROMOTION : candidates.RELEGATION })

  /** 1回の取得は昇格・降格の2要求。返す配列は [A(1回目), B, A(2回目)] の順の組。 */
  async function switchABA() {
    const w = await mountPage()
    const requests: ReturnType<typeof deferred>[] = []
    api.getCandidates.mockImplementation(() => {
      const d = deferred()
      requests.push(d)
      return d.promise
    })
    await selectTournament(w, 1)
    await selectTournament(w, 2)
    await selectTournament(w, 1)
    return { w, oldA: requests.slice(0, 2), latest: requests.slice(4, 6) }
  }
  async function succeed(pair: ReturnType<typeof deferred>[], value: (i: number) => unknown) {
    pair.forEach((d, i) => d.resolve(value(i)))
    await flushPromises()
  }
  async function fail(pair: ReturnType<typeof deferred>[]) {
    pair.forEach(d => d.reject())
    await flushPromises()
  }

  it('最初の A の成功が後から届いても、最新の一覧を上書きしない', async () => {
    const { w, oldA, latest } = await switchABA()
    await succeed(latest, fresh)
    await succeed(oldA, () => stale)

    expect(boxes(w)).toHaveLength(4)
    expect(w.text()).not.toContain('#99')
  })

  it('最初の A の失敗が後から届いても、エラーにも通知にもしない', async () => {
    const { w, oldA, latest } = await switchABA()
    await succeed(latest, fresh)
    await fail(oldA)

    expect(has(w, 'league-transfer-candidates-error-state')).toBe(false)
    expect(notify.error).not.toHaveBeenCalled()
    expect(boxes(w)).toHaveLength(4)
  })

  it.each(['成功', '失敗'])('最初の A の%sが先に届いても、最新の応答までは読み込み中のまま', async (result) => {
    const { w, oldA, latest } = await switchABA()
    if (result === '成功') await succeed(oldA, () => stale)
    else await fail(oldA)

    expect(spinning(w)).toBe(true)
    expect(notify.error).not.toHaveBeenCalled()

    await succeed(latest, fresh)
    expect(spinning(w)).toBe(false)
    expect(boxes(w)).toHaveLength(4)
  })

  it('大会未選択に戻したら読み込み中を解除し、古い応答を反映しない', async () => {
    const { w, latest } = await switchABA()
    selects(w)[0]!.vm.$emit('update:modelValue', null)
    await flushPromises()
    expect(spinning(w)).toBe(false)

    await fail(latest)
    expect(spinning(w)).toBe(false)
    expect(boxes(w)).toHaveLength(0)
    expect(notify.error).not.toHaveBeenCalled()
  })
})

describe('受信箱の再取得の応答順（2件を並行して却下する）', () => {
  const second = { ...pending, id: 'tr-2', teamId: 31 }
  const declinedFirst = { ...pending, status: 'DECLINED' }
  /** 1件目の却下後の一覧（2件目はまだ審査中） */
  const afterFirst = { data: [declinedFirst, second] }
  const afterBoth = { data: [declinedFirst, { ...second, status: 'DECLINED' }] }

  async function declineBoth() {
    api.getInboundTransfers.mockResolvedValue({ data: [pending, second] })
    const w = await mountPage()
    await w.findAll('button')[1]!.trigger('click')
    const older = deferred()
    const latest = deferred()
    api.getInboundTransfers
      .mockImplementationOnce(() => older.promise)
      .mockImplementationOnce(() => latest.promise)
    const [first, other] = buttons(w, 'pi-times')
    await first!.trigger('click')
    await other!.trigger('click')
    await flushPromises()
    expect(api.getInboundTransfers).toHaveBeenCalledTimes(3)
    return { w, older, latest }
  }
  const errorShown = (w: Wrapper) => has(w, 'league-transfer-inbound-error-state')

  it('古い再取得の成功が後から届いても、却下済みを審査中に戻さない', async () => {
    const { w, older, latest } = await declineBoth()
    latest.resolve(afterBoth)
    await flushPromises()
    older.resolve(afterFirst)
    await flushPromises()

    expect(buttons(w, 'pi-times')).toHaveLength(0)
  })

  it('古い再取得の失敗が後から届いても、エラーにも通知にもしない', async () => {
    const { w, older, latest } = await declineBoth()
    latest.resolve(afterBoth)
    await flushPromises()
    older.reject()
    await flushPromises()

    expect(errorShown(w)).toBe(false)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('最新の再取得が失敗した後に古い成功が届いても、エラー状態のまま', async () => {
    const { w, older, latest } = await declineBoth()
    latest.reject()
    await flushPromises()
    older.resolve(afterFirst)
    await flushPromises()

    expect(errorShown(w)).toBe(true)
    // タブの審査中件数にも古い一覧を出さない
    expect(w.find('.bg-red-500').exists()).toBe(false)
  })

  it.each(['成功', '失敗'])('古い再取得の%sが先に届いても、最新の応答までは読み込み中のまま', async (result) => {
    const { w, older, latest } = await declineBoth()
    if (result === '成功') older.resolve(afterFirst)
    else older.reject()
    await flushPromises()

    expect(spinning(w)).toBe(true)
    expect(notify.error).not.toHaveBeenCalled()

    latest.resolve(afterBoth)
    await flushPromises()
    expect(spinning(w)).toBe(false)
    expect(buttons(w, 'pi-times')).toHaveLength(0)
  })
})

describe('古くなった大会の取得は次のページを取らない', () => {
  const firstPage = () => paged([named(1)], 0, 3)
  type Loaders = { loadTournaments: () => Promise<void>, loadApproveTournaments: () => Promise<void> }
  const loaders = (w: Wrapper) => w.vm as unknown as Loaders
  const requestedPages = () => api.getTournaments.mock.calls.map(c => (c[1] as { page: number }).page)

  /** 次の大会の要求を保留し、呼び出し記録を空にする。 */
  function holdNextPage() {
    api.getTournaments.mockClear()
    const response = deferred()
    api.getTournaments.mockImplementationOnce(() => response.promise)
    return response
  }

  it('送り出しタブ: 取得し直すと、古い要求は続きを取らない', async () => {
    const w = await mountPage()
    const old = holdNextPage()
    void loaders(w).loadTournaments()
    void loaders(w).loadTournaments()
    await flushPromises()
    old.resolve(firstPage())
    await flushPromises()

    expect(requestedPages()).toEqual([0, 0])
    expect(optionTexts(w)).toEqual(['春季リーグ', '#2'])
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('送り出しタブ: 画面を離れたら続きを取らない', async () => {
    const response = deferred()
    api.getTournaments.mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    w.unmount()
    response.resolve(firstPage())
    await flushPromises()

    expect(requestedPages()).toEqual([0])
    expect(notify.error).not.toHaveBeenCalled()
  })

  it.each([
    ['閉じる', async (w: Wrapper) => { await closeDialog(w) }, [0]],
    ['開き直す', async (w: Wrapper) => {
      await closeDialog(w)
      await buttons(w, 'pi-check')[0]!.trigger('click')
    }, [0, 0]],
    ['取得し直す', async (w: Wrapper) => { void loaders(w).loadApproveTournaments() }, [0, 0]],
    ['画面を離れる', async (w: Wrapper) => { w.unmount() }, [0]],
  ] as const)('承認ダイアログ: %sと、古い要求は続きを取らない', async (_name, leave, expected) => {
    const w = await mountPage()
    const old = holdNextPage()
    await openApproveDialog(w)
    await leave(w)
    await flushPromises()
    old.resolve(firstPage())
    await flushPromises()

    expect(requestedPages()).toEqual(expected)
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('承認ダイアログ: 2ページ目の取得中に閉じたら3ページ目を取らない', async () => {
    const w = await mountPage()
    api.getTournaments.mockClear()
    const second = deferred()
    api.getTournaments
      .mockImplementationOnce(async () => firstPage())
      .mockImplementationOnce(() => second.promise)
    await openApproveDialog(w)
    await closeDialog(w)
    second.resolve(paged([named(2)], 1, 3))
    await flushPromises()

    expect(requestedPages()).toEqual([0, 1])
  })
})

describe('送信中に閉じたダイアログの応答は、開き直したダイアログに影響しない', () => {
  const second = { ...pending, id: 'tr-2', teamId: 31 }
  const cases = [
    { action: 'promote', handler: 'doPromote', icon: 'pi-arrow-up', box: 0, dialog: 0 },
    { action: 'relegate', handler: 'doRelegate', icon: 'pi-arrow-down', box: 2, dialog: 1 },
    { action: 'approve', handler: 'doApprove', icon: 'pi-check', box: null, dialog: 2 },
  ] as const
  type Case = (typeof cases)[number]

  const isOpen = (w: Wrapper, c: Case) => w.findAllComponents(stubs.Dialog)[c.dialog]!.props('visible')
  // 送信中はアイコンが回転表示に替わるため、ダイアログ内の位置（キャンセル・確定の順）で引く
  const dialogButton = (w: Wrapper, c: Case, index: 0 | 1) =>
    w.findAllComponents(stubs.Dialog)[c.dialog]!.findAll('button')[index]!
  const confirmButton = (w: Wrapper, c: Case) => dialogButton(w, c, 1)
  const invoke = (w: Wrapper, c: Case) =>
    (w.vm as unknown as Record<Case['handler'], () => Promise<void>>)[c.handler]()

  /** ダイアログを開いて入力を済ませる。承認は row 番目の移籍。 */
  async function open(w: Wrapper, c: Case, row = 0) {
    await buttons(w, c.icon)[c.box === null ? row : 0]!.trigger('click')
    await flushPromises()
    if (c.box === null) {
      await chooseApproveTournament(w, 1)
      await chooseDivision(w, 100)
    }
  }
  async function cancel(w: Wrapper, c: Case) {
    await dialogButton(w, c, 0).trigger('click')
    await flushPromises()
  }
  /** 送信を保留したままダイアログを閉じる。 */
  async function sendAndClose(c: Case) {
    api.getInboundTransfers.mockResolvedValue({ data: [pending, second] })
    const response = deferred()
    api[c.action].mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    if (c.box === null) {
      await w.findAll('button')[1]!.trigger('click')
    } else {
      await selectTournament(w, 1)
      await boxes(w)[c.box]!.trigger('change')
    }
    await open(w, c)
    await confirmButton(w, c).trigger('click')
    await cancel(w, c)
    expect(isOpen(w, c)).toBe(false)
    return { w, response }
  }

  it.each(cases)('$action: 前の送信が成功しても、開き直したダイアログは閉じない', async (c) => {
    const { w, response } = await sendAndClose(c)
    await open(w, c, 1)
    const reloads = api.getInboundTransfers.mock.calls.length
    response.resolve({ data: [] })
    await flushPromises()

    expect(isOpen(w, c)).toBe(true)
    expect(notify.success).toHaveBeenCalledWith(`tournament.transfer.${c.action}_success`)
    expect(api.getInboundTransfers.mock.calls.length).toBe(reloads + 1)
  })

  it.each(cases)('$action: 閉じたままでも、成功の通知と再取得をする', async (c) => {
    const { w, response } = await sendAndClose(c)
    const reloads = api.getInboundTransfers.mock.calls.length
    response.resolve({ data: [] })
    await flushPromises()

    expect(isOpen(w, c)).toBe(false)
    expect(notify.success).toHaveBeenCalledTimes(1)
    expect(api.getInboundTransfers.mock.calls.length).toBe(reloads + 1)
  })

  it.each(cases)('$action: 前の送信中は開き直しても送れず、失敗したら送れる', async (c) => {
    const { w, response } = await sendAndClose(c)
    await open(w, c, 1)
    expect(confirmButton(w, c).attributes('disabled')).toBeDefined()
    await invoke(w, c)
    expect(api[c.action]).toHaveBeenCalledTimes(1)

    response.reject()
    await flushPromises()
    expect(notify.error).toHaveBeenCalledWith(`tournament.transfer.${c.action}_error`)
    expect(isOpen(w, c)).toBe(true)
    expect(confirmButton(w, c).attributes('disabled')).toBeUndefined()
    await confirmButton(w, c).trigger('click')
    await flushPromises()
    expect(api[c.action]).toHaveBeenCalledTimes(2)
    expect(isOpen(w, c)).toBe(false)
  })

  it('approve: 前の送信が成功したら、開き直した別の移籍をそのまま承認できる', async () => {
    const c = cases[2]
    const { w, response } = await sendAndClose(c)
    await open(w, c, 1)
    response.resolve({ data: [] })
    await flushPromises()
    expect(confirmButton(w, c).attributes('disabled')).toBeUndefined()
    await confirmButton(w, c).trigger('click')
    await flushPromises()

    expect(api.approve.mock.calls).toEqual([[1, 100, 'tr-1'], [1, 100, 'tr-2']])
    expect(isOpen(w, c)).toBe(false)
  })

  it('approve: 同じ移籍を開き直しても、承認が済んだ後は再送しない', async () => {
    const c = cases[2]
    const { w, response } = await sendAndClose(c)
    await open(w, c, 0)
    response.resolve({ data: [] })
    await flushPromises()
    expect(confirmButton(w, c).attributes('disabled')).toBeDefined()
    await invoke(w, c)

    expect(api.approve).toHaveBeenCalledTimes(1)
  })

  it.each(cases.slice(0, 2))('$action: 前の送信が成功すると選択が消えるので、開き直した確定ボタンは押せない', async (c) => {
    const { w, response } = await sendAndClose(c)
    await open(w, c)
    response.resolve({ data: [] })
    await flushPromises()

    expect(confirmButton(w, c).attributes('disabled')).toBeDefined()
    await invoke(w, c)
    expect(api[c.action]).toHaveBeenCalledTimes(1)
  })
})

describe('送り出しの成功は、送信した大会・方向・チームの選択だけを外す', () => {
  // boxes の並びは 昇格(10, 11) → 降格(10, 20)。box は送るチーム、sibling は同じ方向の別チーム
  const cases = [
    { action: 'promote', icon: 'pi-arrow-up', dialog: 0, direction: 'PROMOTION', box: 1, sent: 11, sibling: 0, siblingId: 10, otherBox: 3, otherIcon: 'pi-arrow-down', otherDialog: 1, otherAction: 'relegate', otherId: 20 },
    { action: 'relegate', icon: 'pi-arrow-down', dialog: 1, direction: 'RELEGATION', box: 3, sent: 20, sibling: 2, siblingId: 10, otherBox: 1, otherIcon: 'pi-arrow-up', otherDialog: 0, otherAction: 'promote', otherId: 11 },
  ] as const
  type Case = (typeof cases)[number]

  const dialogButton = (w: Wrapper, dialog: number, index: 0 | 1) =>
    w.findAllComponents(stubs.Dialog)[dialog]!.findAll('button')[index]!
  const isOpen = (w: Wrapper, dialog: number) => w.findAllComponents(stubs.Dialog)[dialog]!.props('visible')
  const checked = (w: Wrapper) => boxes(w).map(b => b.element.checked)
  const only = (...indexes: number[]) => [0, 1, 2, 3].map(i => indexes.includes(i))

  async function openDialog(w: Wrapper, icon: string) {
    await buttons(w, icon)[0]!.trigger('click')
    await flushPromises()
  }
  /** 大会1で1チームを送り、応答を保留したままダイアログを閉じる。 */
  async function sendAndClose(c: Case, preselect: number[] = []) {
    const response = deferred()
    api[c.action].mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    await selectTournament(w, 1)
    for (const i of [c.box, ...preselect]) await boxes(w)[i]!.trigger('change')
    await openDialog(w, c.icon)
    await dialogButton(w, c.dialog, 1).trigger('click')
    await dialogButton(w, c.dialog, 0).trigger('click')
    await flushPromises()
    return { w, response }
  }
  async function succeed(response: ReturnType<typeof deferred>) {
    response.resolve({ data: [] })
    await flushPromises()
  }

  it.each(cases)('$action: 別の大会に移っていたら、選択も確認ダイアログも候補も触らない', async (c) => {
    const { w, response } = await sendAndClose(c)
    await selectTournament(w, 2)
    await boxes(w)[c.box]!.trigger('change')
    await openDialog(w, c.icon)
    const reloads = api.getCandidates.mock.calls.length
    await succeed(response)

    expect(checked(w)).toEqual(only(c.box))
    expect(api.getCandidates.mock.calls.length).toBe(reloads)
    expect(isOpen(w, c.dialog)).toBe(true)
    expect(dialogButton(w, c.dialog, 1).attributes('disabled')).toBeUndefined()
    expect(notify.success).toHaveBeenCalledWith(`tournament.transfer.${c.action}_success`)
  })

  it.each(cases)('$action: 同じ大会の反対方向の選択と確認ダイアログは残る', async (c) => {
    const { w, response } = await sendAndClose(c)
    await boxes(w)[c.otherBox]!.trigger('change')
    await openDialog(w, c.otherIcon)
    await succeed(response)

    expect(checked(w)).toEqual(only(c.otherBox))
    expect(isOpen(w, c.otherDialog)).toBe(true)
    await dialogButton(w, c.otherDialog, 1).trigger('click')
    await flushPromises()
    expect(api[c.otherAction]).toHaveBeenCalledWith(1, expect.objectContaining({ teamIds: [c.otherId] }))
  })

  it.each(cases)('$action: 同じ方向でも、送っていないチームの選択は残る', async (c) => {
    const { w, response } = await sendAndClose(c)
    await boxes(w)[c.sibling]!.trigger('change')
    await succeed(response)

    expect(checked(w)).toEqual(only(c.sibling))
    // 送信した内容は、送信中の選択の変更に影響されない
    expect(api[c.action].mock.calls[0]![1].teamIds).toEqual([c.sent])
    await openDialog(w, c.icon)
    await dialogButton(w, c.dialog, 1).trigger('click')
    await flushPromises()
    expect(api[c.action].mock.calls[1]![1].teamIds).toEqual([c.siblingId])
  })

  it.each(cases)('$action: 再取得の読み込み中も、確認ダイアログの選択は壊れない', async (c) => {
    const { w, response } = await sendAndClose(c)
    await boxes(w)[c.otherBox]!.trigger('change')
    await openDialog(w, c.otherIcon)
    const reload = deferred()
    api.getCandidates.mockImplementation(async (_tId: number, direction: 'PROMOTION' | 'RELEGATION') => {
      await reload.promise
      return { data: candidates[direction] }
    })
    await succeed(response)

    expect(spinning(w)).toBe(true)
    expect(dialogButton(w, c.otherDialog, 1).attributes('disabled')).toBeUndefined()
    reload.resolve(null)
    await flushPromises()
    expect(checked(w)).toEqual(only(c.otherBox))
  })

  it.each(cases)('$action: 再取得で候補から消えたチームは選択に残らない', async (c) => {
    const { w, response } = await sendAndClose(c, [c.otherBox])
    api.getCandidates.mockImplementation(async (_tId: number, direction: 'PROMOTION' | 'RELEGATION') => ({
      data: candidates[direction].filter(x => x.direction === c.direction || x.teamId !== c.otherId),
    }))
    await succeed(response)

    expect(boxes(w)).toHaveLength(3)
    expect(buttons(w, c.otherIcon)[0]!.attributes('disabled')).toBeDefined()
  })

  it.each(cases)('$action: 再取得が失敗したらエラー状態にし、再試行後に見えない選択を残さない', async (c) => {
    const { w, response } = await sendAndClose(c, [c.otherBox])
    api.getCandidates.mockRejectedValueOnce(new Error('x'))
    await succeed(response)

    expect(has(w, 'league-transfer-candidates-error-state')).toBe(true)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.candidates_load_error')
    await retry(w, 'league-transfer-candidates-error-state')
    expect(checked(w)).toEqual(only())
  })
})

describe('画面を離れた後の応答', () => {
  it('部の取得が離脱後に失敗しても通知しない', async () => {
    const w = await mountPage()
    await openApproveDialog(w)
    const response = deferred()
    api.getDivisions.mockImplementationOnce(() => response.promise)
    await chooseApproveTournament(w, 1)
    w.unmount()
    response.reject()
    await flushPromises()

    expect(notify.error).not.toHaveBeenCalled()
  })

  it('候補の取得が離脱後に失敗しても通知しない', async () => {
    const w = await mountPage()
    const response = deferred()
    api.getCandidates.mockImplementation(() => response.promise)
    await selectTournament(w, 1)
    w.unmount()
    response.reject()
    await flushPromises()

    expect(notify.error).not.toHaveBeenCalled()
  })

  it('受信箱の取得が離脱後に失敗しても通知しない', async () => {
    const response = deferred()
    api.getInboundTransfers.mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    w.unmount()
    response.reject()
    await flushPromises()

    expect(notify.error).not.toHaveBeenCalled()
  })

  type Actions = { doCancel: (transfer: typeof pending) => Promise<void> }
  const operations: [string, (w: Wrapper) => Promise<void>][] = [
    ['promote', async (w) => {
      await selectTournament(w, 1)
      await boxes(w)[1]!.trigger('change')
      await sendVia(w, 'pi-arrow-up')
    }],
    ['relegate', async (w) => {
      await selectTournament(w, 1)
      await boxes(w)[3]!.trigger('change')
      await sendVia(w, 'pi-arrow-down')
    }],
    ['approve', async (w) => {
      await openApproveDialog(w)
      await chooseApproveTournament(w, 1)
      await chooseDivision(w, 100)
      await buttons(w, 'pi-check').at(-1)!.trigger('click')
    }],
    ['decline', async (w) => {
      await w.findAll('button')[1]!.trigger('click')
      await buttons(w, 'pi-times')[0]!.trigger('click')
    }],
    ['cancel', async (w) => {
      void (w.vm as unknown as Actions).doCancel(pending)
    }],
  ]

  it.each(operations)('%s: 離脱後に成功したら結果は通知し、再取得はしない', async (action, start) => {
    const response = deferred()
    const request = api[action as 'promote' | 'relegate' | 'approve' | 'decline' | 'cancel']
    request.mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    await start(w)
    await flushPromises()
    expect(request).toHaveBeenCalledTimes(1)
    w.unmount()
    api.getCandidates.mockClear()
    api.getInboundTransfers.mockClear()
    api.getCandidates.mockRejectedValue(new Error('x'))
    api.getInboundTransfers.mockRejectedValue(new Error('x'))
    response.resolve({ data: [] })
    await flushPromises()

    expect(notify.success).toHaveBeenCalledWith(`tournament.transfer.${action}_success`)
    expect(api.getCandidates).not.toHaveBeenCalled()
    expect(api.getInboundTransfers).not.toHaveBeenCalled()
    expect(notify.error).not.toHaveBeenCalled()
  })
})

describe('受信箱の 403/404 は「見つかりません」へ寄せる', () => {
  const httpError = (statusCode: number) => Object.assign(new Error('x'), { statusCode })
  const denied = () => useScopeNotFound().notFound.value
  const inboundError = 'league-transfer-inbound-error-state'
  beforeEach(() => useScopeNotFound().reset())

  async function openInboundTab(w: Wrapper) {
    await w.findAll('button')[1]!.trigger('click')
  }

  it.each([403, 404])('受信箱が %i なら拒否表示を立て、通知もエラー状態も出さない', async (status) => {
    api.getInboundTransfers.mockRejectedValue(httpError(status))
    const w = await mountPage()
    await openInboundTab(w)

    expect(denied()).toBe(true)
    expect(notify.error).not.toHaveBeenCalled()
    expect(has(w, inboundError)).toBe(false)
  })

  it.each([['4xx', httpError(400)], ['通信断', new Error('x')]])('受信箱の%sは通知とエラー状態を出す', async (_name, error) => {
    api.getInboundTransfers.mockRejectedValue(error)
    const w = await mountPage()
    await openInboundTab(w)

    expect(denied()).toBe(false)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.inbound_load_error')
    expect(has(w, inboundError)).toBe(true)
  })

  it('画面を離れた後に届いた受信箱の 403 では拒否表示を立てない', async () => {
    const response = deferred()
    api.getInboundTransfers.mockImplementationOnce(() => response.promise)
    const w = await mountPage()
    w.unmount()
    response.reject(httpError(403))
    await flushPromises()

    expect(denied()).toBe(false)
  })

  it('古い世代の受信箱の 403 では拒否表示を立てない', async () => {
    const old = deferred()
    api.getInboundTransfers.mockImplementationOnce(() => old.promise)
    const w = await mountPage()
    await (w.vm as unknown as { loadInbound: () => Promise<void> }).loadInbound()
    old.reject(httpError(403))
    await flushPromises()

    expect(denied()).toBe(false)
  })

  it('特定の大会の候補・部の 404 では画面全体を置き換えない', async () => {
    api.getCandidates.mockRejectedValue(httpError(404))
    api.getDivisions.mockRejectedValue(httpError(404))
    const w = await mountPage()
    await selectTournament(w, 1)
    await openApproveDialog(w)
    await chooseApproveTournament(w, 1)

    expect(denied()).toBe(false)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.candidates_load_error')
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.divisions_load_error')
  })

  it.each([403, 404])('操作の %i は失敗通知のまま', async (status) => {
    api.decline.mockRejectedValue(httpError(status))
    const w = await mountPage()
    await openInboundTab(w)
    await buttons(w, 'pi-times')[0]!.trigger('click')
    await flushPromises()

    expect(denied()).toBe(false)
    expect(notify.error).toHaveBeenCalledWith('tournament.transfer.decline_error')
  })
})

describe('同じ移籍の承認・却下・取消は同時に送らない', () => {
  const other = { ...pending, id: 'tr-2', teamId: 31 }
  type Handlers = {
    doApprove: () => Promise<void>
    doDecline: (t: typeof pending) => Promise<void>
    doCancel: (t: typeof pending) => Promise<void>
  }
  const handlers = (w: Wrapper) => w.vm as unknown as Handlers
  const approveDialog = (w: Wrapper) => w.findAllComponents(stubs.Dialog)[2]!
  /** ダイアログの確定ボタン（送信中はアイコンが替わるため位置で引く）。 */
  const confirm = (w: Wrapper) => approveDialog(w).findAll('button')[1]!
  /** 受信箱の行のボタン。送信中はアイコンが替わるため、行内の位置（承認・却下の順）で引く。 */
  const rowButtons = (w: Wrapper, action: 'approve' | 'decline') =>
    w.findAll('div.p-4.border').map(row => row.findAll('button')[action === 'approve' ? 0 : 1]!)
  const disabled = (w: Wrapper, action: 'approve' | 'decline') =>
    rowButtons(w, action).map(b => b.attributes('disabled') !== undefined)

  async function openInbound() {
    api.getInboundTransfers.mockResolvedValue({ data: [pending, other] })
    const w = await mountPage()
    await w.findAll('button')[1]!.trigger('click')
    return w
  }
  async function openDialog(w: Wrapper, row = 0) {
    await rowButtons(w, 'approve')[row]!.trigger('click')
    await flushPromises()
    await chooseApproveTournament(w, 1)
    await chooseDivision(w, 100)
  }
  async function closeApprove(w: Wrapper) {
    await approveDialog(w).findAll('button')[0]!.trigger('click')
    await flushPromises()
  }

  it.each(['decline', 'cancel'] as const)('%s の応答待ち中は同じ移籍を承認できず、失敗後は承認できる', async (action) => {
    const w = await openInbound()
    await openDialog(w)
    const response = deferred()
    api[action].mockImplementationOnce(() => response.promise)
    void handlers(w)[action === 'decline' ? 'doDecline' : 'doCancel'](pending)
    await flushPromises()

    expect(disabled(w, 'approve')).toEqual([true, false])
    expect(confirm(w).attributes('disabled')).toBeDefined()
    await handlers(w).doApprove()
    expect(api.approve).not.toHaveBeenCalled()

    response.reject()
    await flushPromises()
    expect(disabled(w, 'approve')).toEqual([false, false])
    await confirm(w).trigger('click')
    await flushPromises()
    expect(api.approve).toHaveBeenCalledTimes(1)
  })

  it('承認の送信中はダイアログを閉じても同じ移籍を却下・取消できず、失敗後は却下できる', async () => {
    const w = await openInbound()
    await openDialog(w)
    const response = deferred()
    api.approve.mockImplementationOnce(() => response.promise)
    await confirm(w).trigger('click')
    await closeApprove(w)

    expect(disabled(w, 'decline')).toEqual([true, false])
    await handlers(w).doDecline(pending)
    await handlers(w).doCancel(pending)
    expect(api.decline).not.toHaveBeenCalled()
    expect(api.cancel).not.toHaveBeenCalled()

    response.reject()
    await flushPromises()
    expect(disabled(w, 'decline')).toEqual([false, false])
    await handlers(w).doDecline(pending)
    expect(api.decline).toHaveBeenCalledTimes(1)
  })

  it('承認の送信中も、別の移籍は却下できる', async () => {
    const w = await openInbound()
    await openDialog(w)
    api.approve.mockImplementationOnce(() => deferred().promise)
    await confirm(w).trigger('click')
    await closeApprove(w)
    await rowButtons(w, 'decline')[1]!.trigger('click')
    await flushPromises()

    expect(api.decline.mock.calls).toEqual([['tr-2']])
  })

  it('却下の応答待ち中も、別の移籍は承認できる', async () => {
    const w = await openInbound()
    api.decline.mockImplementationOnce(() => deferred().promise)
    await rowButtons(w, 'decline')[0]!.trigger('click')
    await openDialog(w, 1)
    await confirm(w).trigger('click')
    await flushPromises()

    expect(api.approve.mock.calls).toEqual([[1, 100, 'tr-2']])
  })

  it.each(['approve', 'decline', 'cancel'] as const)('%s の成功後は、受信箱の再取得の前後とも送れない', async (action) => {
    const w = await openInbound()
    await openDialog(w)
    const reload = deferred()
    api.getInboundTransfers.mockImplementationOnce(() => reload.promise)
    const run = () => action === 'approve'
      ? handlers(w).doApprove()
      : handlers(w)[action === 'decline' ? 'doDecline' : 'doCancel'](pending)
    void run()
    await flushPromises()
    const sendAll = async () => {
      await handlers(w).doDecline(pending)
      await handlers(w).doCancel(pending)
      // 承認のダイアログが開いていれば、そこからの送信も確かめる
      await handlers(w).doApprove()
      await flushPromises()
    }
    const calls = () => api.approve.mock.calls.length + api.decline.mock.calls.length + api.cancel.mock.calls.length
    await sendAll()
    expect(calls()).toBe(1)

    // 再取得が古い一覧を返しても、済んだ移籍は押せないまま
    reload.resolve({ data: [pending, other] })
    await flushPromises()
    expect(disabled(w, 'approve')).toEqual([true, false])
    expect(disabled(w, 'decline')).toEqual([true, false])
    await sendAll()
    expect(calls()).toBe(1)
  })
})

describe('タップ領域（規約 §3b）', () => {
  it('タブと大会の選択欄は 44px 以上', async () => {
    const w = await mountPage()
    expect(w.findAll('button').slice(0, 2).map(b => b.classes().includes('min-h-11'))).toEqual([true, true])
    expect(selects(w)[0]!.classes()).toContain('min-h-11')
  })

  it('候補は行全体がチェックボックスのラベルで、44px 以上', async () => {
    const w = await mountSuspended(LeagueTransfersPage, { global: { stubs: { ...stubs, Checkbox: false } } })
    await flushPromises()
    await selectTournament(w, 1)
    const rows = w.findAll('label').filter(l => l.find('input[type="checkbox"]').exists())

    expect(rows).toHaveLength(4)
    for (const row of rows) {
      expect(row.classes()).toContain('min-h-11')
      expect(row.attributes('for')).toBe(row.find('input[type="checkbox"]').attributes('id'))
    }
    // 同じチームが両方向に居ても id は重ならない
    expect(new Set(rows.map(r => r.attributes('for'))).size).toBe(4)
  })
})
