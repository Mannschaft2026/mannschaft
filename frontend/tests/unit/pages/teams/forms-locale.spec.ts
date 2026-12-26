// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { computed, defineComponent, h, inject, provide, ref, type Ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import TeamForms from '~/pages/teams/[slug]/forms/index.vue'
import OrgForms from '~/pages/organizations/[slug]/forms/index.vue'
import TeamTemplates from '~/pages/teams/[slug]/forms/templates.vue'
import OrgTemplates from '~/pages/organizations/[slug]/forms/templates.vue'
import FormSubmissionForm from '~/components/form/FormSubmissionForm.vue'
import FormSubmissionList from '~/components/form/FormSubmissionList.vue'
import FormTemplateEditor from '~/components/form/FormTemplateEditor.vue'
import FormTemplateList from '~/components/form/FormTemplateList.vue'
import SignatureCanvas from '~/components/form/SignatureCanvas.vue'

/**
 * CMP-260905-2214: フォームの画面と部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込み・コードの訳・言語切替を見る。
 */
const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: computed(() => true), loadPermissions: async () => ({ ok: true }) }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v }))
mockNuxtImport('useFormApi', () => () => Object.fromEntries(['listTemplates', 'getTemplate', 'createTemplate', 'updateTemplate', 'publishTemplate', 'closeTemplate', 'deleteTemplate',
  'listMySubmissions', 'listTemplateSubmissions', 'getSubmission', 'createSubmission', 'updateSubmission', 'deleteSubmission', 'approveSubmission', 'rejectSubmission', 'returnSubmission']
  .map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'forms') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}): string {
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue'],
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'icon', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'onClick': attrs.onClick,
  }, [slots.default?.(), slots.footer?.()]),
})
const NAMES = ['PageHeader', 'Button', 'Tag', 'Dialog', 'InputText', 'InputNumber', 'Textarea', 'Select', 'Checkbox', 'DatePicker', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeDeniedEntry', 'NuxtLink']
/** 列見出しと、行ごとの本文スロットを描く表。 */
const DataTable = defineComponent({
  name: 'DataTable', inheritAttrs: false, props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    provide('rows', computed(() => props.value))
    return () => h('div', [slots.default?.(), props.value.length === 0 ? slots.empty?.() : null])
  },
})
const Column = defineComponent({
  name: 'ColumnStub', inheritAttrs: false,
  setup(_, { attrs, slots }) {
    const rows = inject<Ref<Record<string, unknown>[]>>('rows')!
    return () => h('div', { 'data-column': attrs.header }, rows.value.map(data => h('div', { class: 'cell' }, slots.body ? slots.body({ data }) : String(data[attrs.field as string]))))
  },
})
const Card = defineComponent({ name: 'CardStub', setup: (_, { slots, attrs }) => () => h('div', { ...attrs, class: 'card' }, [slots.title?.(), slots.content?.()]) })

