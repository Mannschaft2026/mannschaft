// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, inject, provide, reactive, ref, toRef, type Ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import AllocationsPage from './allocations.vue'

/**
 * CMP-260910-1602: 保存 API の失敗時、BE が返した理由を握りつぶさず画面（トースト＋ダイアログ）へ渡す。
 */
const api = vi.hoisted(() => ({
  listAllocations: vi.fn(),
  createAllocation: vi.fn(),
  updateAllocation: vi.fn(),
  deleteAllocation: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
/** 組織の切替を再現するために、ストアは書き換えられる形で持つ。 */
const scope = vi.hoisted(() => ({ store: null as null | { current: { type: string, id: string } } }))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('~/composables/shift/useShiftBudgetAdminAccess', () => ({
  useShiftBudgetAdminAccess: () => ({ canManageBudget: ref(true), canViewBudget: ref(true), ensureLoaded: vi.fn() }),
}))
mockNuxtImport('useRoute', () => () => ({ query: {} }))
scope.store = reactive({ current: { type: 'organization', id: '10' } })
mockNuxtImport('useScopeStore', () => () => scope.store)
mockNuxtImport('useNotification', () => () => notify)
// 入口ガードは別の番人（admin-pages-guard.spec.ts / useShiftBudgetViewGuard.spec.ts）で検査する。ここでは通した状態にする。
vi.mock('~/composables/shift/useShiftBudgetViewGuard', async () => {
  const { ref } = await import('vue')
  return { useShiftBudgetViewGuard: () => ({ ready: ref(true) }) }
})
mockNuxtImport('useShiftBudgetApi', () => () => api)

const Modal = defineComponent({
  name: 'AllocationFormModal',
  props: { visible: Boolean, allocation: null, fieldErrors: null, formError: null },
  emits: ['update:visible', 'submit-create', 'submit-update'],
  setup(p, { emit }) {
    return () => h('button', {
      'data-test': 'modal',
      'data-form-error': p.formError ?? '',
      'data-field-errors': JSON.stringify(p.fieldErrors ?? {}),
      onClick: () => emit('submit-create', {}),
    })
  },
})

function mountPage() {
  return mount(AllocationsPage, {
    global: {
      stubs: {
        AllocationFormModal: Modal,
        PageHeader: true,
        PageLoading: true,
        Message: true,
        DataTable: true,
        Column: true,
        Dialog: true,
        Button: true,
        ConsumptionRateBadge: true,
        // 確定済み消化ダイアログは子部品の spec（ConfirmedConsumptionsDialog.spec.ts）で検査する。ここではページ側だけを見る
        ConfirmedConsumptionsDialog: true,
      },
    },
  })
}

describe('予算割当ページ 保存失敗時のエラー表示', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.listAllocations.mockResolvedValue({ items: [], total: 0 })
  })

  it('作成失敗時、BE の message をトーストとダイアログに出し、fieldErrors を渡す', async () => {
    api.createAllocation.mockRejectedValue({
      status: 409,
      data: {
        error: {
          code: 'SHIFT_BUDGET_011',
          message: '同一スコープのシフト予算割当が既に存在します',
          fieldErrors: [{ field: 'periodStart', message: '開始日は必須です' }],
        },
      },
    })
    const wrapper = mountPage()
    await flushPromises()
    await wrapper.find('[data-test="modal"]').trigger('click')
    await flushPromises()
    expect(notify.error).toHaveBeenCalledWith('同一スコープのシフト予算割当が既に存在します')
    const modal = wrapper.find('[data-test="modal"]')
    expect(modal.attributes('data-form-error')).toBe('同一スコープのシフト予算割当が既に存在します')
    expect(JSON.parse(modal.attributes('data-field-errors')!)).toEqual({ periodStart: '開始日は必須です' })
  })

  it('BE が理由を返さないときだけ汎用文言を出す', async () => {
    api.createAllocation.mockRejectedValue(new Error('network'))
    const wrapper = mountPage()
    await flushPromises()
    await wrapper.find('[data-test="modal"]').trigger('click')
    await flushPromises()
    expect(notify.error).toHaveBeenCalledWith('shiftBudget.allocation.createError')
  })
})

