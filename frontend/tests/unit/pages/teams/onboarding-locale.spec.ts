// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { computed, defineComponent, h, inject, provide, ref, toRef } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import TeamOnboarding from '~/pages/teams/[slug]/onboarding.vue'
import OrgOnboarding from '~/pages/organizations/[slug]/onboarding.vue'
import MyOnboarding from '~/pages/my/onboarding.vue'
import TeamProfiles from '~/pages/teams/[slug]/member-profiles.vue'
import OrgProfiles from '~/pages/organizations/[slug]/member-profiles.vue'
import MemberFields from '~/pages/teams/[slug]/member-fields.vue'
import MemberFieldsManager from '~/components/member/MemberFieldsManager.vue'
import MemberProfileList from '~/components/member-profile/MemberProfileList.vue'
import OnboardingChecklist from '~/components/onboarding/OnboardingChecklist.vue'
import OnboardingProgressList from '~/components/onboarding/OnboardingProgressList.vue'
import OnboardingTemplateBuilder from '~/components/onboarding/OnboardingTemplateBuilder.vue'
import type { WirePageMeta, WireProgressDetail, WireProgressSummary, WireTemplate, WireTemplateStep } from '../onboarding-wire'

/**
 * CMP-260905-2214: オンボーディングとメンバー紹介の画面・部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込み・コードの訳・言語切替を見る。
 */
const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn(), capture: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false, markDenied: vi.fn() }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('ADMIN'), isAdmin: computed(() => true), isScopeAdmin: computed(() => true), canManageScope: computed(() => true), permissions: ref([]),
  can: () => true, loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 1 }, currentUser: { id: 1 } }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: async () => ({ data: { numericId: 1 } }) }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: async () => ({ data: { numericId: 1 } }) }))