async function render(component: Parameters<typeof mount>[0], locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, { props, global: { plugins: [i18n], stubs: { ...Object.fromEntries(NAMES.map(n => [n, passthrough(n)])), DataTable, Column, Card } } })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function assertClean(wrapper: ReturnType<typeof mount>, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:forms|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

const attr = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const squash = (s: string) => s.replace(/\s+/g, ' ').trim()
const labels = (w: Wrapper) => w.findAll('label').map(l => squash(l.text()))
const column = (w: Wrapper, header: string) => w.findAll('[data-column]').find(c => c.attributes('data-column') === header)!.findAll('.cell')
const tags = (w: Wrapper) => w.findAll('[data-stub="Tag"]').map(e => e.attributes('data-value'))
const options = (w: Wrapper, index = 0) => {
  const list = w.findAllComponents({ name: 'Select' })[index]!.vm.$attrs.options as { label: string, value: string }[]
  return list.map(o => [o.label, o.value])
}
const click = async (w: Wrapper, selector: string) => {
  await w.findAll(selector).at(-1)!.trigger('click')
  await flushPromises()
}
const last = (kind: 'success' | 'error') => notify[kind].mock.lastCall?.[0]

const SCOPE = { scopeType: 'team', scopeId: 's' }
const TYPES = ['TEXT', 'TEXTAREA', 'NUMBER', 'DATE', 'SELECT', 'CHECKBOX', 'FILE']
const SUBMISSION = ['DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED', 'RETURNED']
const TEMPLATE = ['DRAFT', 'PUBLISHED', 'CLOSED']
const template = (id: number, status: string, targetCount: number | null = null) => ({
  id, status, content: { name: `N${id}`, description: null }, stats: { submissionCount: 3, targetCount }, timeline: { deadline: targetCount ? 'D' : null }, createdAt: 'C',
  fields: ['TEXT', 'NUMBER', 'DATE', 'SELECT'].map((fieldType, i) => ({ id: i, fieldKey: `k${i}`, fieldLabel: `L${i}`, fieldType, isRequired: true, sortOrder: i, optionsJson: '["a"]', placeholder: null })),
})
const page = (data: unknown[]) => ({ data, meta: { total: data.length } })

beforeEach(() => {
  vi.resetAllMocks()
  vi.stubGlobal('confirm', vi.fn(() => true))
  api.listTemplates!.mockResolvedValue(page([...TEMPLATE, 'NEW_CODE'].map((s, i) => template(i + 1, s, i === 0 ? 8 : null))))
  api.getTemplate!.mockResolvedValue({ data: template(1, 'PUBLISHED') })
  api.getSubmission!.mockResolvedValue({ data: { values: [] } })
  const rows = page([...SUBMISSION, 'NEW_CODE'].map((status, i) => ({ id: i + 1, status, submittedBy: 7, submissionCountForUser: 2, createdAt: 'C', updatedAt: 'U' })))
  api.listMySubmissions!.mockResolvedValue(rows)
  api.listTemplateSubmissions!.mockResolvedValue(rows)
})
afterEach(() => vi.unstubAllGlobals())

describe.each(locales)('フォーム（%s）', (locale) => {
  const f = (key: string, values?: Record<string, string | number>) => text(locale, `forms.${key}`, values)
  const b = (key: string) => text(locale, `button.${key}`)

  it.each([['チーム', TeamForms], ['組織', OrgForms]] as const)('%sのフォーム一覧', async (_, component) => {
    const { wrapper } = await render(component, locale)
    expect(attr(wrapper, 'title')).toEqual([f('title')])
    expect(attr(wrapper, 'label')).toEqual([f('manage_templates')])
    expect(wrapper.findAll('.card').slice(0, 2).map(c => c.findAll('.justify-between > span').map(s => s.text()))).toEqual([
      [f('submission_count_target', { count: 3, target: 8 }), f('deadline_value', { date: 'D' })], [f('submission_count', { count: 3 })],
    ])
    expect(wrapper.find('h2').text()).toBe(f('my_submissions'))
    api.listTemplates!.mockResolvedValue(page([]))
    expect(attr((await render(component, locale)).wrapper, 'message')).toEqual([f('empty')])
  })

  it.each([['チーム', TeamTemplates], ['組織', OrgTemplates]] as const)('%sのテンプレート管理', async (_, component) => {
    const { wrapper } = await render(component, locale)
    const header = wrapper.findComponent({ name: 'PageHeader' })
    expect([header.vm.$attrs.title, header.vm.$attrs['back-label'] ?? header.vm.$attrs.backLabel]).toEqual([f('templates_title'), f('back_to_forms')])
    expect(attr(wrapper, 'label')[0]).toBe(f('create_template'))
  })

  it('テンプレートの表', async () => {
    const { wrapper } = await render(FormTemplateList, locale, { ...SCOPE, canEdit: true })
    expect(attr(wrapper, 'column')).toEqual(['name', 'description', 'status', 'submissions', 'deadline', 'created', 'actions'].map(k => f(`column.${k}`)))
    expect(labels(wrapper)).toEqual([f('column.status')])
    expect(options(wrapper)).toEqual([[f('template.all'), ''], ...TEMPLATE.map(s => [f(`template_status.${s}`), s])])
    expect(tags(wrapper)).toEqual([...TEMPLATE.map(s => f(`template_status.${s}`)), 'NEW_CODE'])
    expect(column(wrapper, f('column.submissions')).slice(0, 2).map(c => squash(c.text()))).toEqual(['3 / 8', '3'])
    expect(attr(wrapper, 'title')).toEqual([f('template.publish'), f('template.close')])
    for (const [icon, method, ok, ng] of [['send', 'publishTemplate', 'template.published', 'template.publish_failed'], ['lock', 'closeTemplate', 'template.closed', 'template.close_failed'], ['trash', 'deleteTemplate', 'template.deleted', 'delete_failed']] as const) {
      await click(wrapper, `[data-icon="pi pi-${icon}"]`)
      expect(last('success')).toBe(f(ok))
      api[method]!.mockRejectedValue(new Error('x'))
      await click(wrapper, `[data-icon="pi pi-${icon}"]`)
      expect(last('error')).toBe(f(ng))
    }
    expect(globalThis.confirm).toHaveBeenLastCalledWith(f('template.delete_confirm'))
    api.listTemplates!.mockResolvedValue(page([]))
    expect(attr((await render(FormTemplateList, locale, { ...SCOPE, canEdit: false })).wrapper, 'message')).toEqual([f('template.empty')])
  })

  it('提出の表', async () => {
    const { wrapper } = await render(FormSubmissionList, locale, { ...SCOPE, templateId: 1, canManage: true })
    expect(attr(wrapper, 'column')).toEqual(['ID', ...['submitter', 'status', 'attempts', 'created', 'updated', 'actions'].map(k => f(`column.${k}`))])
    expect(column(wrapper, f('column.submitter'))[0]!.text()).toBe(f('submission.user', { id: 7 }))
    expect(tags(wrapper)).toEqual([...SUBMISSION.map(s => f(`submission_status.${s}`)), 'NEW_CODE'])
    expect(attr(wrapper, 'title')).toEqual(['approve', 'reject', 'return'].map(k => f(`submission.${k}`)))
    for (const [icon, method, ok, ng] of [['check', 'approveSubmission', 'submission.approved', 'submission.approve_failed'], ['times', 'rejectSubmission', 'submission.rejected', 'submission.reject_failed'],
      ['replay', 'returnSubmission', 'submission.returned', 'submission.return_failed'], ['trash', 'deleteSubmission', 'submission.deleted', 'delete_failed']] as const) {
      await click(wrapper, `[data-icon="pi pi-${icon}"]`)
      expect(last('success')).toBe(f(ok))
      api[method]!.mockRejectedValue(new Error('x'))
      await click(wrapper, `[data-icon="pi pi-${icon}"]`)
      expect(last('error')).toBe(f(ng))
    }
    expect(globalThis.confirm).toHaveBeenLastCalledWith(f('submission.delete_confirm'))
    api.listMySubmissions!.mockResolvedValue(page([]))
    expect(attr((await render(FormSubmissionList, locale, { ...SCOPE, myOnly: true })).wrapper, 'message')).toEqual([f('submission.empty')])
  })

  it('回答のダイアログ', async () => {
    const { wrapper } = await render(FormSubmissionForm, locale, { ...SCOPE, templateId: 1, visible: false })
    const open = async (props: Record<string, unknown> = {}) => {
      await wrapper.setProps({ visible: false } as never)
      await wrapper.setProps({ visible: true, ...props } as never)
      await flushPromises()
    }
    await open()
    expect(attr(wrapper, 'header')).toEqual([f('answer.submit_title')])
    expect(labels(wrapper)).toEqual(['L0 *', 'L1 *', 'L2 *', 'L3 *', f('answer.submit_now')])
    expect(wrapper.findComponent({ name: 'Select' }).attributes('data-placeholder')).toBe(f('answer.select'))
    expect(attr(wrapper, 'label')).toEqual([b('cancel'), f('answer.submit')])
    // 未入力の数値と日付は null で渡る。zod の英語の既定文ではなく、必須の案内が出ること。
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(wrapper.findAll('small').map(e => e.text())).toEqual([0, 1, 2, 3].map(i => f('answer.required', { label: `L${i}` })))
    const fill = async () => {
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'x')
      wrapper.findComponent({ name: 'InputNumber' }).vm.$emit('update:modelValue', 1)
      wrapper.findComponent({ name: 'DatePicker' }).vm.$emit('update:modelValue', new Date(2026, 0, 1))
      wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 'a')
      await flushPromises()
      await click(wrapper, '[data-icon="pi pi-check"]')
    }
    await fill()
    expect(last('success')).toBe(f('answer.submitted'))
    await open({ submissionId: 5 })
    expect(attr(wrapper, 'header')).toEqual([f('answer.edit_title')])
    expect(attr(wrapper, 'label')).toEqual([b('cancel'), b('update')])
    await fill()
    expect(last('success')).toBe(f('answer.updated'))
    api.getTemplate!.mockRejectedValue(new Error('x'))
    await open()
    expect(last('error')).toBe(f('load_template_failed'))
  })

  it('テンプレートの編集', async () => {
    const e = (key: string, values?: Record<string, string | number>) => f(`editor.${key}`, values)
    const { wrapper } = await render(FormTemplateEditor, locale, { ...SCOPE, visible: true })
    expect(attr(wrapper, 'header')).toEqual([e('create_title')])
    expect(labels(wrapper)).toEqual([`${f('column.name')} *`, f('column.description'), f('column.deadline'), e('target_count'), e('max_per_user'), e('requires_approval'), e('allow_edit'), e('fields')])
    expect(attr(wrapper, 'placeholder')).toEqual([f('column.name'), e('description_placeholder')])
    expect(squash(wrapper.find('p').text())).toBe(e('no_fields'))
    expect(attr(wrapper, 'label')).toEqual([e('add_field'), b('cancel'), b('create')])
    await click(wrapper, '[data-icon="pi pi-check"]')
    await vi.waitFor(() => expect(wrapper.findAll('small').map(x => x.text())).toContain(e('name_required')))
    await click(wrapper, '[data-icon="pi pi-plus"]')
    expect(attr(wrapper, 'placeholder').slice(2)).toEqual([e('field_key'), e('field_label'), e('placeholder')])
    expect(wrapper.text()).toContain(e('field_number', { number: 1 }))
    expect(labels(wrapper).at(-1)).toBe(e('required'))
    expect(options(wrapper)).toEqual(TYPES.map(v => [f(`field_type.${v}`), v]))
    assertClean(wrapper, locale)
    const save = async () => {
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      for (const input of wrapper.findAllComponents({ name: 'InputNumber' })) input.vm.$emit('update:modelValue', 2)
      await flushPromises()
      await click(wrapper, '[data-icon="pi pi-check"]')
    }
    await save()
    await vi.waitFor(() => expect(last('success')).toBe(e('created')))
    await wrapper.setProps({ templateId: 1 } as never)
    await flushPromises()
    expect(attr(wrapper, 'header')).toEqual([e('edit_title')])
    expect(attr(wrapper, 'label')).toEqual([e('add_field'), b('cancel'), b('update')])
    await save()
    await vi.waitFor(() => expect(last('success')).toBe(e('updated')))
    api.getTemplate!.mockRejectedValue(new Error('x'))
    await wrapper.setProps({ templateId: 2 } as never)
    await flushPromises()
    expect(last('error')).toBe(f('load_template_failed'))
  })

  it('署名欄', async () => {
    expect(attr((await render(SignatureCanvas, locale)).wrapper, 'label')).toEqual([f('signature_clear')])
  })
})

