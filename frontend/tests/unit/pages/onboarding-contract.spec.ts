// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, defineComponent, h, inject, provide, ref, toRef, type PropType } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import TeamOnboarding from '~/pages/teams/[slug]/onboarding.vue'
import OrgOnboarding from '~/pages/organizations/[slug]/onboarding.vue'
import MyOnboarding from '~/pages/my/onboarding.vue'
import type { WirePageMeta, WirePreset, WireProgressDetail, WireProgressSummary, WireStepProgress, WireTemplate } from './onboarding-wire'

/**
 * CMP-261224-1538: オンボーディングの画面を、実際の API の要求・応答の形で検証する。
 * useApi（HTTP の境界）だけを差し替え、画面 → 部品 → useOnboardingApi を通して要求本文と描画を見る。
 */
type Options = { method?: string, body?: unknown, query?: Record<string, unknown> }
const http = vi.hoisted(() => vi.fn<(url: string, options?: Options) => Promise<unknown>>())
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))

mockNuxtImport('useApi', () => () => http)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false, markDenied: vi.fn() }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('ADMIN'), isAdmin: computed(() => true), isScopeAdmin: computed(() => true), permissions: ref([]),
  can: () => true, loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))

const read = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/ja/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Record<string, unknown>
const i18n = () => createI18n({ legacy: false, locale: 'ja', fallbackLocale: false, messages: { ja: { ...read('common'), ...read('onboarding') } } as never })

// --- 部品の代役（入力と操作ができる素の要素） ---
const Button = defineComponent({
  inheritAttrs: false,
  props: { label: { type: String, default: undefined }, icon: { type: String, default: undefined }, disabled: Boolean, loading: Boolean },
  setup: (props, { attrs }) => () => h('button', { ...attrs, 'data-icon': props.icon, 'disabled': props.disabled || props.loading || undefined }, props.label),
})
const textInput = (tag: 'input' | 'textarea') => defineComponent({
  inheritAttrs: false, props: { modelValue: { type: String, default: '' } }, emits: ['update:modelValue'],
  setup: (props, { attrs, emit }) => () => h(tag, { ...attrs, value: props.modelValue ?? '', onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value) }),
})
const InputNumber = defineComponent({
  inheritAttrs: false, props: { modelValue: { type: Number, default: null }, min: { type: Number, default: undefined }, max: { type: Number, default: undefined } }, emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', {
    'data-number': '', 'data-min': props.min, 'data-max': props.max, 'value': props.modelValue ?? '',
    'onInput': (e: Event) => { const v = (e.target as HTMLInputElement).value; emit('update:modelValue', v === '' ? null : Number(v)) },
  }),
})
const Select = defineComponent({
  props: { modelValue: { type: String, default: '' }, options: { type: Array as PropType<{ label: string, value: string }[]>, default: () => [] } }, emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('select', { onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLSelectElement).value) },
    props.options.map(o => h('option', { value: o.value, selected: o.value === props.modelValue }, o.label))),
})
const SelectButton = defineComponent({
  props: { modelValue: { type: String, default: '' }, options: { type: Array as PropType<{ label: string, value: string }[]>, default: () => [] } }, emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('div', props.options.map(o => h('button', { 'data-filter': o.value, 'onClick': () => emit('update:modelValue', o.value) }, o.label))),
})
const DataTable = defineComponent({
  inheritAttrs: false,
  props: { value: { type: Array, default: () => [] }, lazy: Boolean, paginator: Boolean, rows: { type: Number, default: undefined }, totalRecords: { type: Number, default: undefined }, first: { type: Number, default: undefined } },
  emits: ['page', 'rowClick'],
  setup(props, { slots, emit }) {
    provide('rows', toRef(props, 'value'))
    return () => h('div', { 'data-table': '', 'data-lazy': String(props.lazy), 'data-rows': props.rows, 'data-total': props.totalRecords, 'data-first': props.first }, [
      slots.default?.(), props.value.length === 0 ? slots.empty?.() : null,
      props.paginator ? h('button', { 'data-next-page': '', 'onClick': () => emit('page', { page: 1 }) }) : null,
    ])
  },
})
const Column = defineComponent({
  props: { field: { type: String, default: '' }, header: { type: String, default: '' } },
  setup(props, { slots }) {
    const rows = inject('rows', ref<Record<string, unknown>[]>([]))
    return () => h('div', rows.value.map(data => h('div', { 'data-cell': props.header }, slots.body ? slots.body({ data }) : String(data[props.field] ?? ''))))
  },
})
const slotted = defineComponent({ setup: (_, { slots }) => () => h('div', [slots.header?.(), slots.content?.(), slots.default?.()]) })
const Dialog = defineComponent({ props: { visible: Boolean }, setup: (props, { slots }) => () => (props.visible ? h('div', { 'data-dialog': '' }, slots.default?.()) : null) })
const ToggleSwitch = defineComponent({
  props: { modelValue: Boolean }, emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', { type: 'checkbox', checked: props.modelValue, onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).checked) }),
})
const stubs = {
  Button, InputText: textInput('input'), Textarea: textInput('textarea'), InputNumber, Select, SelectButton, ToggleSwitch, DataTable, Column, Dialog,
  Badge: defineComponent({ props: { value: { type: String, default: '' } }, setup: p => () => h('span', p.value) }),
  ProgressBar: defineComponent({ props: { value: { type: Number, default: 0 } }, setup: p => () => h('span', { 'data-progress': String(p.value) }) }),
  Card: slotted, Tabs: slotted, TabList: slotted, Tab: slotted, TabPanels: slotted, TabPanel: slotted,
  PageHeader: true, PageLoading: defineComponent({ setup: () => () => h('div', { 'data-loading': '' }) }),
  LoadingBounce: true, ScopeNotFound: true, DashboardErrorState: true,
  DashboardEmptyState: defineComponent({ props: { message: { type: String, default: '' } }, setup: p => () => h('div', p.message) }),
  NuxtLink: defineComponent({ props: { to: { type: String, default: '' } }, setup: (p, { slots }) => () => h('a', { href: p.to }, slots.default?.()) }),
}