/** 行と操作列を実際に描く DataTable / Column の代役。ページ送りの属性とイベントも見る。 */
const DataTableStub = defineComponent({
  name: 'DataTable',
  props: { value: { type: Array, default: () => [] }, paginator: Boolean, first: Number, rows: Number, totalRecords: Number },
  emits: ['page'],
  setup(p, { slots }) {
    provide('rows', toRef(p, 'value'))
    return () => h('div', { 'data-test': 'table' }, slots.default?.())
  },
})

const ColumnStub = defineComponent({
  name: 'Column',
  setup(_, { slots }) {
    const rows = inject<Ref<unknown[]>>('rows')!
    return () => h('div', rows.value.map(data => h('div', slots.body?.({ data }))))
  },
})

const ButtonStub = defineComponent({
  name: 'Button',
  props: { label: String },
  emits: ['click'],
  setup(p, { emit, attrs }) {
    return () => h('button', {
      'data-testid': attrs['data-testid'],
      'aria-label': attrs['aria-label'],
      onClick: () => emit('click'),
    }, p.label)
  },
})

const DialogStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean },
  setup(p, { slots }) {
    return () => (p.visible ? h('div', { 'data-test': 'dialog' }, [slots.default?.(), slots.footer?.()]) : null)
  },
})

function mountPaged() {
  return mount(AllocationsPage, {
    global: {
      stubs: {
        AllocationFormModal: Modal,
        PageHeader: true,
        PageLoading: true,
        Message: true,
        DataTable: DataTableStub,
        Column: ColumnStub,
        Dialog: DialogStub,
        Button: ButtonStub,
        ConsumptionRateBadge: true,
        ConfirmedConsumptionsDialog: true,
      },
    },
  })
}

/** id が 1..count の割当を持つサーバの代役（ページ単位で返し、total は全件数）。 */
function serveAllocations(count: number) {
  const ids = Array.from({ length: count }, (_, i) => i + 1)
  api.listAllocations.mockImplementation(async (_org: number, page: number, size: number) => ({
    items: ids.slice(page * size, (page + 1) * size).map(id => ({ id, currency: 'JPY' })),
    total: ids.length,
  }))
  api.deleteAllocation.mockImplementation(async (_org: number, id: number) => {
    ids.splice(ids.indexOf(id), 1)
  })
}

async function goToPage(wrapper: ReturnType<typeof mountPaged>, page: number) {
  wrapper.findComponent(DataTableStub).vm.$emit('page', { page, rows: 20 })
  await flushPromises()
}

async function deleteFirstRow(wrapper: ReturnType<typeof mountPaged>) {
  await wrapper.find('[data-test="table"] [aria-label="shiftBudget.allocation.delete"]').trigger('click')
  await wrapper.findAll('[data-test="dialog"] button')
    .find(b => b.text() === 'shiftBudget.allocation.delete')!
    .trigger('click')
  await flushPromises()
}

describe('予算割当ページ ページ送り（CMP-261225-1730）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    scope.store!.current = { type: 'organization', id: '10' }
  })

  it('total が 1ページ分を超えるとページ送りが出て、2ページ目の行の操作が使える', async () => {
    serveAllocations(21)
    const wrapper = mountPaged()
    await flushPromises()
    const table = () => wrapper.findComponent(DataTableStub)
    expect(table().props('paginator')).toBe(true)
    expect(table().props('totalRecords')).toBe(21)

    await goToPage(wrapper, 1)

    expect(api.listAllocations).toHaveBeenLastCalledWith(10, 1, 20)
    expect(table().props('first')).toBe(20)
    expect(wrapper.find('[data-testid="close-corrections-open-21"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="uncounted-shifts-open-21"]').exists()).toBe(true)
    await wrapper.find('[data-test="table"] [aria-label="shiftBudget.allocation.edit"]').trigger('click')
    expect(wrapper.findComponent(Modal).props('allocation')).toMatchObject({ id: 21 })
  })

  it('最後のページの最後の1件を削除したら、前のページへ戻る', async () => {
    serveAllocations(21)
    const wrapper = mountPaged()
    await flushPromises()
    await goToPage(wrapper, 1)

    await deleteFirstRow(wrapper)

    expect(api.deleteAllocation).toHaveBeenCalledWith(10, 21)
    expect(api.listAllocations).toHaveBeenLastCalledWith(10, 0, 20)
    expect(wrapper.find('[data-testid="close-corrections-open-1"]').exists()).toBe(true)
  })

  it('ほかの人の削除でページが何ページ分も消えていたら、残っている最後のページを出す', async () => {
    serveAllocations(65)
    const wrapper = mountPaged()
    await flushPromises()
    serveAllocations(25)

    await goToPage(wrapper, 3)

    expect(api.listAllocations).toHaveBeenLastCalledWith(10, 1, 20)
    expect(wrapper.find('[data-testid="close-corrections-open-25"]').exists()).toBe(true)
  })

  it('組織を切り替えたら、新しい組織は先頭ページから読む', async () => {
    serveAllocations(45)
    const wrapper = mountPaged()
    await flushPromises()
    await goToPage(wrapper, 2)

    scope.store!.current = { type: 'organization', id: '11' }
    await flushPromises()

    expect(api.listAllocations).toHaveBeenLastCalledWith(11, 0, 20)
    expect(wrapper.findComponent(DataTableStub).props('first')).toBe(0)
  })
})