it('表示中に言語を変えると、選択肢と状態も切り替わる', async () => {
  const list = await render(FormTemplateList, 'ja', { ...SCOPE, canEdit: true })
  const editor = await render(FormTemplateEditor, 'ja', { ...SCOPE, visible: true })
  await click(editor.wrapper, '[data-icon="pi pi-plus"]')
  for (const r of [list, editor]) (r.i18n.global.locale as unknown as Ref<string>).value = 'de'
  await flushPromises()
  expect(options(list.wrapper)[0]![0]).toBe(text('de', 'forms.template.all'))
  expect(tags(list.wrapper)[0]).toBe(text('de', 'forms.template_status.DRAFT'))
  expect(options(editor.wrapper).map(o => o[0])).toEqual(TYPES.map(v => text('de', `forms.field_type.${v}`)))
  assertClean(list.wrapper, 'de')
  assertClean(editor.wrapper, 'de')
})

// 承認と却下・差戻しは取り違えると業務に響くので、辞書どうしの比較に頼らず6言語の値を直接固定する。
it.each([
  ['ja', '承認', '却下', '差戻し'], ['en', 'Approve', 'Reject', 'Return for changes'], ['zh', '批准', '拒绝', '退回'],
  ['ko', '승인', '반려', '돌려보내기'], ['es', 'Aprobar', 'Rechazar', 'Devolver para corregir'], ['de', 'Genehmigen', 'Ablehnen', 'Zur Überarbeitung zurückgeben'],
] as const)('承認操作の訳（%s）', (locale, ...values) => {
  expect(['approve', 'reject', 'return'].map(k => text(locale, `forms.submission.${k}`))).toEqual(values)
})