async function render(component: Parameters<typeof mount>[0]) {
  const wrapper = mount(component, { global: { plugins: [i18n()], stubs } })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof render>>

const button = (w: Wrapper, label: string) => {
  const found = w.findAll('button').find(b => b.text() === label)
  if (!found) throw new Error(`ボタンが無い: ${label}`)
  return found
}
const click = async (w: Wrapper, label: string) => {
  await button(w, label).trigger('click')
  await flushPromises()
}
const calls = (method: string, part = '') => http.mock.calls.filter(([url, o]) => (o?.method ?? 'GET') === method && url.includes(part))
const bodyOf = (method: string) => calls(method).at(-1)?.[1]?.body
const page = <T>(data: T[], meta: Partial<WirePageMeta> = {}) => ({ data, meta: { total: data.length, page: 0, size: 20, totalPages: 1, ...meta } satisfies WirePageMeta })

const template = (over: Partial<WireTemplate> = {}) => ({
  id: 7, scopeType: 'TEAM', scopeId: 1, name: '新人向け', description: '説明A', welcomeMessage: 'ようこそ', status: 'DRAFT', isOrderEnforced: true,
  deadlineDays: 14, reminderDaysBefore: 3, isAdminNotifiedOnComplete: false, isTimelinePostedOnComplete: true, version: 0, createdAt: '2026-12-01T00:00:00',
  steps: [
    { id: 71, title: '規約', description: '規約の説明', stepType: 'FORM', referenceId: 33, referenceUrl: null, deadlineOffsetDays: 2, sortOrder: 0 },
    { id: 72, title: 'サイト', description: null, stepType: 'URL', referenceId: null, referenceUrl: 'https://example.com/a', deadlineOffsetDays: null, sortOrder: 1 },
  ],
  ...over,
}) satisfies WireTemplate
const preset = {
  id: 4, name: 'スポーツ', description: 'プリセット説明', category: 'SPORTS', welcomeMessage: 'プリセット歓迎', isOrderEnforced: true, deadlineDays: 30,
  steps: [
    { title: '記事を読む', description: null, stepType: 'KNOWLEDGE_BASE', referenceUrl: null, deadlineOffsetDays: 7, sortOrder: 1 },
    { title: 'プロフィール', description: '顔写真', stepType: 'PROFILE_COMPLETION', referenceUrl: null, deadlineOffsetDays: 3, sortOrder: 0 },
  ],
} satisfies WirePreset
const summary = (id: number, over: Partial<WireProgressSummary> = {}) => ({
  id, user: { id: id + 100, displayName: `氏名${id}`, avatarUrl: null }, templateName: 'T', status: 'IN_PROGRESS', totalSteps: 4, completedSteps: 1,
  completionRate: 25, deadlineAt: null, startedAt: '2026-12-01T00:00:00', completedAt: null, ...over,
}) satisfies WireProgressSummary

let templates: unknown[]
let progressPage: (query: Record<string, unknown>) => Promise<unknown>
let mine: () => Promise<unknown>

beforeEach(() => {
  vi.clearAllMocks()
  templates = [template()]
  progressPage = async () => page([])
  mine = async () => ({ data: [] })
  http.mockImplementation(async (url, options) => {
    const method = options?.method ?? 'GET'
    if (url === '/api/v1/onboarding/progresses/me') return mine()
    if (url === '/api/v1/onboarding/presets') return { data: [preset] }
    if (url.endsWith('/onboarding/progresses')) return progressPage(options?.query ?? {})
    if (url.endsWith('/onboarding/templates') && method === 'GET') return { data: templates }
    return { data: {} }
  })
})

const nameInput = (w: Wrapper) => w.find('[data-dialog] input[maxlength="100"]')
const welcomeInput = (w: Wrapper) => w.find('[data-dialog] textarea[maxlength="1000"]')
const titles = (w: Wrapper) => w.findAll('[data-dialog] [data-step] input[maxlength="100"]')
const numbers = (w: Wrapper) => w.findAll('[data-dialog] [data-number]')
const openEdit = async (w: Wrapper, index = 0) => {
  await w.findAll('button[data-icon="pi pi-pencil"]')[index]!.trigger('click')
  await flushPromises()
}
const save = (w: Wrapper) => w.find('[data-dialog] button[data-icon="pi pi-check"]')
const submit = async (w: Wrapper) => {
  await save(w).trigger('click')
  await flushPromises()
}

describe('テンプレートの作成・編集（要求の形）', () => {
  it('作成: 並び順から sortOrder を振り、空の期限は null で送る', async () => {
    const w = await render(TeamOnboarding)
    await click(w, 'テンプレート作成')
    await nameInput(w).setValue('  新規  ')
    await welcomeInput(w).setValue('歓迎します')
    await click(w, 'ステップ追加')
    await click(w, 'ステップ追加')
    await titles(w)[0]!.setValue('一番目')
    await titles(w)[1]!.setValue('二番目')
    await w.findAll('[data-dialog] button[data-icon="pi pi-arrow-down"]')[0]!.trigger('click')
    await submit(w)
    const step = { description: null, stepType: 'MANUAL', referenceId: null, referenceUrl: null, deadlineOffsetDays: null }
    expect(calls('POST', '/teams/s/onboarding/templates')).toHaveLength(1)
    expect(bodyOf('POST')).toEqual({
      name: '新規', description: null, welcomeMessage: '歓迎します', deadlineDays: null, reminderDaysBefore: null,
      isOrderEnforced: false, isAdminNotifiedOnComplete: true, isTimelinePostedOnComplete: false,
      steps: [{ title: '二番目', ...step, sortOrder: 0 }, { title: '一番目', ...step, sortOrder: 1 }],
    })
  })

  it('編集: 既存の値を失わず、空にした期限とリマインダーは null で送る', async () => {
    const w = await render(TeamOnboarding)
    await openEdit(w)
    expect((welcomeInput(w).element as HTMLTextAreaElement).value).toBe('ようこそ')
    await numbers(w)[0]!.setValue('')
    await numbers(w)[1]!.setValue('')
    await submit(w)
    expect(calls('PUT')[0]![0]).toBe('/api/v1/onboarding/templates/7')
    expect(bodyOf('PUT')).toEqual({
      name: '新人向け', description: '説明A', welcomeMessage: 'ようこそ', deadlineDays: null, reminderDaysBefore: null,
      isOrderEnforced: true, isAdminNotifiedOnComplete: false, isTimelinePostedOnComplete: true,
      steps: [
        { title: '規約', description: '規約の説明', stepType: 'FORM', referenceId: 33, referenceUrl: null, deadlineOffsetDays: 2, sortOrder: 0 },
        { title: 'サイト', description: null, stepType: 'URL', referenceId: null, referenceUrl: 'https://example.com/a', deadlineOffsetDays: null, sortOrder: 1 },
      ],
    })
  })

  it('ステップ種別を変えたら、関係しない参照先は送らない', async () => {
    const w = await render(TeamOnboarding)
    await openEdit(w)
    const selects = w.findAll('[data-dialog] select')
    await selects[0]!.setValue('MANUAL')
    await selects[1]!.setValue('KNOWLEDGE_BASE')
    await submit(w)
    const sent = (bodyOf('PUT') as { steps: Record<string, unknown>[] }).steps
    expect(sent.map(s => [s.stepType, s.referenceId, s.referenceUrl])).toEqual([['MANUAL', null, null], ['KNOWLEDGE_BASE', null, null]])
  })

  it('ステップの説明を直せる。空にすると未設定で送る', async () => {
    const w = await render(TeamOnboarding)
    await click(w, 'テンプレート作成')
    await click(w, 'スポーツ')
    const descriptions = w.findAll('[data-step] textarea[maxlength="1000"]')
    expect(descriptions.map(d => (d.element as HTMLTextAreaElement).value)).toEqual(['顔写真', ''])
    await descriptions[0]!.setValue(' ')
    await descriptions[1]!.setValue('規約を読む')
    await submit(w)
    expect((bodyOf('POST') as { steps: { description: string | null }[] }).steps.map(s => s.description)).toEqual([null, '規約を読む'])
  })

  it('プリセット: 全項目とステップが入り、presetId を送る', async () => {
    const w = await render(TeamOnboarding)
    await click(w, 'テンプレート作成')
    await click(w, 'スポーツ')
    await submit(w)
    expect(bodyOf('POST')).toEqual({
      name: 'スポーツ', description: 'プリセット説明', welcomeMessage: 'プリセット歓迎', deadlineDays: 30, reminderDaysBefore: null,
      isOrderEnforced: true, isAdminNotifiedOnComplete: true, isTimelinePostedOnComplete: false, presetId: 4,
      steps: [
        { title: 'プロフィール', description: '顔写真', stepType: 'PROFILE_COMPLETION', referenceId: null, referenceUrl: null, deadlineOffsetDays: 3, sortOrder: 0 },
        { title: '記事を読む', description: null, stepType: 'KNOWLEDGE_BASE', referenceId: null, referenceUrl: null, deadlineOffsetDays: 7, sortOrder: 1 },
      ],
    })
  })

  it('編集対象を切り替えると古い値が残らない', async () => {
    templates = [template(), template({ id: 8, name: '二つ目', welcomeMessage: null, steps: [] })]
    const w = await render(TeamOnboarding)
    await openEdit(w, 0)
    await nameInput(w).setValue('書きかけ')
    await openEdit(w, 1)
    expect((nameInput(w).element as HTMLInputElement).value).toBe('二つ目')
    expect((welcomeInput(w).element as HTMLTextAreaElement).value).toBe('')
    expect(titles(w)).toHaveLength(0)
    await click(w, 'テンプレート作成')
    await nameInput(w).setValue('一回目')
    await click(w, 'テンプレート作成')
    expect((nameInput(w).element as HTMLInputElement).value).toBe('')
  })

  it('空白だけの名前・タイトルは保存できず、上限が入力側にある', async () => {
    const w = await render(TeamOnboarding)
    await click(w, 'テンプレート作成')
    await nameInput(w).setValue('名前')
    await click(w, 'ステップ追加')
    await titles(w)[0]!.setValue('　 ')
    expect(save(w).attributes('disabled')).toBeDefined()
    await titles(w)[0]!.setValue('題')
    expect(save(w).attributes('disabled')).toBeUndefined()
    await nameInput(w).setValue('   ')
    expect(save(w).attributes('disabled')).toBeDefined()
    expect(w.find('[data-dialog] textarea[maxlength="500"]').exists()).toBe(true)
    await w.find('[data-dialog] select').setValue('URL')
    expect(w.find('[data-dialog] input[maxlength="500"]').exists()).toBe(true)
    expect(numbers(w).map(n => [n.attributes('data-min'), n.attributes('data-max')])).toEqual([['0', '365'], ['0', '365']])
  })

  it('保存中は連打できない', async () => {
    const w = await render(TeamOnboarding)
    await openEdit(w)
    let finish = () => {}
    http.mockImplementationOnce(() => new Promise((r) => { finish = () => r({ data: {} }) }))
    await submit(w)
    expect(save(w).attributes('disabled')).toBeDefined()
    await submit(w)
    finish()
    await flushPromises()
    expect(calls('PUT')).toHaveLength(1)
  })

  it('有効化', async () => {
    const w = await render(OrgOnboarding)
    await w.find('button[data-icon="pi pi-check"]').trigger('click')
    await flushPromises()
    expect(calls('POST', '/api/v1/onboarding/templates/7/activate')).toHaveLength(1)
    expect(w.find('button[data-icon="pi pi-check"]').attributes('aria-label')).toBe('有効化')
  })
})

describe.each([['チーム', TeamOnboarding, '/api/v1/teams/s'], ['組織', OrgOnboarding, '/api/v1/organizations/s']] as const)('%sの進捗一覧', (_, component, base) => {
  const names = (w: Wrapper) => w.findAll('[data-cell="メンバー"]').map(c => c.text())
  const table = (w: Wrapper) => w.findAll('[data-table]').find(t => t.attributes('data-lazy') === 'true')!

  it('氏名は user.displayName、null は代替文言。20件ずつサーバーでページ送りする', async () => {
    progressPage = async q => page([summary(1), summary(2, { user: { id: 9, displayName: null, avatarUrl: null }, totalSteps: 0, completedSteps: 0 })], { total: 41, page: q.page as number })
    const w = await render(component)
    expect(calls('GET', `${base}/onboarding/progresses`)[0]![1]?.query).toEqual({ page: 0, size: 20 })
    expect(names(w)).toEqual(['氏名1', '（名前を表示できないメンバー）'])
    expect(w.findAll('[data-progress]').map(e => e.attributes('data-progress'))).toEqual(['25', '0'])
    expect([table(w).attributes('data-total'), table(w).attributes('data-rows')]).toEqual(['41', '20'])
    await w.find('[data-next-page]').trigger('click')
    await flushPromises()
    expect(calls('GET', '/onboarding/progresses').at(-1)![1]?.query).toEqual({ page: 1, size: 20 })
    expect(table(w).attributes('data-first')).toBe('20')
    await w.find('[data-filter="COMPLETED"]').trigger('click')
    await flushPromises()
    expect(calls('GET', '/onboarding/progresses').at(-1)![1]?.query).toEqual({ status: 'COMPLETED', page: 0, size: 20 })
    expect(table(w).attributes('data-first')).toBe('0')
  })

  it('古い絞り込みの応答は、後から返っても使わない', async () => {
    let releaseSlow = () => {}
    progressPage = q => q.status === 'COMPLETED'
      ? new Promise((r) => { releaseSlow = () => r(page([summary(1)])) })
      : Promise.resolve(page(q.status === 'SKIPPED' ? [summary(2)] : []))
    const w = await render(component)
    await w.find('[data-filter="COMPLETED"]').trigger('click')
    await w.find('[data-filter="SKIPPED"]').trigger('click')
    await flushPromises()
    releaseSlow()
    await flushPromises()
    expect(names(w)).toEqual(['氏名2'])
  })
})

const step = (stepId: number, over: Partial<WireStepProgress> = {}) => ({
  stepId, title: `ステップ${stepId}`, description: null, stepType: 'MANUAL', referenceId: null, referenceUrl: null, isCompleted: false,
  completedAt: null, completionType: null, deadlineAt: null, canComplete: true, isLocked: false, ...over,
}) satisfies WireStepProgress
const detail = (steps: WireStepProgress[], over: Partial<WireProgressDetail> = {}) => ({
  id: 5, scopeType: 'TEAM', scopeId: 1, scopeName: '青空FC', templateName: '新人向け', welcomeMessage: 'ようこそ', status: 'IN_PROGRESS',
  totalSteps: steps.length, completedSteps: 0, completionRate: 0, deadlineAt: null, startedAt: '2026-12-01T00:00:00', completedAt: null, steps, ...over,
}) satisfies WireProgressDetail

describe('自分のオンボーディング', () => {
  const rows = (w: Wrapper) => w.findAll('[data-step]')

  it('スコープ名・歓迎文・ステップ名・完了ボタンを出す', async () => {
    mine = async () => ({ data: [
      detail([step(1, { description: '説明1', deadlineAt: '2026-12-31T00:00:00' }), step(2, { canComplete: false, isLocked: true })]),
      detail([step(3)], { id: 6, scopeType: 'ORGANIZATION', scopeName: '連盟', templateName: null }),
    ] })
    const w = await render(MyOnboarding)
    for (const s of ['チーム: 青空FC', '組織: 連盟', 'ようこそ', '新人向け', 'ステップ1', '説明1', '期限: 2026-12-31T00:00:00']) expect(w.text()).toContain(s)
    expect(rows(w)[0]!.findAll('button').map(b => b.text())).toEqual(['完了にする'])
    expect(rows(w)[1]!.findAll('button')).toHaveLength(0)
    expect(rows(w)[1]!.text()).toContain('前のステップを終えると進めます')
  })

  it('本人が完了できないステップは案内を出し、安全でない URL はリンクにしない', async () => {
    mine = async () => ({ data: [detail([
      step(1, { stepType: 'PROFILE_COMPLETION', canComplete: false }),
      step(2, { stepType: 'FORM', referenceId: 3, canComplete: false }),
      step(3, { stepType: 'KNOWLEDGE_BASE', referenceId: 4, canComplete: false }),
      step(4, { stepType: 'URL', referenceUrl: 'https://example.com/x' }),
      step(5, { stepType: 'URL', referenceUrl: '/teams/a' }),
      step(6, { stepType: 'URL', referenceUrl: 'javascript:alert(1)' }),
      step(7, { stepType: 'URL', referenceUrl: '//evil.example' }),
      step(8, { stepType: 'URL', referenceUrl: '/\\evil.example' }),
      step(9, { stepType: 'URL', referenceUrl: '//[' }),
      step(10, { stepType: 'FORM', referenceId: null }),
    ])] })
    const w = await render(MyOnboarding)
    expect(rows(w)[0]!.text()).toContain('表示名とプロフィール画像を設定すると自動で完了します')
    expect(rows(w)[0]!.find('a').attributes('href')).toBe('/settings/profile')
    expect(rows(w)[1]!.text()).toContain('管理者に連絡してください')
    expect(rows(w)[2]!.text()).toContain('管理者に連絡してください')
    // 参照先の無いフォームは本人が完了できる
    expect(rows(w)[9]!.text()).not.toContain('管理者に連絡してください')
    expect(rows(w)[9]!.find('button').exists()).toBe(true)
    expect(rows(w)[3]!.find('a').attributes()).toMatchObject({ href: 'https://example.com/x', rel: 'noopener noreferrer' })
    expect(rows(w)[4]!.find('a').attributes('href')).toBe('/teams/a')
    expect([5, 6, 7, 8].map(i => rows(w)[i]!.find('a').exists())).toEqual([false, false, false, false])
  })

  it.each([
    ['成功', null, 1, 0],
    ['既に完了（409 ONBOARDING_009）', 'ONBOARDING_009', 0, 0],
    ['順序違反（409 ONBOARDING_010）', 'ONBOARDING_010', 0, 1],
  ])('完了操作: %s', async (_, code, successes, errors) => {
    let done = false
    mine = async () => ({ data: [detail([step(1, { isCompleted: done, canComplete: !done }), step(2)])] })
    const w = await render(MyOnboarding)
    let finish = () => {}
    http.mockImplementationOnce(() => new Promise((ok, ng) => {
      finish = () => { done = true; if (code) ng({ data: { error: { code } } }); else ok({ data: {} }) }
    }))
    await rows(w)[0]!.find('button').trigger('click')
    expect(w.findAll('[data-step] button').map(b => b.attributes('disabled') !== undefined)).toEqual([true, true])
    finish()
    await w.vm.$nextTick()
    expect(w.find('[data-loading]').exists()).toBe(false)
    await flushPromises()
    expect(calls('POST', '/onboarding/progresses/me/5/steps/1/complete')).toHaveLength(1)
    expect(calls('GET', '/progresses/me')).toHaveLength(2)
    expect(rows(w)[0]!.findAll('button')).toHaveLength(0)
    expect(notify.success).toHaveBeenCalledTimes(successes)
    expect(notify.error).toHaveBeenCalledTimes(errors)
  })
})
