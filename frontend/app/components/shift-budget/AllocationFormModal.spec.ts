// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import AllocationFormModal from './AllocationFormModal.vue'
import type { AllocationResponse } from '~/types/shiftBudget'

/**
 * CMP-260910-1602: 予算割当ダイアログの保存失敗理由の表示と、必須項目のクライアント側検証。
 * 空のまま保存しても無反応だった（BE が 400 を返すのに画面に何も出ない）。
 */
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
const { getAllocationOptions } = vi.hoisted(() => ({ getAllocationOptions: vi.fn() }))
vi.mock('~/composables/useShiftBudgetApi', () => ({
  useShiftBudgetApi: () => ({
    getAllocationOptions,
  }),
}))

function setDefaultOptions() {
  getAllocationOptions.mockImplementation(async (_organizationId: string, kind: string) => ({
      items: kind === 'fiscalYears' ? [{ id: 1, name: 'FY 2026' }]
        : kind === 'categories' ? [{ id: 1, name: 'Supplies' }]
          : [],
      total: 1,
    }))
}

beforeEach(() => {
  getAllocationOptions.mockReset()
  setDefaultOptions()
})

const stubs = {
  Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /><slot name="footer" /></div>' },
  InputNumber: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<input type="number" :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
  },
  InputText: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
  },
  Textarea: true,
  Button: {
    props: ['label'],
    emits: ['click'],
    template: '<button :data-label="label" @click="$emit(\'click\')">{{ label }}</button>',
  },
}

function mountModal(props: Record<string, unknown> = {}) {
  return mount(AllocationFormModal, { props: { visible: true, organizationId: '1', ...props }, global: { stubs } })
}

async function clickSave(wrapper: ReturnType<typeof mountModal>) {
  await wrapper.find('button[data-label="shiftBudget.allocation.form.save"]').trigger('click')
  await flushPromises()
  await new Promise(resolve => setTimeout(resolve, 20))
  await flushPromises()
}

/** 作成モードの必須項目を埋める。 */
async function fill(wrapper: ReturnType<typeof mountModal>, values: { start?: string; end?: string }) {
  await wrapper.setProps({ visible: false })
  await wrapper.setProps({ visible: true })
  await flushPromises()
  const inputs = wrapper.findAll('input')
  await wrapper.get('[data-testid="allocation-fiscal-year"]').setValue('1')
  await wrapper.get('[data-testid="allocation-category"]').setValue('1')
  if (values.start !== undefined) await inputs[0]!.setValue(values.start)
  if (values.end !== undefined) await inputs[1]!.setValue(values.end)
}

describe('AllocationFormModal 保存失敗理由の表示', () => {
  it('formError があればダイアログ内にその理由を出す', async () => {
    const wrapper = mountModal({ formError: '同一スコープのシフト予算割当が既に存在します' })
    expect(wrapper.find('[data-testid="allocation-form-error"]').text()).toBe('同一スコープのシフト予算割当が既に存在します')
  })

  it('BE の fieldErrors(periodStart / periodEnd) を該当欄に出す', async () => {
    const wrapper = mountModal({ fieldErrors: { periodStart: '開始日は必須です', periodEnd: '終了日は必須です' } })
    expect(wrapper.find('[data-testid="allocation-error-period_start"]').text()).toBe('開始日は必須です')
    expect(wrapper.find('[data-testid="allocation-error-period_end"]').text()).toBe('終了日は必須です')
  })
})

describe('AllocationFormModal 編集モード', () => {
  it('候補が未取得でも保存可能で、更新イベントを送る', async () => {
    const allocation: AllocationResponse = {
      id: 9, organization_id: 1, team_id: null, project_id: null, fiscal_year_id: 1, budget_category_id: 1,
      period_start: '2026-04-01', period_end: '2026-04-30', allocated_amount: 1000, consumed_amount: 0,
      confirmed_amount: 0, currency: 'JPY', note: 'before', created_by: 1, version: 3,
      created_at: '2026-01-01T00:00:00Z', updated_at: '2026-01-01T00:00:00Z',
    }
    const wrapper = mountModal({ allocation })
    const save = wrapper.find('button[data-label="shiftBudget.allocation.form.save"]')
    expect(save.attributes('disabled')).toBeUndefined()
    await save.trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 20))
    await flushPromises()
    expect(wrapper.emitted('submit-update')).toEqual([[{ id: 9, request: { allocated_amount: 1000, note: 'before', version: 3 } }]])
  })
})