// 置き換えで日本語の文言が変わっていないことを、画面にあった文言そのもので固定する。
it('日本語の文言は置き換え前と同じ', () => {
  const flat = (node: Tree, prefix = ''): [string, string][] => Object.entries(node).flatMap(([k, v]) => (typeof v === 'string' ? [[prefix + k, v] as [string, string]] : flat(v, `${prefix}${k}.`)))
  expect(Object.fromEntries(flat(read('ja', 'forms').forms as Tree))).toEqual({
    'title': 'フォーム', 'manage_templates': 'テンプレート管理', 'submission_count': '提出数: {count}', 'submission_count_target': '提出数: {count} / {target}',
    'deadline_value': '期限: {date}', 'empty': '公開中のフォームはありません', 'my_submissions': '自分の提出', 'templates_title': 'フォームテンプレート', 'back_to_forms': 'フォームに戻る',
    'create_template': 'テンプレート作成', 'load_template_failed': 'テンプレート情報の取得に失敗しました', 'delete_failed': '削除に失敗しました', 'signature_clear': 'クリア', 'column.name': 'フォーム名',
    'column.description': '説明', 'column.status': 'ステータス', 'column.submissions': '提出数', 'column.deadline': '期限', 'column.created': '作成日', 'column.updated': '更新日',
    'column.actions': '操作', 'column.submitter': '提出者', 'column.attempts': '提出回数', 'answer.required': '{label}は必須です', 'answer.updated': '回答を更新しました',
    'answer.submitted': '回答を提出しました', 'answer.edit_title': '回答を編集', 'answer.submit_title': '回答を提出', 'answer.select': '選択してください', 'answer.submit_now': 'すぐに提出する',
    'answer.submit': '提出', 'submission.user': 'ユーザー #{id}', 'submission.approved': '提出を承認しました', 'submission.approve_failed': '承認に失敗しました',
    'submission.rejected': '提出を却下しました', 'submission.reject_failed': '却下に失敗しました', 'submission.returned': '提出を差し戻しました', 'submission.return_failed': '差戻しに失敗しました',
    'submission.delete_confirm': 'この提出を削除しますか？', 'submission.deleted': '提出を削除しました', 'submission.approve': '承認', 'submission.reject': '却下', 'submission.return': '差戻し',
    'submission.empty': '提出はありません', 'submission_status.DRAFT': '下書き', 'submission_status.SUBMITTED': '提出済', 'submission_status.APPROVED': '承認済',
    'submission_status.REJECTED': '却下', 'submission_status.RETURNED': '差戻し', 'template.all': '全て', 'template.published': 'フォームを公開しました',
    'template.publish_failed': '公開に失敗しました', 'template.closed': 'フォームを終了しました', 'template.close_failed': '終了に失敗しました', 'template.delete_confirm': 'このテンプレートを削除しますか？',
    'template.deleted': 'テンプレートを削除しました', 'template.publish': '公開', 'template.close': '終了', 'template.empty': 'フォームテンプレートはありません', 'template_status.DRAFT': '下書き',
    'template_status.PUBLISHED': '公開中', 'template_status.CLOSED': '終了', 'editor.name_required': 'フォーム名は必須です', 'editor.min_one': '1以上の値を入力してください',
    'editor.updated': 'テンプレートを更新しました', 'editor.created': 'テンプレートを作成しました', 'editor.edit_title': 'フォームテンプレート編集', 'editor.create_title': 'フォームテンプレート作成',
    'editor.description_placeholder': 'フォームの説明', 'editor.target_count': '目標提出数', 'editor.max_per_user': '最大提出回数/人', 'editor.requires_approval': '承認制',
    'editor.allow_edit': '提出後の編集を許可', 'editor.fields': 'フィールド', 'editor.add_field': 'フィールド追加', 'editor.field_number': 'フィールド {number}', 'editor.field_key': 'フィールドキー',
    'editor.field_label': 'ラベル', 'editor.required': '必須', 'editor.placeholder': 'プレースホルダー', 'editor.no_fields': 'フィールドが追加されていません', 'field_type.TEXT': 'テキスト',
    'field_type.TEXTAREA': 'テキストエリア', 'field_type.NUMBER': '数値', 'field_type.DATE': '日付', 'field_type.SELECT': '選択', 'field_type.CHECKBOX': 'チェックボックス',
    'field_type.FILE': 'ファイル',
  })
})