type ListResponse = { items: { id: number, currency: string }[], total: number }

/** 一覧の応答を1件ずつ保留し、テストが返す順を決められるようにする。 */
function holdResponses() {
  const pending: { org: number, page: number, resolve: (res: ListResponse) => void }[] = []
  api.listAllocations.mockImplementation((org: number, page: number) =>
    new Promise<ListResponse>(resolve => pending.push({ org, page, resolve })))
  return pending
}

function rowsFrom(firstId: number, count: number, total: number): ListResponse {
  return { items: Array.from({ length: count }, (_, i) => ({ id: firstId + i, currency: 'JPY' })), total }
}

type PagingVm = { onPage: (event: { page: number, rows: number }) => void }

describe('予算割当ページ 一覧の応答の追い越し（CMP-261225-1730）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    scope.store!.current = { type: 'organization', id: '10' }
  })

  it('組織の切替後に2ページ目へ移ってから、前の組織の範囲外ページの空応答が返っても、新しい組織の2ページ目のまま', async () => {
    const pending = holdResponses()
    const wrapper = mountPaged()
    await flushPromises()
    pending[0]!.resolve(rowsFrom(1001, 20, 45))
    await flushPromises()
    await goToPage(wrapper, 2)

    scope.store!.current = { type: 'organization', id: '11' }
    await flushPromises()
    pending[2]!.resolve(rowsFrom(2001, 20, 30))
    await flushPromises()
    await goToPage(wrapper, 1)
    pending[3]!.resolve(rowsFrom(2021, 10, 30))
    await flushPromises()
    // 新しい組織で2ページ目を出してから返す（先頭ページのままだと、範囲外の読み直しが起きず世代の確認を検査できない）
    pending[1]!.resolve({ items: [], total: 20 })
    await flushPromises()

    expect(pending.map(p => [p.org, p.page])).toEqual([[10, 0], [10, 2], [11, 0], [11, 1]])
    const table = wrapper.findComponent(DataTableStub)
    expect(table.props('first')).toBe(20)
    expect(table.props('totalRecords')).toBe(30)
    expect(wrapper.find('[data-testid="close-corrections-open-2021"]').exists()).toBe(true)
  })

  it('続けてページを移ったとき、遅れて返った古いページの応答で表示が巻き戻らない', async () => {
    const pending = holdResponses()
    const wrapper = mountPaged()
    await flushPromises()
    pending[0]!.resolve(rowsFrom(1, 20, 65))
    await flushPromises()
    await goToPage(wrapper, 1)
    // 読み込み中は表が出ないので、続けての移動はページの操作を直接呼ぶ
    ;(wrapper.vm as unknown as PagingVm).onPage({ page: 2, rows: 20 })
    await flushPromises()

    pending[2]!.resolve(rowsFrom(41, 20, 65))
    await flushPromises()
    pending[1]!.resolve(rowsFrom(21, 20, 65))
    await flushPromises()

    expect(pending.map(p => p.page)).toEqual([0, 1, 2])
    expect(wrapper.findComponent(DataTableStub).props('first')).toBe(40)
    expect(wrapper.find('[data-testid="close-corrections-open-41"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="close-corrections-open-21"]').exists()).toBe(false)
  })
})