describe('AllocationFormModal 必須項目の検証', () => {
  it('期間が未入力なら送信せず、開始日・終了日の欄にエラーを出す', async () => {
    const wrapper = mountModal()
    await fill(wrapper, {})
    await clickSave(wrapper)
    expect(wrapper.emitted('submit-create')).toBeUndefined()
    expect(wrapper.find('[data-testid="allocation-error-period_start"]').text()).toBe('shiftBudget.allocation.form.periodStartRequired')
    expect(wrapper.find('[data-testid="allocation-error-period_end"]').text()).toBe('shiftBudget.allocation.form.periodEndRequired')
  })

  it('終了日が開始日より前なら送信せず、終了日の欄にエラーを出す', async () => {
    const wrapper = mountModal()
    await fill(wrapper, { start: '2026-09-30', end: '2026-04-01' })
    await clickSave(wrapper)
    expect(wrapper.emitted('submit-create')).toBeUndefined()
    expect(wrapper.find('[data-testid="allocation-error-period_end"]').text()).toBe('shiftBudget.allocation.form.periodEndBeforeStart')
  })

  it('年度ID・費目IDが未選択(0)なら送信しない', async () => {
    const wrapper = mountModal()
    await clickSave(wrapper)
    expect(wrapper.emitted('submit-create')).toBeUndefined()
    expect(wrapper.find('button[data-label="shiftBudget.allocation.form.save"]').attributes('disabled')).toBeDefined()
  })

  it('必須項目がそろっていれば送信する', async () => {
    const wrapper = mountModal()
    await fill(wrapper, { start: '2026-04-01', end: '2026-09-30' })
    await clickSave(wrapper)
    const emitted = wrapper.emitted('submit-create')
    expect(emitted).toHaveLength(1)
    expect(emitted![0]![0]).toMatchObject({ period_start: '2026-04-01', period_end: '2026-09-30', fiscal_year_id: 1 })
  })
})

describe('AllocationFormModal 候補取得の状態管理', () => {
  it('年度をクリアして同じ年度を選び直すと費目を再取得する', async () => {
    const wrapper = mountModal()
    await flushPromises()
    const year = wrapper.get('[data-testid="allocation-fiscal-year"]')
    await year.setValue('1')
    await flushPromises()
    await year.setValue('0')
    await year.setValue('1')
    await flushPromises()
    expect(getAllocationOptions.mock.calls.filter(([, kind]) => kind === 'categories')).toHaveLength(2)
  })

  it('候補取得失敗時に欄の再試行で復旧する', async () => {
    let fiscalAttempts = 0
    getAllocationOptions.mockImplementation(async (_organizationId: string, kind: string) => {
      if (kind === 'fiscalYears' && fiscalAttempts++ === 0) throw new Error('offline')
      return { items: kind === 'fiscalYears' ? [{ id: 1, name: 'FY 2026' }] : [], total: 1 }
    })
    const wrapper = mountModal()
    await flushPromises()
    const retry = wrapper.findAll('button').find(button => button.text() === 'shiftBudget.allocation.form.retryOptions')
    expect(retry).toBeDefined()
    await retry!.trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="allocation-fiscal-year"]').findAll('option')).toHaveLength(2)
  })

  it('候補取得が403なら再試行ではなく権限メッセージを表示する', async () => {
    getAllocationOptions.mockImplementation(async (_organizationId: string, kind: string) => {
      if (kind === 'fiscalYears') throw Object.assign(new Error('Forbidden'), { statusCode: 403 })
      return { items: [], total: 0 }
    })
    const wrapper = mountModal()
    await flushPromises()
    expect(wrapper.text()).toContain('loadErrorState.states.forbidden.message')
    expect(wrapper.findAll('button').some(button => button.text() === 'shiftBudget.allocation.form.retryOptions')).toBe(false)
  })

  it('プロジェクト候補の後続403では旧候補と選択を保持しない', async () => {
    getAllocationOptions.mockImplementation(async (_organizationId: string, kind: string, options?: { status?: string }) => {
      if (kind === 'projects' && options?.status === 'COMPLETED') throw Object.assign(new Error('Forbidden'), { status: 403 })
      if (kind === 'projects') return { items: [{ id: 11, name: 'Active project', status: 'ACTIVE' }], total: 1 }
      return { items: [], total: 0 }
    })
    const wrapper = mountModal()
    await flushPromises()
    const project = wrapper.get('[data-testid="allocation-project"]')
    await project.setValue('11')
    await wrapper.get('#allocation-project-status').setValue('COMPLETED')
    await flushPromises()
    expect(project.findAll('option')).toHaveLength(1)
    expect(project.text()).not.toContain('Active project')
    expect(project.attributes('disabled')).toBeDefined()
  })

  it('組織変更後に遅れて届く旧年度応答を採用しない', async () => {
    let resolveOld: ((value: { items: Array<{ id: number; name: string }>; total: number }) => void) | undefined
    let fiscalCalls = 0
    getAllocationOptions.mockImplementation((_organizationId: string, kind: string) => {
      if (kind !== 'fiscalYears') return Promise.resolve({ items: [], total: 0 })
      fiscalCalls++
      if (fiscalCalls === 1) return new Promise(resolve => { resolveOld = resolve })
      return Promise.resolve({ items: [{ id: 2, name: 'FY new' }], total: 1 })
    })
    const wrapper = mountModal({ organizationId: 'old' })
    await wrapper.setProps({ organizationId: 'new' })
    await flushPromises()
    resolveOld!({ items: [{ id: 1, name: 'FY old' }], total: 1 })
    await flushPromises()
    expect(wrapper.get('[data-testid="allocation-fiscal-year"]').text()).toContain('FY new')
    expect(wrapper.get('[data-testid="allocation-fiscal-year"]').text()).not.toContain('FY old')
  })

  it('閉じて開き直すとプロジェクトの状態フィルタをACTIVEへ戻す', async () => {
    const wrapper = mountModal()
    await wrapper.get('#allocation-project-status').setValue('COMPLETED')
    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true })
    expect((wrapper.get('#allocation-project-status').element as HTMLSelectElement).value).toBe('ACTIVE')
  })
})