mockNuxtImport('useOnboardingApi', () => () => pick(['listTemplates', 'listProgresses', 'listPresets', 'createTemplate', 'updateTemplate', 'activateTemplate', 'archiveTemplate', 'sendReminder', 'listMyProgresses', 'completeStep']))
mockNuxtImport('useMemberProfileApi', () => () => pick(['listPages', 'listMembers', 'listFields', 'createMember', 'updateMember', 'createField', 'updateField', 'deactivateField']))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'activity'), ...read(l, 'onboarding'), ...read(l, 'member_profile_form') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}): string {
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue', 'complete', 'remind', 'save', 'create', 'edit'],
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'icon', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'data-options': Array.isArray(attrs.options) ? JSON.stringify((attrs.options as { label: string; value: string }[]).map(o => [o.label, o.value])) : undefined,
    'onClick': attrs.onClick,
  }, [slots.header?.(), slots.content?.(), slots.default?.(), slots.footer?.()]),
})
/** 表: 各列が見出しと全行の本文を描く。行が無ければ empty を描く。 */
const DataTable = defineComponent({
  inheritAttrs: false, props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    provide('rows', toRef(props, 'value'))
    return () => h('div', [slots.default?.(), props.value.length === 0 ? h('div', { 'data-empty': '' }, slots.empty?.()) : null])
  },
})
const Column = defineComponent({
  props: { header: { type: String, default: '' } },
  setup(props, { slots }) {
    const rows = inject('rows', ref<unknown[]>([]))
    return () => h('div', { 'data-column': props.header }, rows.value.map(data => slots.body?.({ data })))
  },
})
const NAMES = ['PageHeader', 'Button', 'Badge', 'Tag', 'Card', 'Dialog', 'InputText', 'InputNumber', 'Textarea', 'Select', 'SelectButton', 'ToggleSwitch', 'Checkbox', 'ProgressBar', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeNotFound', 'MemberFieldsManager', 'MemberProfileFieldManager', 'MemberProfileCard', 'MemberProfileDetailDialog', 'OnboardingProgressList', 'OnboardingTemplateBuilder', 'OnboardingChecklist', 'MemberProfileList']

async function render(component: Parameters<typeof mount>[0], locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, { props, global: { plugins: [i18n], stubs: { ...Object.fromEntries(NAMES.map(n => [n, passthrough(n)])), DataTable, Column } } })
  await flushPromises()
  // 未解決のキーが残らず、日本語以外では仮名が出ないこと
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:onboarding|memberProfile|memberProfileForm|activity|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

const attr = (w: Pick<Wrapper, 'findAll'>, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const badges = (w: Wrapper) => w.findAll('[data-stub="Badge"]').map(e => e.attributes('data-value'))
const options = (w: Wrapper) => w.findAll('[data-options]').map(e => JSON.parse(e.attributes('data-options')!) as [string, string][])
/** ラベルと、その入力欄の入力例の組（画面の並び順）。隣の欄との取り違えを検出する。 */
const fields = (w: Pick<Wrapper, 'findAll'>) => w.findAll('label').map(l => [l.text(), l.element.parentElement?.querySelector('[data-placeholder]')?.getAttribute('data-placeholder') ?? null])
const click = async (w: Wrapper, selector: string) => {
  await w.findAll(selector).at(-1)!.trigger('click')
  await flushPromises()
}
const last = (kind: 'success' | 'error') => notify[kind].mock.lastCall?.[0]

// 以下のモックは BE の応答の形（OnboardingTemplateResponse / OnboardingProgressResponse / OnboardingProgressDetailResponse）。
/** 未知のコードの表示も試すので、status だけは任意の文字列を許す。 */
type AnyStatus<T> = Omit<T, 'status'> & { status: string }
const templateStep = (id: number) => ({ id, title: `S${id}`, description: null, stepType: 'MANUAL', referenceId: null, referenceUrl: null, deadlineOffsetDays: null, sortOrder: id - 1 }) satisfies WireTemplateStep
const template = (id: number, status: string) => ({
  id, scopeType: 'TEAM', scopeId: 1, name: `T${id}`, description: null, welcomeMessage: null, status, isOrderEnforced: false, deadlineDays: null,
  reminderDaysBefore: null, isAdminNotifiedOnComplete: true, isTimelinePostedOnComplete: false, steps: [templateStep(1), templateStep(2)], version: 0, createdAt: 'd0',
}) satisfies AnyStatus<WireTemplate>
const summary = (over: Partial<AnyStatus<WireProgressSummary>> = {}) => ({
  id: 1, user: { id: 2, displayName: 'U', avatarUrl: null }, templateName: 'T', status: 'IN_PROGRESS', totalSteps: 5, completedSteps: 2,
  completionRate: 40, deadlineAt: 'd1', startedAt: 'd2', completedAt: null, ...over,
}) satisfies AnyStatus<WireProgressSummary>
const progress = (over: Partial<AnyStatus<WireProgressDetail>> = {}) => ({
  id: 1, scopeType: 'TEAM', scopeId: 1, scopeName: 'N', templateName: 'T', welcomeMessage: null, status: 'IN_PROGRESS', totalSteps: 5, completedSteps: 2,
  completionRate: 40, deadlineAt: 'd1', startedAt: 'd2', completedAt: null,
  steps: [{ stepId: 1, title: 'S', description: null, stepType: 'URL', referenceId: null, referenceUrl: 'https://example.com', isCompleted: false, completedAt: null, completionType: null, deadlineAt: null, canComplete: true, isLocked: false }],
  ...over,
}) satisfies AnyStatus<WireProgressDetail>
const listProps = (progresses: unknown[] = []) => ({ progresses, total: progresses.length, page: 0, status: 'ALL' })
const emptyPage = { data: [], meta: { total: 0, page: 0, size: 20, totalPages: 0 } satisfies WirePageMeta }
const STATUSES = ['IN_PROGRESS', 'COMPLETED', 'SKIPPED']

beforeEach(() => {
  vi.resetAllMocks()
  api.listTemplates!.mockResolvedValue(['DRAFT', 'ACTIVE', 'ARCHIVED', 'NEW_CODE'].map((s, i) => template(i, s)))
  api.listProgresses!.mockResolvedValue(emptyPage)
  api.listPresets!.mockResolvedValue([])
  api.listPages!.mockResolvedValue({ data: [{ id: 5, teamId: 1, title: 'P', status: 'PUBLISHED' }] })
  api.listMembers!.mockResolvedValue({ data: [] })
  api.listFields!.mockResolvedValue([])
})

describe.each(locales)('オンボーディングとメンバー紹介（%s）', (locale) => {
  const tx = (key: string, values?: Record<string, string | number>) => text(locale, key, values)
  const ob = (key: string, values?: Record<string, string | number>) => tx(`onboarding.${key}`, values)
  const pf = (key: string) => tx(`memberProfileForm.${key}`)

  it.each([['チーム', TeamOnboarding], ['組織', OrgOnboarding]] as const)('%sのオンボーディング管理', async (_, page) => {
    const { wrapper } = await render(page, locale)
    expect(attr(wrapper, 'title')).toEqual([ob('manage_title')])
    expect(wrapper.findAll('[data-stub="Tab"]').map(e => e.text())).toEqual([ob('tab_templates'), ob('tab_progress')])
    expect(attr(wrapper, 'column')).toEqual([ob('template.name'), ob('status_label'), ob('template.step_count'), ob('template.actions')])
    expect(badges(wrapper)).toEqual([...['DRAFT', 'ACTIVE', 'ARCHIVED'].map(s => ob(`template.status.${s}`)), 'NEW_CODE'])
    expect(attr(wrapper, 'label')).toEqual([ob('template.create')])
    expect(attr(wrapper, 'header')).toEqual([ob('template.create')])

    const builder = wrapper.findComponent({ name: 'OnboardingTemplateBuilder' })
    const save = async () => {
      wrapper.findComponent({ name: 'OnboardingTemplateBuilder' }).vm.$emit('save', { name: 'X', steps: [] })
      await flushPromises()
    }
    expect(builder.exists()).toBe(true)
    await save()
    expect(last('success')).toBe(ob('template.created'))
    await click(wrapper, '[data-icon="pi pi-pencil"]')
    expect(attr(wrapper, 'header')).toEqual([ob('template.edit')])
    await save()
    expect(last('success')).toBe(ob('template.updated'))
    const remind = async () => {
      wrapper.findComponent({ name: 'OnboardingProgressList' }).vm.$emit('remind')
      await flushPromises()
    }
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(last('success')).toBe(ob('template.activated'))
    await click(wrapper, '[data-icon="pi pi-inbox"]')
    expect(last('success')).toBe(ob('template.archived'))
    await remind()
    expect(last('success')).toBe(ob('progress.reminded'))

    for (const n of ['createTemplate', 'updateTemplate', 'activateTemplate', 'archiveTemplate', 'sendReminder']) api[n]!.mockRejectedValue(new Error('x'))
    await save()
    expect(last('error')).toBe(ob('template.save_failed'))
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(last('error')).toBe(ob('template.activate_failed'))
    await click(wrapper, '[data-icon="pi pi-inbox"]')
    expect(last('error')).toBe(ob('template.archive_failed'))
    await remind()
    expect(last('error')).toBe(ob('progress.remind_failed'))
    api.listTemplates!.mockRejectedValue(new Error('x'))
    expect((await render(page, locale)).wrapper.find('[data-empty]').text()).toBe(ob('template.empty'))
    expect(last('error')).toBe(ob('load_failed'))
  })

  it('テンプレートの編集フォーム', async () => {
    const presets = [{ id: 1, name: 'Preset', description: null, category: 'SPORTS', welcomeMessage: null, isOrderEnforced: false, deadlineDays: null, steps: [] }]
    const { wrapper } = await render(OnboardingTemplateBuilder, locale, { presets })
    expect(wrapper.find('p').text()).toBe(ob('builder.from_preset'))
    expect(fields(wrapper)).toEqual([
      [`${ob('template.name')} *`, ob('builder.name_placeholder')], [ob('builder.description'), null], [ob('builder.welcome_message'), null],
      [ob('builder.deadline_days'), ob('builder.not_set')], [ob('builder.reminder_days'), ob('builder.not_set')],
      [ob('builder.enforce_order'), null], [ob('builder.notify_admin'), null], [ob('builder.post_timeline'), null],
      [ob('builder.steps', { count: 0 }), null],
    ])
    expect(wrapper.text()).toContain(ob('builder.steps_empty'))
    expect(attr(wrapper, 'label')).toEqual(['Preset', ob('builder.add_step'), tx('button.cancel'), tx('button.create')])
    await click(wrapper, '[data-icon="pi pi-plus"]')
    expect(wrapper.text()).toContain(ob('builder.steps', { count: 1 }))
    expect(attr(wrapper, 'placeholder').slice(-2)).toEqual([ob('builder.step_title'), ob('builder.step_description')])
    expect(options(wrapper)).toEqual([['MANUAL', 'URL', 'FORM', 'KNOWLEDGE_BASE', 'PROFILE_COMPLETION'].map(k => [ob(`step_type.${k}`), k])])
    const edit = (await render(OnboardingTemplateBuilder, locale, { template: { ...template(1, 'DRAFT'), steps: [] } })).wrapper
    expect(attr(edit, 'label')).toEqual([ob('builder.add_step'), tx('button.cancel'), tx('button.update')])
  })

  it('メンバーの進捗', async () => {
    const { wrapper } = await render(OnboardingProgressList, locale, listProps([...STATUSES, 'NEW_CODE'].map((status, id) => summary({ id, status }))))
    const states = STATUSES.map(s => ob(`progress.status.${s}`))
    expect(options(wrapper)).toEqual([[[ob('progress.all'), 'ALL'], ...STATUSES.map((s, i) => [states[i], s])]])
    expect(attr(wrapper, 'label')).toEqual([ob('progress.remind')])
    expect(attr(wrapper, 'column')).toEqual([ob('progress.member'), ob('progress.rate'), ob('status_label'), ob('progress.deadline'), ob('progress.started_on')])
    expect(badges(wrapper)).toEqual([...states, 'NEW_CODE'])
    wrapper.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'COMPLETED')
    await flushPromises()
    // 絞り込みはサーバー側。部品は選んだ値を親へ伝える
    expect(wrapper.findComponent(OnboardingProgressList).emitted('update:status')).toEqual([['COMPLETED']])
    expect((await render(OnboardingProgressList, locale, listProps())).wrapper.find('[data-empty]').text()).toBe(ob('progress.empty'))
  })

  it('自分のオンボーディング', async () => {
    for (const status of [...STATUSES, 'NEW_CODE']) {
      const { wrapper } = await render(OnboardingChecklist, locale, { progress: progress({ status }) })
      expect(badges(wrapper)).toEqual([status === 'NEW_CODE' ? status : ob(`progress.status.${status}`)])
      expect(wrapper.findAll('p').slice(0, 3).map(p => p.text())).toEqual([ob('checklist.scope_team', { name: 'N' }), ob('checklist.steps_done', { done: 2, total: 5 }), ob('checklist.deadline', { date: 'd1' })])
      if (status !== 'IN_PROGRESS') continue
      expect(wrapper.find('a').text()).toBe(ob('checklist.open_link'))
      expect(attr(wrapper, 'label')).toEqual([ob('checklist.complete')])
    }

    api.listMyProgresses!.mockResolvedValue([progress(), progress({ id: 2, status: 'COMPLETED' })])
    const { wrapper } = await render(MyOnboarding, locale)
    expect(attr(wrapper, 'title')).toEqual([ob('title')])
    expect(wrapper.findAll('h2').map(e => e.text())).toEqual([ob('mine.active_heading'), ob('mine.done_heading')])
    const complete = async () => {
      wrapper.findComponent({ name: 'OnboardingChecklist' }).vm.$emit('complete', 1, 1)
      await flushPromises()
    }
    await complete()
    expect(last('success')).toBe(ob('mine.step_completed'))
    api.completeStep!.mockRejectedValue(new Error('x'))
    await complete()
    expect(last('error')).toBe(ob('mine.step_failed'))
    api.listMyProgresses!.mockRejectedValue(new Error('x'))
    expect(attr((await render(MyOnboarding, locale)).wrapper, 'message')).toEqual([ob('mine.empty')])
    expect(last('error')).toBe(ob('mine.load_failed'))
  })

  it.each([['チーム', TeamProfiles, true], ['組織', OrgProfiles, false]] as const)('%sのメンバー紹介', async (_, page, examples) => {
    const { wrapper } = await render(page, locale)
    await click(wrapper, '[data-icon="pi pi-users"]')
    const list = () => wrapper.findComponent({ name: 'MemberProfileList' })
    const dialog = () => wrapper.findAll('[data-stub="Dialog"]').find(d => d.text().includes(pf('position')))!
    expect(fields(dialog())).toEqual([
      [`${pf('name')} *`, null], [pf('number'), examples ? pf('number_placeholder') : null], [pf('position'), examples ? pf('position_placeholder') : null], [pf('bio'), null],
    ])
    expect(attr(wrapper, 'placeholder')).toContain(pf('bulk_placeholder'))
    expect(pf('bulk_placeholder')).toMatch(/^[^,\n]+,10\n[^,\n]+,11$/)
    const save = async () => {
      await dialog().find('[data-icon="pi pi-check"]').trigger('click')
      await flushPromises()
    }
    list().vm.$emit('create')
    await save()
    expect(last('success')).toBe(pf('created'))
    list().vm.$emit('edit', { id: 1, displayName: 'N' })
    await save()
    expect(last('success')).toBe(pf('updated'))
  })

  it('メンバー一覧とメンバーフィールド', async () => {
    const { wrapper } = await render(MemberProfileList, locale, { profiles: [], editable: true })
    expect(attr(wrapper, 'label')).toEqual([tx('memberProfile.members.add')])
    expect(wrapper.find('p').text()).toBe(tx('memberProfile.members.empty'))
    expect((await render(MemberFields, locale)).wrapper.find('h1').text()).toBe(tx('activity.member_fields.page_title'))
  })

  it('メンバーフィールドの管理', async () => {
    const f = (key: string, values?: Record<string, string | number>) => tx(`memberProfileForm.fields.${key}`, values)
    const af = (key: string) => tx(`activity.member_fields.${key}`)
    const field = { id: 1, fieldName: 'F', fieldType: 'SELECT', isRequired: true, options: '["A"]' }
    api.listFields!.mockResolvedValue([field, { ...field, id: 2, isRequired: false }])
    const { wrapper } = await render(MemberFieldsManager, locale, { scopeType: 'TEAM', scopeId: 's' })
    expect(wrapper.find('span').text()).toBe(f('count', { count: 2 }))
    expect(attr(wrapper, 'column')).toEqual([af('table_name'), af('table_type'), af('table_required'), af('table_actions')])
    expect(wrapper.findAll('[data-column]')[2]!.findAll('span').map(e => e.text())).toEqual([f('required'), f('optional')])
    expect(wrapper.text()).toContain(f('delete_confirm'))
    const save = () => click(wrapper, '[data-icon="pi pi-check"]')
    await click(wrapper, '[data-icon="pi pi-pencil"]')
    expect(fields(wrapper)).toEqual([[`${af('field_name_label')} *`, af('field_name_placeholder')], [f('type'), null], [f('required_check'), null], [f('options'), af('options_placeholder')]])
    await save()
    expect(last('success')).toBe(f('updated'))
    await click(wrapper, '[data-icon="pi pi-plus"]')
    wrapper.findAllComponents({ name: 'InputText' })[0]!.vm.$emit('update:modelValue', 'N')
    await save()
    expect(last('success')).toBe(f('created'))
    const remove = async () => {
      await wrapper.findAll('[data-icon="pi pi-trash"]')[0]!.trigger('click')
      await click(wrapper, '[data-icon="pi pi-trash"]')
    }
    await remove()
    expect(last('success')).toBe(f('deactivated'))
    for (const n of ['updateField', 'deactivateField', 'listFields']) api[n]!.mockRejectedValue(new Error('x'))
    await remove()
    expect(last('error')).toBe(f('delete_failed'))
    await click(wrapper, '[data-icon="pi pi-pencil"]')
    await save()
    expect(last('error')).toBe(f('save_failed'))
    await render(MemberFieldsManager, locale, { scopeType: 'TEAM', scopeId: 's' })
    expect(last('error')).toBe(f('load_failed'))
  })
})

it('日本語の文言は直書きだったときのまま', () => {
  const expected = {
    'onboarding.manage_title': 'オンボーディング管理', 'onboarding.tab_templates': 'テンプレート', 'onboarding.tab_progress': 'メンバー進捗',
    'onboarding.template.name': 'テンプレート名', 'onboarding.template.step_count': 'ステップ数', 'onboarding.template.actions': '操作',
    'onboarding.template.create': 'テンプレート作成', 'onboarding.template.edit': 'テンプレート編集',
    'onboarding.template.status.DRAFT': '下書き', 'onboarding.template.status.ACTIVE': '有効', 'onboarding.template.status.ARCHIVED': 'アーカイブ',
    'onboarding.template.created': 'テンプレートを作成しました', 'onboarding.template.updated': 'テンプレートを更新しました',
    'onboarding.template.activated': 'テンプレートを有効化しました', 'onboarding.template.archived': 'テンプレートをアーカイブしました',
    'onboarding.template.activate_failed': '有効化に失敗しました', 'onboarding.template.archive_failed': 'アーカイブに失敗しました',
    'onboarding.progress.status.IN_PROGRESS': '進行中', 'onboarding.progress.status.COMPLETED': '完了', 'onboarding.progress.status.SKIPPED': 'スキップ',
    'onboarding.progress.remind': '未完了者にリマインダー', 'onboarding.progress.rate': '進捗', 'onboarding.progress.deadline': '期限', 'onboarding.progress.started_on': '開始日',
    'onboarding.checklist.steps_done': '{done} / {total} ステップ完了', 'onboarding.checklist.deadline': '期限: {date}', 'onboarding.checklist.complete': '完了にする',
    'onboarding.mine.active_heading': '進行中', 'onboarding.mine.done_heading': '完了済み',
    'onboarding.builder.deadline_days': '完了期限（日数）', 'onboarding.builder.reminder_days': 'リマインダー（期限N日前）', 'onboarding.builder.steps': 'ステップ（{count}）',
    'onboarding.builder.enforce_order': 'ステップの順序を強制する', 'onboarding.builder.notify_admin': '全ステップ完了時にADMINに通知', 'onboarding.builder.post_timeline': '完了時にタイムラインに自動投稿',
    'onboarding.step_type.MANUAL': '手動チェック', 'onboarding.step_type.URL': 'URL確認', 'onboarding.step_type.FORM': 'フォーム提出',
    'onboarding.step_type.KNOWLEDGE_BASE': 'ナレッジベース', 'onboarding.step_type.PROFILE_COMPLETION': 'プロフィール完了',
    'memberProfileForm.name': '名前', 'memberProfileForm.number': '背番号・番号', 'memberProfileForm.position': '役職・ポジション', 'memberProfileForm.bio': '自己紹介',
    'memberProfileForm.created': 'メンバーを追加しました', 'memberProfileForm.updated': 'メンバーを更新しました', 'memberProfileForm.bulk_placeholder': '田中太郎,10\n鈴木花子,11',
    'activity.member_fields.page_title': 'メンバーフィールド管理', 'memberProfileForm.fields.load_failed': 'フィールド一覧の取得に失敗しました',
    'memberProfileForm.fields.updated': 'フィールドを更新しました', 'memberProfileForm.fields.created': 'フィールドを追加しました', 'memberProfileForm.fields.deactivated': 'フィールドを無効化しました',
    'memberProfileForm.fields.save_failed': '保存に失敗しました', 'memberProfileForm.fields.delete_failed': '削除に失敗しました', 'memberProfileForm.fields.count': '{count} 件のフィールド',
    'memberProfileForm.fields.required': '必須', 'memberProfileForm.fields.optional': '任意', 'memberProfileForm.fields.type': '型', 'memberProfileForm.fields.required_check': '必須項目にする',
    'memberProfileForm.fields.options': '選択肢（1行に1項目）', 'memberProfileForm.fields.delete_confirm': 'このフィールドを削除しますか？この操作は元に戻せません。',
    'onboarding.title': 'オンボーディング',
    'onboarding.load_failed': 'データの取得に失敗しました',
    'onboarding.status_label': 'ステータス',
    'onboarding.template.empty': 'テンプレートがありません',
    'onboarding.template.save_failed': 'テンプレートの保存に失敗しました',
    'onboarding.progress.all': 'すべて',
    'onboarding.progress.reminded': 'リマインダーを送信しました',
    'onboarding.progress.remind_failed': 'リマインダーの送信に失敗しました',
    'onboarding.progress.empty': 'オンボーディング中のメンバーはいません',
    'onboarding.progress.member': 'メンバー',
    'onboarding.checklist.open_link': 'リンクを開く',
    'onboarding.mine.load_failed': 'オンボーディング情報の取得に失敗しました',
    'onboarding.mine.step_completed': 'ステップを完了しました',
    'onboarding.mine.step_failed': 'ステップの完了に失敗しました',
    'onboarding.mine.empty': '現在オンボーディングはありません',
    'onboarding.builder.from_preset': 'プリセットから作成',
    'onboarding.builder.name_placeholder': '新メンバー向けオンボーディング',
    'onboarding.builder.description': '説明',
    'onboarding.builder.not_set': '未設定',
    'onboarding.builder.add_step': 'ステップ追加',
    'onboarding.builder.step_title': 'ステップのタイトル',
    'onboarding.builder.steps_empty': 'ステップを追加してください',
    'memberProfileForm.number_placeholder': '例: 10',
    'memberProfileForm.position_placeholder': '例: FW',
    'memberProfile.members.add': 'メンバー追加', 'memberProfile.members.empty': 'メンバーが登録されていません',
  }
  for (const [key, value] of Object.entries(expected)) expect(text('ja', key), key).toBe(value)
})

it('表示中に言語を変えると選択肢も変わる', async () => {
  const list = await render(OnboardingProgressList, 'ja', listProps())
  const builder = await render(OnboardingTemplateBuilder, 'ja')
  await click(builder.wrapper, '[data-icon="pi pi-plus"]')
  for (const { i18n } of [list, builder]) i18n.global.locale.value = 'de'
  await flushPromises()
  const de = (key: string) => text('de', `onboarding.${key}`)
  expect(options(list.wrapper)[0]).toEqual([[de('progress.all'), 'ALL'], ...STATUSES.map(s => [de(`progress.status.${s}`), s])])
  expect(options(builder.wrapper)[0]).toEqual(['MANUAL', 'URL', 'FORM', 'KNOWLEDGE_BASE', 'PROFILE_COMPLETION'].map(k => [de(`step_type.${k}`), k]))
})
