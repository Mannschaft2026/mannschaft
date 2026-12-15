import { beforeEach, afterAll, beforeAll, describe, it, expect, expectTypeOf, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick } from 'vue'
import type { VueWrapper } from '@vue/test-utils'
import ChartForm from '~/components/chart/ChartForm.vue'
import type { ChartRecordDetail, CreateChartRecordRequest, UpdateChartRecordRequest } from '~/types/chart'
import type { MemberResponse } from '~/types/member'

/**
 * CMP-261204-1816 AC-4・AC-5・AC-19・AC-20（作成・編集フォーム）。
 *   - 顧客は候補（MEMBER）から選ぶ。未選択なら作成できない（BE は customerUserId が @NotNull）
 *   - POST 本文は CreateChartRecordRequest のキーだけ。旧名（clientName・notes・sections・nextVisitRecommendation）を送らない
 *   - 来店日は利用者のタイムゾーンでの暦日（yyyy-MM-dd）
 *   - 編集では顧客・来店日を変更させず、version と未編集の既存値（staffUserId を含む）をすべて持ち回す
 */

// 選択肢の部品は描画を簡略化したスタブで置き換え、props と update:modelValue だけを検査する
const SelectStub = defineComponent({
  name: 'SelectStub',
  props: ['modelValue', 'options', 'optionLabel', 'optionValue', 'filter', 'placeholder', 'disabled'],
  emits: ['update:modelValue'],
  setup: (_, { attrs }) => () => h('div', { ...attrs }),
})
const DatePickerStub = defineComponent({
  name: 'DatePickerStub',
  props: ['modelValue', 'disabled'],
  emits: ['update:modelValue', 'input', 'blur'],
  setup: (_, { attrs }) => () => h('div', { ...attrs }),
})
const ToggleSwitchStub = defineComponent({
  name: 'ToggleSwitchStub',
  props: ['modelValue'],
  emits: ['update:modelValue'],
  setup: (_, { attrs }) => () => h('div', { ...attrs }),
})

const MEMBERS: MemberResponse[] = [
  { userId: 10, displayName: '佐藤花子', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 11, displayName: '鈴木次郎', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 2, displayName: '山田スタッフ', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 3, displayName: '副管理者', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 20, displayName: 'サポーター', avatarUrl: null, roleName: 'SUPPORTER', joinedAt: '2026-01-01T00:00:00Z' },
]

const DETAIL: ChartRecordDetail = {
  id: 7,
  teamId: 5,
  customerUserId: 10,
  customerDisplayName: '佐藤花子',
  staffUserId: 3,
  staffDisplayName: '副管理者',
  visitDate: '2026-08-20',
  chiefComplaint: '肩こり',
  treatmentNote: '施術メモ',
  nextRecommendation: '2週間後に再来',
  nextVisitRecommendedDate: '2026-09-03',
  allergyInfo: '金属',
  isSharedToCustomer: false,
  isPinned: false,
  sectionsEnabled: {},
  photos: [],
  version: 4,
}

const CREATE_KEYS = [
  'allergyInfo', 'chiefComplaint', 'customFields', 'customerUserId', 'isSharedToCustomer', 'nextRecommendation',
  'nextVisitRecommendedDate', 'staffUserId', 'templateId', 'treatmentNote', 'visitDate',
] as const
const UPDATE_KEYS = [
  'allergyInfo', 'chiefComplaint', 'customFields', 'nextRecommendation', 'nextVisitRecommendedDate',
  'staffUserId', 'treatmentNote', 'version', 'visitDate',
] as const

function byTestId(wrapper: VueWrapper, name: string, testId: string) {
  const found = wrapper.findAllComponents({ name }).find(c => c.attributes('data-testid') === testId)
  if (!found) throw new Error(`${testId} が見つからない`)
  return found
}

async function mountForm(chart?: ChartRecordDetail) {
  return mountSuspended(ChartForm, {
    props: { chart, members: MEMBERS, defaultStaffUserId: 2 },
    global: { stubs: { Select: SelectStub, DatePicker: DatePickerStub, ToggleSwitch: ToggleSwitchStub } },
  })
}

beforeAll(() => {
  // UTC 20:00 = JST 翌日 05:00。利用者TZ（既定 Asia/Tokyo）の暦日で来店日を出すことを検査するため、
  // あえて UTC と JST で暦日が分かれる瞬間に固定する（期待値は固定文字列。プロセスTZに依存しない）。
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-08-11T20:00:00Z'))
})
afterAll(() => {
  vi.useRealTimers()
})

beforeEach(async () => {
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('ChartForm — 作成（AC-4・AC-20）', () => {
  it('列挙したキー名は生成型と一致する（型レベル）', () => {
    expectTypeOf<(typeof CREATE_KEYS)[number]>().toEqualTypeOf<keyof CreateChartRecordRequest>()
    expectTypeOf<(typeof UPDATE_KEYS)[number]>().toEqualTypeOf<keyof UpdateChartRecordRequest>()
  })

  it('顧客候補は MEMBER だけで、絞り込み検索ができる', async () => {
    const wrapper = await mountForm()
    const customer = byTestId(wrapper, 'SelectStub', 'chart-form-customer')
    const options = customer.props('options') as { userId: number }[]
    expect(options.map(o => o.userId)).toEqual([10, 11])
    expect(customer.props('filter')).toBe(true)
  })

  it('担当の候補は ADMIN・DEPUTY_ADMIN で、既定値は自分', async () => {
    const wrapper = await mountForm()
    const staff = byTestId(wrapper, 'SelectStub', 'chart-form-staff')
    expect((staff.props('options') as { userId: number }[]).map(o => o.userId)).toEqual([2, 3])
    expect(staff.props('modelValue')).toBe(2)
  })

  it('顧客が未選択なら作成ボタンは無効', async () => {
    const wrapper = await mountForm()
    expect(wrapper.get('[data-testid="chart-form-submit"]').attributes('disabled')).toBeDefined()
  })

  it('顧客を選ぶと作成でき、本文は CreateChartRecordRequest のキーだけ（customerUserId・利用者TZの暦日を含む）', async () => {
    const wrapper = await mountForm()
    byTestId(wrapper, 'SelectStub', 'chart-form-customer').vm.$emit('update:modelValue', 10)
    await wrapper.get('[data-testid="chart-form-chief-complaint"]').setValue('肩こり')
    await wrapper.get('[data-testid="chart-form-treatment-note"]').setValue('マッサージ')
    byTestId(wrapper, 'DatePickerStub', 'chart-form-next-visit-date').vm.$emit('update:modelValue', new Date(2026, 8, 1))
    await nextTick()
    const submit = wrapper.get('[data-testid="chart-form-submit"]')
    expect(submit.attributes('disabled')).toBeUndefined()
    await submit.trigger('click')

    const emitted = wrapper.emitted('create')
    expect(emitted).toHaveLength(1)
    const body = emitted![0]![0] as Record<string, unknown>
    for (const key of Object.keys(body)) expect(CREATE_KEYS as readonly string[]).toContain(key)
    expect(body).toMatchObject({
      customerUserId: 10,
      visitDate: '2026-08-12',
      staffUserId: 2,
      chiefComplaint: '肩こり',
      treatmentNote: 'マッサージ',
      nextVisitRecommendedDate: '2026-09-01',
    })
    for (const legacy of ['clientName', 'notes', 'sections', 'nextVisitRecommendation']) {
      expect(body).not.toHaveProperty(legacy)
    }
  })

  it('セクション切り替え（旧 sections）の欄を出さない', async () => {
    const wrapper = await mountForm()
    expect(wrapper.text()).not.toContain('セクション設定')
  })
})

describe('ChartForm — 編集（AC-5・AC-19）', () => {
  it('顧客は変更不可（選択欄を出さず名前だけ表示）・来店日は読み取り専用', async () => {
    const wrapper = await mountForm(DETAIL)
    expect(wrapper.findAllComponents({ name: 'SelectStub' }).some(c => c.attributes('data-testid') === 'chart-form-customer')).toBe(false)
    expect(wrapper.get('[data-testid="chart-form-customer-fixed"]').text()).toContain('佐藤花子')
    expect(wrapper.findAllComponents({ name: 'DatePickerStub' }).some(c => c.attributes('data-testid') === 'chart-form-visit-date')).toBe(false)
    expect(wrapper.get('[data-testid="chart-form-visit-date-fixed"]').text()).toContain('8月20日（木）')
  })

  it('未編集のまま保存すると version と既存値（staffUserId を含む）をすべて送る', async () => {
    const wrapper = await mountForm(DETAIL)
    await wrapper.get('[data-testid="chart-form-submit"]').trigger('click')
    const emitted = wrapper.emitted('update')
    expect(emitted).toHaveLength(1)
    const [body, isShared] = emitted![0]! as [Record<string, unknown>, boolean]
    for (const key of Object.keys(body)) expect(UPDATE_KEYS as readonly string[]).toContain(key)
    expect(body).toEqual({
      version: 4,
      visitDate: '2026-08-20',
      staffUserId: 3,
      chiefComplaint: '肩こり',
      treatmentNote: '施術メモ',
      nextRecommendation: '2週間後に再来',
      nextVisitRecommendedDate: '2026-09-03',
      allergyInfo: '金属',
    })
    expect(isShared).toBe(false)
  })

  it('一部だけ編集しても他の既存値を落とさない・共有の切り替えは別引数で返す', async () => {
    const wrapper = await mountForm(DETAIL)
    await wrapper.get('[data-testid="chart-form-treatment-note"]').setValue('更新メモ')
    byTestId(wrapper, 'ToggleSwitchStub', 'chart-form-shared').vm.$emit('update:modelValue', true)
    await nextTick()
    await wrapper.get('[data-testid="chart-form-submit"]').trigger('click')
    const [body, isShared] = wrapper.emitted('update')![0]! as [Record<string, unknown>, boolean]
    expect(body).toMatchObject({
      version: 4,
      visitDate: '2026-08-20',
      staffUserId: 3,
      chiefComplaint: '肩こり',
      treatmentNote: '更新メモ',
      allergyInfo: '金属',
    })
    expect(body).not.toHaveProperty('isSharedToCustomer')
    expect(isShared).toBe(true)
  })

  it('担当が候補外（退任など）でも既存の staffUserId を持ち回す', async () => {
    const wrapper = await mountForm({ ...DETAIL, staffUserId: 99 })
    await wrapper.get('[data-testid="chart-form-submit"]').trigger('click')
    const [body] = wrapper.emitted('update')![0]! as [Record<string, unknown>]
    expect(body.staffUserId).toBe(99)
  })
})

describe('ChartForm — 送信中（ALIC-1）', () => {
  it('submitting 中は保存ボタンを無効にし、押しても通知しない', async () => {
    const wrapper = await mountSuspended(ChartForm, {
      props: { chart: DETAIL, members: MEMBERS, defaultStaffUserId: 2, submitting: true },
      global: { stubs: { Select: SelectStub, DatePicker: DatePickerStub, ToggleSwitch: ToggleSwitchStub } },
    })
    const submit = wrapper.get('[data-testid="chart-form-submit"]')
    expect(submit.attributes('disabled')).toBeDefined()
    await submit.trigger('click')
    expect(wrapper.emitted('update')).toBeUndefined()
  })
})
