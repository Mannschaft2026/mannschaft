import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import Checkbox from 'primevue/checkbox'
import DatePicker from 'primevue/datepicker'
import InputNumber from 'primevue/inputnumber'
import MultiSelect from 'primevue/multiselect'
import Select from 'primevue/select'
import FormSubmissionForm from '~/components/form/FormSubmissionForm.vue'

/** CMP-261226-0551: 回答ダイアログ。モックは API の境界だけで、部品は本物を描く。 */
const api = vi.hoisted(() => ({
  getTemplate: vi.fn(), getSubmission: vi.fn(), createSubmission: vi.fn(), updateSubmission: vi.fn(),
  submitSubmission: vi.fn(), uploadSubmissionFile: vi.fn(), listMySubmissions: vi.fn(),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
const handleApiError = vi.hoisted(() => vi.fn())
mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('useI18n', () => () => ({
  t: (key: string, values?: { date?: string }) => values?.date ? `${key}:${values.date}` : key, te: () => true,
}))

const stubs = {
  Dialog: { props: ['visible', 'header'], emits: ['update:visible'], template: '<section v-if="visible" role="dialog" :data-header="header"><slot /><slot name="footer" /></section>' },
  teleport: true,
}

const TYPES = ['TEXT', 'TEXTAREA', 'NUMBER', 'DATE', 'SELECT', 'CHECKBOX', 'FILE'] as const
type Type = typeof TYPES[number]
const field = (fieldType: Type | 'LABEL', over: Record<string, unknown> = {}) => ({
  id: 100, templateId: 1, fieldKey: fieldType.toLowerCase(), fieldLabel: `L-${fieldType}`, fieldType,
  isRequired: false, sortOrder: 0, autoFillKey: null, optionsJson: fieldType === 'SELECT' ? '["a","b"]' : null, placeholder: null, ...over,
})
const template = (fields: unknown[], editPolicy = { allowEditAfterSubmit: false, autoFillEnabled: false, maxSubmissionsPerUser: 0 }) => ({
  data: { id: 1, content: { name: 'N', description: null }, editPolicy, fields },
})
const value = (fieldType: Type, over: Record<string, unknown> = {}) => ({
  id: 1, submissionId: 5, fieldKey: fieldType.toLowerCase(), fieldType, textValue: null, numberValue: null, dateValue: null,
  fileKey: null, isAutoFilled: false, createdAt: 'C', ...over,
})
const submission = (status: string, values: unknown[] = []) => ({
  data: { id: 5, status, meta: { templateId: 1 }, values },
})

let wrappers: { unmount: () => void }[] = []
async function open(props: Record<string, unknown> = {}) {
  const wrapper = await mountSuspended(FormSubmissionForm, {
    props: { scopeType: 'team', scopeId: 7, templateId: 1, visible: true, ...props },
    global: { stubs },
  })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof open>>
const button = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
async function press(w: Wrapper, id: string) {
  await button(w, id).trigger('click')
  await flushPromises()
}
const controls = (w: Wrapper, key: string) =>
  w.find(`[data-testid="form-field-${key}"]`).findAll('input:not([type="hidden"]), textarea, [role="combobox"]')
    .filter(e => !e.element.closest('[role="dialog"] [data-pc-name="datepicker"] [role="dialog"]'))
const text = (w: Wrapper) => w.find('[data-testid="form-field-text"] input')
function chooseFile(w: Wrapper, file: File) {
  const input = w.find('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  return input.trigger('change')
}
const pdf = (size = 10, name = 'a.pdf', type = 'application/pdf') => {
  const file = new File(['x'], name, { type })
  Object.defineProperty(file, 'size', { value: size })
  return file
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(notify), handleApiError]) fn.mockReset()
  api.getTemplate.mockResolvedValue(template([field('TEXT')]))
  api.createSubmission.mockResolvedValue({ data: { id: 5 } })
  api.updateSubmission.mockResolvedValue({ data: { id: 5 } })
  api.submitSubmission.mockResolvedValue({ data: { id: 5 } })
  api.uploadSubmissionFile.mockResolvedValue('forms/new/key.pdf')
  api.getSubmission.mockResolvedValue(submission('DRAFT'))
  api.listMySubmissions.mockResolvedValue({ data: [], meta: { total: 0 } })
})
afterEach(() => { for (const w of wrappers) w.unmount(); wrappers = [] })

describe('読み込みと入力欄', () => {
  it('visible=true のまま作られても、数値の ID で項目を読み込んで描く', async () => {
    const w = await open()
    expect(api.getTemplate).toHaveBeenCalledExactlyOnceWith('team', 7, 1)
    expect(w.find('[data-testid="form-field-text"]').exists()).toBe(true)
  })

  it.each(TYPES)('%s の入力欄はちょうど1つで、ラベルと関連付く', async (type) => {
    api.getTemplate.mockResolvedValue(template([field(type)]))
    const w = await open()
    const found = controls(w, type.toLowerCase())
    expect(found).toHaveLength(1)
    const id = found[0]!.attributes('id')
    expect(id).toBeTruthy()
    expect(w.find(`[data-testid="form-field-${type.toLowerCase()}"] label`).attributes('for')).toBe(id)
  })

  it('LABEL は入力欄を持たない', async () => {
    api.getTemplate.mockResolvedValue(template([field('LABEL')]))
    const w = await open()
    expect(controls(w, 'label')).toHaveLength(0)
  })

  it.each(['{', '{"a":1}', '[1]', '[]', null])('選択肢が壊れている（%s）ときは案内を出し、画面は落ちない', async (optionsJson) => {
    api.getTemplate.mockResolvedValue(template([field('SELECT', { optionsJson }), field('TEXT')]))
    const w = await open()
    expect(w.find('[data-testid="form-field-select"]').text()).toContain('forms.answer.options_unavailable')
    expect(w.find('[data-testid="form-field-text"]').exists()).toBe(true)
  })

  it('テンプレートの取得に失敗したら、保存・提出を出さず、再試行できる', async () => {
    api.getTemplate.mockRejectedValueOnce(new Error('x'))
    const w = await open()
    expect(notify.error).toHaveBeenCalledWith('forms.load_template_failed')
    expect(button(w, 'form-submission-submit').exists()).toBe(false)
    expect(button(w, 'form-submission-save-draft').exists()).toBe(false)
    await press(w, 'form-submission-load-error-retry')
    expect(button(w, 'form-submission-submit').exists()).toBe(true)
  })

  it('回答の取得に失敗したら、空の回答で上書きする操作を出さない', async () => {
    api.getSubmission.mockRejectedValue(new Error('x'))
    const w = await open({ submissionId: 5 })
    expect(button(w, 'form-submission-submit').exists()).toBe(false)
    expect(button(w, 'form-submission-save-draft').exists()).toBe(false)
  })

  it('開き直したら前の回答と下書き ID が残らない', async () => {
    const w = await open()
    await text(w).setValue('前の回答')
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    expect((text(w).element as HTMLInputElement).value).toBe('')
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
  })

  it('切り替え先の取得に失敗したら、前のフォームの項目を出したままにしない', async () => {
    const w = await open()
    api.getTemplate.mockRejectedValueOnce(new Error('x'))
    await w.setProps({ templateId: 2 })
    await flushPromises()
    expect(w.find('[data-testid="form-field-text"]').exists()).toBe(false)
    expect(button(w, 'form-submission-submit').exists()).toBe(false)
  })

  it('開いている間に別のフォームへ切り替えたら、古い応答で上書きしない', async () => {
    let release!: (v: unknown) => void
    api.getTemplate.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
    api.getTemplate.mockResolvedValueOnce(template([field('NUMBER')]))
    const w = await open()
    await w.setProps({ templateId: 2 })
    await flushPromises()
    release(template([field('TEXT')]))
    await flushPromises()
    expect(w.find('[data-testid="form-field-number"]').exists()).toBe(true)
    expect(w.find('[data-testid="form-field-text"]').exists()).toBe(false)
  })
})

describe('下書き保存と提出', () => {
  it('下書き保存は必須を検査せず、submitImmediately=false で保存し、提出とは違う通知を出して閉じる', async () => {
    api.getTemplate.mockResolvedValue(template([field('TEXT', { isRequired: true })]))
    const w = await open()
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, expect.objectContaining({ templateId: 1, submitImmediately: false }))
    expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.draft_saved')
    expect(w.emitted('saved')).toHaveLength(1)
    expect(w.emitted('update:visible')).toEqual([[false]])
  })

  it('新規の提出は submitImmediately=true で1回だけ作る', async () => {
    const w = await open()
    await text(w).setValue('回答')
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, {
      templateId: 1, submitImmediately: true, values: [{ fieldKey: 'text', fieldType: 'TEXT', textValue: '回答', isAutoFilled: false }],
    })
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.submitted')
  })

  it('連打しても二重に作らない', async () => {
    let release!: (v: unknown) => void
    api.createSubmission.mockImplementation(() => new Promise(resolve => { release = resolve }))
    const w = await open()
    await button(w, 'form-submission-submit').trigger('click')
    await button(w, 'form-submission-submit').trigger('click')
    await button(w, 'form-submission-save-draft').trigger('click')
    release({ data: { id: 5 } })
    await flushPromises()
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
  })

  it.each(TYPES)('必須の %s が未入力なら提出せず、項目の下に案内を出す', async (type) => {
    api.getTemplate.mockResolvedValue(template([field(type, { isRequired: true })]))
    const w = await open()
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).not.toHaveBeenCalled()
    expect(w.find(`[data-testid="form-field-${type.toLowerCase()}"] [role="alert"]`).text())
      .toBe(type === 'CHECKBOX' ? 'forms.answer.checkbox_required' : 'forms.answer.required')
  })

  it('チェックボックスはオン・オフを "true" / "false" で送る', async () => {
    api.getTemplate.mockResolvedValue(template([field('CHECKBOX')]))
    const w = await open()
    await press(w, 'form-submission-submit')
    expect(api.createSubmission.mock.calls[0]![2].values[0].textValue).toBe('false')
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    await w.findComponent(Checkbox).find('input').trigger('change')
    await press(w, 'form-submission-submit')
    expect(api.createSubmission.mock.calls[1]![2].values[0].textValue).toBe('true')
  })

  it('数値・日付・選択を対応する列で送る', async () => {
    api.getTemplate.mockResolvedValue(template([field('NUMBER'), field('DATE'), field('SELECT')]))
    const w = await open()
    w.findComponent(InputNumber).vm.$emit('update:modelValue', 3)
    w.findComponent(DatePicker).vm.$emit('update:modelValue', new Date(2026, 0, 2))
    w.findComponent(Select).vm.$emit('update:modelValue', 'b')
    await flushPromises()
    await press(w, 'form-submission-submit')
    expect(api.createSubmission.mock.calls[0]![2].values).toEqual([
      { fieldKey: 'number', fieldType: 'NUMBER', numberValue: 3, isAutoFilled: false },
      { fieldKey: 'date', fieldType: 'DATE', dateValue: '2026-01-02', isAutoFilled: false },
      { fieldKey: 'select', fieldType: 'SELECT', textValue: 'b', isAutoFilled: false },
    ])
  })

  it.each(['DRAFT', 'RETURNED'])('%s を開くと回答が入り、提出は PUT のあと submit する', async (status) => {
    api.getSubmission.mockResolvedValue(submission(status, [value('TEXT', { textValue: '前の回答' })]))
    const w = await open({ submissionId: 5 })
    expect((text(w).element as HTMLInputElement).value).toBe('前の回答')
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).not.toHaveBeenCalled()
    expect(api.updateSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 5, expect.objectContaining({ submitImmediately: false }))
    expect(api.submitSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 5)
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.submitted')
  })

  it('下書きを開いて下書き保存すると PUT だけ', async () => {
    api.getSubmission.mockResolvedValue(submission('DRAFT'))
    const w = await open({ submissionId: 5 })
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission).toHaveBeenCalledTimes(1)
    expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.draft_saved')
  })

  it('提出済みの編集は「更新」だけで、添付の差し替えと外すは出さず、添付を保持する', async () => {
    api.getTemplate.mockResolvedValue(template([field('FILE'), field('TEXT')], { allowEditAfterSubmit: true, autoFillEnabled: false, maxSubmissionsPerUser: 0 }))
    api.getSubmission.mockResolvedValue(submission('SUBMITTED', [value('FILE', { fileKey: 'forms/x/old.pdf' })]))
    const w = await open({ submissionId: 5 })
    expect(button(w, 'form-submission-submit').exists()).toBe(false)
    expect(button(w, 'form-submission-save-draft').exists()).toBe(false)
    expect(w.find('input[type="file"]').exists()).toBe(false)
    expect(button(w, 'form-file-remove-file').exists()).toBe(false)
    expect(w.find('[data-testid="form-field-file"]').text()).toContain('forms.file.attached')
    await press(w, 'form-submission-update')
    expect(api.updateSubmission.mock.calls[0]![3].values[0]).toEqual({ fieldKey: 'file', fieldType: 'FILE', fileKey: 'forms/x/old.pdf', isAutoFilled: false })
    expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.updated')
  })

  it('テンプレートに無い項目の回答は、保存で消さない', async () => {
    api.getSubmission.mockResolvedValue(submission('DRAFT', [value('NUMBER', { numberValue: 4 })]))
    const w = await open({ submissionId: 5 })
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission.mock.calls[0]![3].values).toContainEqual(expect.objectContaining({ fieldKey: 'number', numberValue: 4 }))
  })
})

describe('添付ファイル', () => {
  beforeEach(() => { api.getTemplate.mockResolvedValue(template([field('FILE'), field('TEXT')])) })

  it('新規の提出は 下書き作成→アップロード→PUT→submit の順', async () => {
    const order: string[] = []
    for (const name of ['createSubmission', 'uploadSubmissionFile', 'updateSubmission', 'submitSubmission'] as const) {
      const result = name === 'uploadSubmissionFile' ? 'forms/new/key.pdf' : { data: { id: 5 } }
      api[name].mockImplementation(async () => { order.push(name); return result })
    }
    const w = await open()
    const file = pdf()
    await chooseFile(w, file)
    await press(w, 'form-submission-submit')
    expect(order).toEqual(['createSubmission', 'uploadSubmissionFile', 'updateSubmission', 'submitSubmission'])
    expect(api.createSubmission.mock.calls[0]![2].submitImmediately).toBe(false)
    expect(api.uploadSubmissionFile).toHaveBeenCalledWith('team', 7, 5, 'file', file)
    expect(api.updateSubmission.mock.calls[0]![3].values[0].fileKey).toBe('forms/new/key.pdf')
  })

  it.each(['uploadSubmissionFile', 'updateSubmission', 'submitSubmission'] as const)('%s が失敗したら提出したことにせず、入力を残し、再試行で下書きを増やさない', async (failing) => {
    api[failing].mockRejectedValueOnce(Object.assign(new Error('x'), { statusCode: 400 }))
    const w = await open()
    await text(w).setValue('残る回答')
    await chooseFile(w, pdf())
    await press(w, 'form-submission-submit')
    expect(notify.success).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toBeUndefined()
    expect((text(w).element as HTMLInputElement).value).toBe('残る回答')
    expect(w.find('[data-testid="form-field-file"]').text()).toContain('forms.file.attached')
    if (failing !== 'submitSubmission') expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.warn.mock.calls.flat().concat(notify.error.mock.calls.flat())).toContain('forms.answer.draft_kept')
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.submitSubmission.mock.calls.at(-1)).toEqual(['team', 7, 5])
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.submitted')
  })

  it('submit の応答が取れなかったら提出を取り直し、提出済みなら成功にする', async () => {
    api.submitSubmission.mockRejectedValue(new Error('network'))
    api.getSubmission.mockResolvedValue(submission('SUBMITTED'))
    const w = await open()
    await chooseFile(w, pdf())
    await press(w, 'form-submission-submit')
    expect(api.getSubmission).toHaveBeenCalledWith('team', 7, 5)
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.submitted')
    expect(w.emitted('update:visible')).toEqual([[false]])
  })

  it('submit の応答が取れず、取り直しも失敗したら、確認できなかったと案内する', async () => {
    api.submitSubmission.mockRejectedValue(new Error('network'))
    api.getSubmission.mockRejectedValue(new Error('network'))
    const w = await open()
    await chooseFile(w, pdf())
    await press(w, 'form-submission-submit')
    expect(notify.success).not.toHaveBeenCalled()
    expect(notify.warn).toHaveBeenCalledWith('forms.answer.submit_unknown')
    expect(w.emitted('update:visible')).toBeUndefined()
  })

  it('添付の無い新規の提出で応答が取れなければ、確認できなかったと案内して入力を残す', async () => {
    api.createSubmission.mockRejectedValue(new Error('network'))
    const w = await open()
    await text(w).setValue('回答')
    await press(w, 'form-submission-submit')
    expect(notify.warn).toHaveBeenCalledWith('forms.answer.submit_unknown')
    expect(w.emitted('saved')).toHaveLength(1)
    expect((text(w).element as HTMLInputElement).value).toBe('回答')
  })

  it('保存済みの添付は保持し、「外す」を押したときだけ除く', async () => {
    api.getSubmission.mockResolvedValue(submission('DRAFT', [value('FILE', { fileKey: 'forms/x/old.pdf' })]))
    const kept = await open({ submissionId: 5 })
    await press(kept, 'form-submission-save-draft')
    expect(api.updateSubmission.mock.calls[0]![3].values[0].fileKey).toBe('forms/x/old.pdf')
    const removed = await open({ submissionId: 5 })
    await press(removed, 'form-file-remove-file')
    await press(removed, 'form-submission-save-draft')
    expect(api.updateSubmission.mock.calls[1]![3].values[0].fileKey).toBeUndefined()
  })

  it('差し替えに失敗したら元の添付を残す', async () => {
    api.getSubmission.mockResolvedValue(submission('DRAFT', [value('FILE', { fileKey: 'forms/x/old.pdf' })]))
    api.uploadSubmissionFile.mockRejectedValue(new Error('x'))
    const w = await open({ submissionId: 5 })
    await chooseFile(w, pdf(10, 'new.pdf'))
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission).not.toHaveBeenCalled()
    await press(w, 'form-file-remove-file')
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission.mock.calls[0]![3].values[0].fileKey).toBe('forms/x/old.pdf')
  })

  it.each([
    [10 * 1024 * 1024, 'application/pdf', null],
    [10 * 1024 * 1024 + 1, 'application/pdf', 'forms.file.too_large'],
    [10, 'text/plain', 'forms.file.invalid_type'],
    [10, 'image/webp', null],
  ])('%s バイト・%s の判定', async (size, type, message) => {
    const w = await open()
    await chooseFile(w, pdf(size, 'f', type))
    const zone = w.find('[data-testid="form-field-file"]')
    if (message) expect(zone.find('[role="alert"]').text()).toBe(message)
    else expect(zone.find('[role="alert"]').exists()).toBe(false)
    await press(w, 'form-submission-save-draft')
    expect(api.uploadSubmissionFile).toHaveBeenCalledTimes(message ? 0 : 1)
  })
})

describe('提出内容の見直し', () => {
  const policy = (allowEditAfterSubmit: boolean) => ({ allowEditAfterSubmit, autoFillEnabled: false, maxSubmissionsPerUser: 0 })
  const header = (w: Wrapper) => w.find('[role="dialog"]').attributes('data-header')

  it.each([
    [false, 'forms.submission.detail_title', 'Close'],
    [true, 'forms.answer.edit_title', 'Cancel'],
  ])('提出後の編集の許可=%s の見出しと閉じるボタン', async (allow, title, label) => {
    api.getTemplate.mockResolvedValue(template([field('TEXT')], policy(allow)))
    api.getSubmission.mockResolvedValue(submission('SUBMITTED', [value('TEXT', { textValue: 'x' })]))
    const w = await open({ submissionId: 5 })
    expect(header(w)).toBe(title)
    expect(button(w, 'form-submission-close').text()).toBe(label)
    expect(button(w, 'form-submission-update').exists()).toBe(allow)
    await press(w, 'form-submission-close')
    expect(w.emitted('update:visible')).toEqual([[false]])
  })
})

describe('署名の添付（H1: fieldKey に signature を含む項目）', () => {
  const png = (size: number) => pdf(size, 's.png', 'image/png')
  const zone = (w: Wrapper, key: string) => w.find(`[data-testid="form-field-${key}"]`)

  it.each(['signature', 'my_SIGNATURE_2'])('%s は PNG だけを受け付け、案内も切り替える', async (key) => {
    api.getTemplate.mockResolvedValue(template([field('FILE', { fieldKey: key })]))
    const w = await open()
    expect(w.find('input[type="file"]').attributes('accept')).toBe('image/png')
    expect(zone(w, key).text()).toContain('forms.file.signature_hint')
  })

  it.each([
    [500 * 1024, 'image/png', null],
    [500 * 1024 + 1, 'image/png', 'forms.file.signature_too_large'],
    [10, 'application/pdf', 'forms.file.signature_invalid_type'],
    [10, 'image/jpeg', 'forms.file.signature_invalid_type'],
  ])('%s バイト・%s の判定', async (size, type, message) => {
    api.getTemplate.mockResolvedValue(template([field('FILE', { fieldKey: 'signature' })]))
    const w = await open()
    await chooseFile(w, type === 'image/png' ? png(size) : pdf(size, 'f', type))
    if (message) expect(zone(w, 'signature').find('[role="alert"]').text()).toBe(message)
    else expect(zone(w, 'signature').find('[role="alert"]').exists()).toBe(false)
    await press(w, 'form-submission-save-draft')
    expect(api.uploadSubmissionFile).toHaveBeenCalledTimes(message ? 0 : 1)
  })

  it('種類が SIGNATURE でもキーに signature が無ければ通常の添付（BE はキーで判定する）', async () => {
    api.getTemplate.mockResolvedValue(template([field('FILE', { fieldKey: 'sign', fieldType: 'SIGNATURE' })]))
    const w = await open()
    expect(w.find('input[type="file"]').attributes('accept')).toContain('application/pdf')
    await chooseFile(w, pdf(1024 * 1024))
    expect(zone(w, 'sign').find('[role="alert"]').exists()).toBe(false)
  })
})

describe('保存中の入力欄（H2）', () => {
  const ALL = [...TYPES]
  const isDisabled = (e: { attributes: (name: string) => string | undefined }) =>
    e.attributes('disabled') !== undefined || e.attributes('aria-disabled') === 'true'
  const states = (w: Wrapper) => Object.fromEntries(ALL.map((type) => {
    const found = controls(w, type.toLowerCase())
    return [type, found.length > 0 && found.every(isDisabled)]
  }))
  const all = (flag: boolean) => Object.fromEntries(ALL.map(type => [type, flag]))

  it.each(['form-submission-save-draft', 'form-submission-submit'])('%s の間は全項目が無効で、失敗したら入力を残して再び編集できる', async (action) => {
    api.getTemplate.mockResolvedValue(template(ALL.map(type => field(type))))
    let fail!: (e: unknown) => void
    api.createSubmission.mockImplementation(() => new Promise((_, reject) => { fail = reject }))
    const w = await open()
    await text(w).setValue('残る回答')
    expect(states(w)).toEqual(all(false))
    await press(w, action)
    expect(states(w)).toEqual(all(true))
    fail(Object.assign(new Error('x'), { statusCode: 400 }))
    await flushPromises()
    expect(states(w)).toEqual(all(false))
    expect((text(w).element as HTMLInputElement).value).toBe('残る回答')
  })
})

describe('不正なファイルを選んだとき（H3）', () => {
  const zone = (w: Wrapper) => w.find('[data-testid="form-field-file"]')
  const alert = (w: Wrapper) => zone(w).find('[role="alert"]')
  const bad = () => pdf(10, 'bad.txt', 'text/plain')

  beforeEach(() => {
    api.getTemplate.mockResolvedValue(template([field('FILE'), field('TEXT')]))
    api.getSubmission.mockResolvedValue(submission('DRAFT', [value('FILE', { fileKey: 'forms/x/old.pdf' })]))
  })

  it.each(['form-submission-save-draft', 'form-submission-submit'])('必須でなくても %s を止め、理由を出し続ける', async (action) => {
    const w = await open()
    await chooseFile(w, bad())
    await press(w, action)
    await press(w, action)
    expect(api.createSubmission).not.toHaveBeenCalled()
    expect(api.uploadSubmissionFile).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toBeUndefined()
    expect(alert(w).text()).toBe('forms.file.invalid_type')
  })

  it('直前に選んだ未送信のファイルは取り消し、選び直すと解ける', async () => {
    const w = await open()
    await chooseFile(w, pdf(10, 'first.pdf'))
    await chooseFile(w, bad())
    expect(zone(w).text()).not.toContain('first.pdf')
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).not.toHaveBeenCalled()
    const next = pdf(10, 'next.pdf')
    await chooseFile(w, next)
    expect(alert(w).exists()).toBe(false)
    await press(w, 'form-submission-save-draft')
    expect(api.uploadSubmissionFile).toHaveBeenCalledExactlyOnceWith('team', 7, 5, 'file', next)
  })

  it('何も添付が無くても「外す」が出て、押すと解ける', async () => {
    const w = await open()
    await chooseFile(w, bad())
    await press(w, 'form-file-remove-file')
    expect(alert(w).exists()).toBe(false)
    expect(button(w, 'form-file-remove-file').exists()).toBe(false)
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
  })

  it('保存済みの添付だけのときの「外す」は、不正な状態だけを解き、添付は残す', async () => {
    const w = await open({ submissionId: 5 })
    await chooseFile(w, bad())
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission).not.toHaveBeenCalled()
    await press(w, 'form-file-remove-file')
    expect(alert(w).exists()).toBe(false)
    expect(zone(w).text()).toContain('forms.file.attached')
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission.mock.calls[0]![3].values[0].fileKey).toBe('forms/x/old.pdf')
  })
})

describe('テンプレートに無い項目の回答（G7）', () => {
  it('キーごとに最後の1件にまとめ、FILE/SIGNATURE 以外の fileKey を落とす', async () => {
    api.getSubmission.mockResolvedValue(submission('DRAFT', [
      value('NUMBER', { numberValue: 1 }),
      value('NUMBER', { numberValue: 2, fileKey: 'forms/x/stray.pdf' }),
      value('FILE', { fieldKey: 'gone', fileKey: 'forms/x/gone.pdf' }),
      value('FILE', { fieldKey: 'sig', fieldType: 'SIGNATURE', fileKey: 'forms/x/sig.png' }),
    ]))
    const w = await open({ submissionId: 5 })
    await press(w, 'form-submission-save-draft')
    const sent = api.updateSubmission.mock.calls[0]![3].values.slice(1) as Record<string, unknown>[]
    expect(sent.map(v => [v.fieldKey, v.numberValue, v.fileKey])).toEqual([
      ['number', 2, undefined],
      ['gone', undefined, 'forms/x/gone.pdf'],
      ['sig', undefined, 'forms/x/sig.png'],
    ])
  })
})

describe('複数選択の項目（K2）', () => {
  const multi = (over: Record<string, unknown> = {}) => field('TEXT', {
    fieldKey: 'multi', fieldLabel: 'L-multi', fieldType: 'MULTI_SELECT', optionsJson: '["赤","青"]', ...over,
  })
  const stored = (textValue: string | null) => value('TEXT', { fieldKey: 'multi', fieldType: 'MULTI_SELECT', textValue })
  const select = (w: Wrapper) => w.findComponent(MultiSelect)
  const sentText = () => api.updateSubmission.mock.calls[0]![3].values[0].textValue

  async function openStored(textValue: string | null, over: Record<string, unknown> = {}) {
    api.getTemplate.mockResolvedValue(template([multi(over)]))
    api.getSubmission.mockResolvedValue(submission('DRAFT', [stored(textValue)]))
    return open({ submissionId: 5 })
  }

  it('複数選択の入力を出し、ラベルと関連付け、JSON の文字列配列で送る', async () => {
    api.getTemplate.mockResolvedValue(template([multi()]))
    const w = await open()
    expect(select(w).exists()).toBe(true)
    expect(select(w).props('options')).toEqual(['赤', '青'])
    const label = w.find('[data-testid="form-field-multi"] label')
    expect(w.find(`[data-testid="form-field-multi"] [id="${label.attributes('for')}"]`).exists()).toBe(true)
    select(w).vm.$emit('update:modelValue', ['赤', '青'])
    await flushPromises()
    await press(w, 'form-submission-submit')
    expect(api.createSubmission.mock.calls[0]![2].values[0].textValue).toBe('["赤","青"]')
  })

  it('保存済みの値を選択状態で出し、触らなければそのまま送る', async () => {
    const w = await openStored('["青"]')
    expect(select(w).props('modelValue')).toEqual(['青'])
    await press(w, 'form-submission-save-draft')
    expect(sentText()).toBe('["青"]')
  })

  it.each([[[]], [null]])('空の選択（%j）は未回答扱いで、必須なら提出できない', async (cleared) => {
    const w = await openStored('["青"]', { isRequired: true })
    select(w).vm.$emit('update:modelValue', cleared)
    await flushPromises()
    await press(w, 'form-submission-submit')
    expect(w.text()).toContain('forms.answer.required')
    expect(api.updateSubmission).not.toHaveBeenCalled()
    await press(w, 'form-submission-save-draft')
    expect(sentText()).toBe('')
  })

  it('保存済みの "[]" は未回答扱い', async () => {
    const w = await openStored('[]', { isRequired: true })
    await press(w, 'form-submission-submit')
    expect(w.text()).toContain('forms.answer.required')
  })

  it('選択肢に無い保存済みの値も出して、黙って落とさない', async () => {
    const w = await openStored('["緑","赤"]')
    expect(select(w).props('options')).toEqual(['赤', '青', '緑'])
    expect(select(w).props('modelValue')).toEqual(['緑', '赤'])
    await press(w, 'form-submission-save-draft')
    expect(sentText()).toBe('["緑","赤"]')
  })

  it.each(['緑', '{"a":1}', '[1]'])('壊れた保存値 %s は落ちずに原文を示し、触らなければそのまま送る', async (raw) => {
    const w = await openStored(raw)
    expect(select(w).props('modelValue')).toEqual([])
    expect(w.find('[data-testid="form-field-multi"]').text()).toContain('forms.answer.multi_value_unreadable')
    await press(w, 'form-submission-save-draft')
    expect(sentText()).toBe(raw)
  })

  it('選択肢の定義が壊れていても案内を出し、画面は落ちない', async () => {
    const w = await openStored(null, { optionsJson: '{' })
    expect(w.find('[data-testid="form-field-multi"]').text()).toContain('forms.answer.options_unavailable')
  })
})

describe('0バイトのファイル（K3）', () => {
  it.each([
    ['file', 'application/pdf'],
    ['signature', 'image/png'],
  ])('%s は選んだ時点で断り、下書きを作らない', async (fieldKey, type) => {
    api.getTemplate.mockResolvedValue(template([field('FILE', { fieldKey })]))
    const w = await open()
    await chooseFile(w, pdf(0, 'empty', type))
    expect(w.find(`[data-testid="form-field-${fieldKey}"]`).text()).toContain('forms.file.empty')
    await press(w, 'form-submission-save-draft')
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).not.toHaveBeenCalled()
    expect(api.uploadSubmissionFile).not.toHaveBeenCalled()
  })
})

const offline = () => new Error('[POST] "/x": <no response> Failed to fetch')
const rejected = (statusCode: number) => Object.assign(new Error(String(statusCode)), { statusCode })
const notice = (w: Wrapper) => w.find('[data-testid="form-submission-notice"]')
const typed = (w: Wrapper) => (text(w).element as HTMLInputElement).value
const mine = (...rowsOf: [number, string, unknown[]?][]) => ({
  data: rowsOf.map(([id, status, values = []]) => ({ id, status, values })), meta: { total: rowsOf.length },
})
const answered = (textValue: string) => [value('TEXT', { textValue })]

describe('承認・却下の後（M2）', () => {
  it.each(['APPROVED', 'REJECTED'])('%s は編集の許可があっても閲覧だけ', async (status) => {
    api.getTemplate.mockResolvedValue(template([field('TEXT')], { allowEditAfterSubmit: true, autoFillEnabled: false, maxSubmissionsPerUser: 0 }))
    api.getSubmission.mockResolvedValue(submission(status, [value('TEXT', { textValue: '前' })]))
    const w = await open({ submissionId: 5 })
    expect(button(w, 'form-submission-update').exists()).toBe(false)
    expect(text(w).attributes('disabled')).toBeDefined()
    expect(w.find('[role="dialog"]').attributes('data-header')).toBe('forms.submission.detail_title')
  })

  it.each(['APPROVED', 'REJECTED'])('編集中に %s になって 409 なら、理由を出して入力は残す', async (status) => {
    api.getTemplate.mockResolvedValue(template([field('TEXT')], { allowEditAfterSubmit: true, autoFillEnabled: false, maxSubmissionsPerUser: 0 }))
    api.getSubmission.mockResolvedValueOnce(submission('SUBMITTED')).mockResolvedValue(submission(status))
    api.updateSubmission.mockRejectedValue(rejected(409))
    const w = await open({ submissionId: 5 })
    await text(w).setValue('直した')
    await press(w, 'form-submission-update')
    expect(notify.warn).toHaveBeenCalledWith('forms.answer.update_locked')
    expect(notice(w).text()).toContain('forms.answer.update_locked')
    expect(typed(w)).toBe('直した')
    expect(button(w, 'form-submission-update').attributes('disabled')).toBeDefined()
    expect(notify.success).not.toHaveBeenCalled()
    expect(w.emitted('saved')).toHaveLength(1)
  })
})

describe('別のタブで提出済みになった下書き（N2）', () => {
  it.each(['form-submission-save-draft', 'form-submission-submit'])('%s は上書きせず、提出済みと伝える', async (action) => {
    api.getSubmission.mockResolvedValueOnce(submission('DRAFT')).mockResolvedValue(submission('SUBMITTED'))
    const w = await open({ submissionId: 5 })
    await text(w).setValue('古いタブ')
    await press(w, action)
    expect(api.updateSubmission).not.toHaveBeenCalled()
    expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.warn).toHaveBeenCalledExactlyOnceWith('forms.answer.already_submitted')
    expect(notice(w).text()).toContain('forms.answer.already_submitted')
    expect(typed(w)).toBe('古いタブ')
    expect(w.emitted('saved')).toHaveLength(1)
    expect(w.emitted('update:visible')).toBeUndefined()
  })

  it('保存の途中で提出済みになって 409 でも、下書きが残っているとは言わない', async () => {
    api.getSubmission.mockResolvedValueOnce(submission('DRAFT')).mockResolvedValueOnce(submission('DRAFT')).mockResolvedValue(submission('SUBMITTED'))
    api.submitSubmission.mockRejectedValue(rejected(409))
    const w = await open({ submissionId: 5 })
    await press(w, 'form-submission-submit')
    expect(notify.warn).toHaveBeenCalledExactlyOnceWith('forms.answer.already_submitted')
  })
})

describe('応答の無い失敗の後の再試行（N3）', () => {
  const failOnce = async (action = 'form-submission-save-draft') => {
    api.listMySubmissions.mockResolvedValueOnce(mine([3, 'DRAFT']))
    api.createSubmission.mockRejectedValueOnce(offline())
    const w = await open()
    await text(w).setValue('回答')
    await press(w, action)
    return w
  }

  it('直前の失敗でできた下書きがあれば、2件目を作らず更新する', async () => {
    const w = await failOnce()
    api.listMySubmissions.mockResolvedValueOnce(mine([9, 'DRAFT', answered('回答')], [3, 'DRAFT']))
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.updateSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 9, expect.anything())
  })

  it('失敗の後に入力を直してから再試行しても、失敗した時点の内容で引き継ぎ、直した内容で更新する', async () => {
    const w = await failOnce()
    await text(w).setValue('直した回答')
    api.listMySubmissions.mockResolvedValueOnce(mine([9, 'DRAFT', answered('回答')], [3, 'DRAFT']))
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.updateSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 9, expect.objectContaining({
      values: [{ fieldKey: 'text', fieldType: 'TEXT', textValue: '直した回答', isAutoFilled: false }],
    }))
  })

  it('サーバーの形（数値の桁・日付・空欄の null）が違っても、同じ内容なら引き継ぐ', async () => {
    api.getTemplate.mockResolvedValue(template([field('TEXT'), field('NUMBER'), field('DATE'), field('SELECT'), field('CHECKBOX')]))
    api.listMySubmissions.mockResolvedValueOnce(mine())
    api.createSubmission.mockRejectedValueOnce(offline())
    const w = await open()
    w.findComponent(InputNumber).vm.$emit('update:modelValue', 3)
    w.findComponent(DatePicker).vm.$emit('update:modelValue', new Date(2026, 0, 2))
    await flushPromises()
    await press(w, 'form-submission-save-draft')
    api.listMySubmissions.mockResolvedValueOnce(mine([9, 'DRAFT', [
      value('CHECKBOX', { textValue: 'false' }),
      value('NUMBER', { numberValue: Number('3.0000') }),
      value('DATE', { dateValue: '2026-01-02' }),
      value('TEXT'),
      value('SELECT', { textValue: '' }),
    ]]))
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.updateSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 9, expect.anything())
  })

  it('添付を付ける前に失敗した下書きは、引き継いでから添付する', async () => {
    api.getTemplate.mockResolvedValue(template([field('FILE'), field('TEXT')]))
    api.listMySubmissions.mockResolvedValueOnce(mine())
    api.createSubmission.mockRejectedValueOnce(offline())
    const w = await open()
    await text(w).setValue('回答')
    await chooseFile(w, pdf())
    await press(w, 'form-submission-submit')
    api.listMySubmissions.mockResolvedValueOnce(mine([9, 'DRAFT', [value('FILE'), ...answered('回答')]]))
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.uploadSubmissionFile).toHaveBeenCalledExactlyOnceWith('team', 7, 9, 'file', expect.anything())
    expect(api.submitSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 9)
  })

  it.each(['form-submission-save-draft', 'form-submission-submit'])('内容の違う下書きだけなら、%s は上書きも新規作成もせず案内する', async (action) => {
    const w = await failOnce(action)
    api.listMySubmissions.mockResolvedValueOnce(mine([9, 'DRAFT', answered('別の画面の回答')], [3, 'DRAFT']))
    await press(w, action)
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.updateSubmission).not.toHaveBeenCalled()
    expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.warn).toHaveBeenLastCalledWith('forms.answer.other_draft')
    expect(notice(w).text()).toContain('forms.answer.other_draft')
    expect(typed(w)).toBe('回答')
    expect(w.emitted('saved')?.length).toBeGreaterThan(0)
    expect(w.emitted('update:visible')).toBeUndefined()
    expect(button(w, 'form-submission-save-draft').attributes('disabled')).toBeDefined()
  })

  it('下書きが複数あれば、同じ内容のものだけを選ぶ', async () => {
    const w = await failOnce()
    api.listMySubmissions.mockResolvedValueOnce(mine([11, 'DRAFT', answered('別の回答')], [9, 'DRAFT', answered('回答')]))
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.updateSubmission).toHaveBeenCalledExactlyOnceWith('team', 7, 9, expect.anything())
  })

  it('送った内容が提出まで届いていれば、後からできた別の下書きがあっても提出済みと伝える', async () => {
    const w = await failOnce('form-submission-submit')
    api.listMySubmissions.mockResolvedValueOnce(mine([11, 'DRAFT', answered('別の回答')], [9, 'SUBMITTED', answered('回答')]))
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(api.updateSubmission).not.toHaveBeenCalled()
    expect(notify.warn).toHaveBeenLastCalledWith('forms.answer.already_submitted')
  })

  it('前からある下書き（別のタブ）は上書きせず、新しく作る', async () => {
    const w = await failOnce()
    api.listMySubmissions.mockResolvedValueOnce(mine([3, 'DRAFT']))
    await press(w, 'form-submission-save-draft')
    expect(api.updateSubmission).not.toHaveBeenCalled()
    expect(api.createSubmission).toHaveBeenCalledTimes(2)
  })

  it('直前の提出が届いていたら、作り直さずに提出済みと伝える', async () => {
    const w = await failOnce('form-submission-submit')
    api.listMySubmissions.mockResolvedValueOnce(mine([9, 'SUBMITTED'], [3, 'DRAFT']))
    await press(w, 'form-submission-submit')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(notify.warn).toHaveBeenCalledWith('forms.answer.already_submitted')
  })

  it('確かめられないときは作らず案内する', async () => {
    const w = await failOnce()
    api.listMySubmissions.mockRejectedValueOnce(offline())
    await press(w, 'form-submission-save-draft')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
    expect(notify.warn).toHaveBeenCalledWith('forms.answer.retry_unverified')
    expect(typed(w)).toBe('回答')
  })
})

describe('通信できなかったとき（N4）', () => {
  it('通信の失敗と、入力が残っていることを1回伝え、汎用のエラーは出さない', async () => {
    api.createSubmission.mockRejectedValue(offline())
    const w = await open()
    await press(w, 'form-submission-save-draft')
    expect(notify.error).toHaveBeenCalledExactlyOnceWith('forms.network.title', 'forms.network.detail')
    expect(handleApiError).not.toHaveBeenCalled()
  })
})

describe('複数選択の欄の見た目と案内', () => {
  const multi = () => field('TEXT', { fieldKey: 'multi', fieldType: 'MULTI_SELECT', optionsJson: '["赤","青"]', isRequired: true })
  const stored = () => value('TEXT', { fieldKey: 'multi', fieldType: 'MULTI_SELECT', textValue: '["赤"]' })

  it('名前の無い「全選択」を出さない', async () => {
    api.getTemplate.mockResolvedValue(template([multi()]))
    const w = await open()
    expect(w.findComponent(MultiSelect).props('showToggleAll')).toBe(false)
  })

  it('選んだら必須の案内を消す', async () => {
    api.getTemplate.mockResolvedValue(template([multi()]))
    const w = await open()
    await press(w, 'form-submission-submit')
    expect(w.find('[data-testid="form-field-multi"]').text()).toContain('forms.answer.required')
    w.findComponent(MultiSelect).vm.$emit('update:modelValue', ['赤'])
    await flushPromises()
    expect(w.find('[data-testid="form-field-multi"]').text()).not.toContain('forms.answer.required')
  })

  it('× を押すと、その値が外れる', async () => {
    api.getTemplate.mockResolvedValue(template([multi()]))
    api.getSubmission.mockResolvedValue(submission('DRAFT', [stored()]))
    const w = await open({ submissionId: 5 })
    await w.find('.p-chip svg').trigger('click')
    await flushPromises()
    expect(w.findAll('.p-chip')).toHaveLength(0)
  })

  it('閲覧だけのときは選んだ値に × を出さず、編集できるときは出す', async () => {
    api.getTemplate.mockResolvedValue(template([multi()]))
    api.getSubmission.mockResolvedValue(submission('APPROVED', [stored()]))
    const view = await open({ submissionId: 5 })
    expect(view.find('.p-chip').text()).toContain('赤')
    expect(view.find('.p-chip svg').exists()).toBe(false)
    api.getSubmission.mockResolvedValue(submission('DRAFT', [stored()]))
    const edit = await open({ submissionId: 5 })
    expect(edit.find('.p-chip svg').exists()).toBe(true)
  })
})

describe('焦点と Tab の順（L5）', () => {
  it('必須で断ったら、最初の誤りの欄へ焦点を移す', async () => {
    api.getTemplate.mockResolvedValue(template([field('TEXT'), field('NUMBER', { isRequired: true }), field('SELECT', { isRequired: true })]))
    const w = await mountSuspended(FormSubmissionForm, {
      props: { scopeType: 'team', scopeId: 7, templateId: 1, visible: true }, global: { stubs }, attachTo: document.body,
    })
    wrappers.push(w)
    await flushPromises()
    await press(w, 'form-submission-submit')
    await flushPromises()
    expect(document.activeElement).toBe(w.find('[data-testid="form-field-number"] input').element)
  })

  it('ファイルの欄は、隠れた input に Tab が止まらず、ボタンはキーボードで使える', async () => {
    api.getTemplate.mockResolvedValue(template([field('FILE')]))
    const w = await open()
    expect(w.find('input[type="file"]').attributes('tabindex')).toBe('-1')
    expect(w.find('[data-testid="form-field-file"] button').attributes('tabindex')).toBeUndefined()
  })
})

describe('未保存の変更の確認（N1）', () => {
  // happy-dom には window.confirm が無いので差し込む。
  const asked = vi.fn<(message?: string) => boolean>()
  const original = window.confirm
  beforeEach(() => { asked.mockReset().mockReturnValue(false); window.confirm = asked })
  afterEach(() => { window.confirm = original })
  const unload = () => {
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    return event.defaultPrevented
  }

  it('変更が無ければ、閉じるときも再読み込みでも聞かない', async () => {
    api.getSubmission.mockResolvedValue(submission('DRAFT', [value('TEXT', { textValue: '前' })]))
    const w = await open({ submissionId: 5 })
    expect(unload()).toBe(false)
    await press(w, 'form-submission-close')
    expect(asked).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toEqual([[false]])
  })

  it('変更があれば1回だけ聞き、やめたら閉じず、破棄するなら閉じる', async () => {
    const w = await open()
    await text(w).setValue('書きかけ')
    expect(unload()).toBe(true)
    await press(w, 'form-submission-close')
    expect(asked).toHaveBeenCalledTimes(1)
    expect(w.emitted('update:visible')).toBeUndefined()
    asked.mockReturnValue(true)
    await press(w, 'form-submission-close')
    expect(asked).toHaveBeenCalledTimes(2)
    expect(w.emitted('update:visible')).toEqual([[false]])
  })

  it('下書き保存に成功した後は聞かない', async () => {
    const w = await open()
    await text(w).setValue('回答')
    await press(w, 'form-submission-save-draft')
    expect(unload()).toBe(false)
    expect(asked).not.toHaveBeenCalled()
  })

  it('閲覧だけなら聞かない', async () => {
    api.getSubmission.mockResolvedValue(submission('APPROVED'))
    const w = await open({ submissionId: 5 })
    await press(w, 'form-submission-close')
    expect(unload()).toBe(false)
    expect(asked).not.toHaveBeenCalled()
  })
})

describe('保存の前に下書きの状態を確かめられないとき（P2）', () => {
  beforeEach(() => { api.getTemplate.mockResolvedValue(template([field('FILE'), field('TEXT')])) })

  const cases = [
    ['応答なし', offline()],
    ['500', rejected(500)],
    ['404', rejected(404)],
  ].flatMap(([name, error]) => ['form-submission-save-draft', 'form-submission-submit']
    .map(action => [name, action, error] as [string, string, Error]))

  it.each(cases)('%s（%s）は保存せず、入力を残して案内し、もう一度試せる', async (name, action, error) => {
    api.getSubmission.mockResolvedValueOnce(submission('DRAFT')).mockRejectedValueOnce(error)
    const w = await open({ submissionId: 5 })
    await text(w).setValue('残る回答')
    await chooseFile(w, pdf())
    await press(w, action)
    expect(api.uploadSubmissionFile).not.toHaveBeenCalled()
    expect(api.updateSubmission).not.toHaveBeenCalled()
    expect(api.submitSubmission).not.toHaveBeenCalled()
    expect(notify.success).not.toHaveBeenCalled()
    if (name === '応答なし') {
      expect(notify.error).toHaveBeenCalledExactlyOnceWith('forms.network.title', 'forms.network.detail')
      expect(notify.warn).not.toHaveBeenCalled()
    } else {
      expect(notify.warn).toHaveBeenCalledExactlyOnceWith('forms.answer.save_unverified')
    }
    expect(typed(w)).toBe('残る回答')
    expect(w.find('[data-testid="form-field-file"]').text()).toContain('forms.file.attached')
    expect(w.emitted('update:visible')).toBeUndefined()
    await press(w, action)
    expect(api.updateSubmission).toHaveBeenCalledTimes(1)
    expect(notify.success).toHaveBeenCalledTimes(1)
  })
})

describe('値を変えた項目のエラーは消える（R1）', () => {
  const emit = async (w: Wrapper, component: Parameters<Wrapper['findComponent']>[0], modelValue: unknown) => {
    (w.findComponent(component) as unknown as { vm: { $emit: (e: string, v: unknown) => void } }).vm.$emit('update:modelValue', modelValue)
    await flushPromises()
  }
  const invalid = (w: Wrapper, key: string) => w.find(`[data-testid="form-field-${key}"]`).attributes('data-invalid')
  const png = () => new File(['x'], 's.png', { type: 'image/png' })
  const CASES: [string, Record<string, unknown>, (w: Wrapper, key: string) => Promise<unknown>][] = [
    ['TEXT', {}, (w, key) => w.find(`[data-testid="form-field-${key}"] input`).setValue('a')],
    ['TEXTAREA', {}, (w, key) => w.find(`[data-testid="form-field-${key}"] textarea`).setValue('a')],
    ['NUMBER', {}, w => emit(w, InputNumber, 0)],
    ['DATE', {}, w => emit(w, DatePicker, new Date(2026, 0, 2))],
    ['SELECT', { optionsJson: '["a","b"]' }, w => emit(w, Select, 'a')],
    ['RADIO', { optionsJson: '["a","b"]' }, w => emit(w, Select, 'b')],
    ['MULTI_SELECT', { optionsJson: '["a","b"]' }, w => emit(w, MultiSelect, ['a'])],
    ['CHECKBOX', {}, w => emit(w, Checkbox, true)],
    ['FILE', {}, w => chooseFile(w, pdf())],
    ['SIGNATURE', { fieldKey: 'signature' }, w => chooseFile(w, png())],
  ]

  it.each(CASES)('%s を入力したらその項目のエラーだけが消える', async (type, over, change) => {
    const target = field(type as Type, { isRequired: true, ...over })
    const other = field('TEXT', { id: 101, fieldKey: 'other', isRequired: true })
    api.getTemplate.mockResolvedValue(template([target, other]))
    const w = await open()
    const key = target.fieldKey as string
    await press(w, 'form-submission-submit')
    expect(invalid(w, key)).toBe('true')
    expect(invalid(w, 'other')).toBe('true')
    await change(w, key)
    await flushPromises()
    expect(invalid(w, key)).toBeUndefined()
    expect(invalid(w, 'other')).toBe('true')
  })
})

describe('締切（R5・R6）', () => {
  const closed = () => Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'FORM_012' } } })
  const notice = (w: Wrapper) => w.find('[data-testid="form-submission-notice"]')
  const disabled = (w: Wrapper, id: string) => button(w, id).attributes('disabled') !== undefined
  const warned = () => notify.warn.mock.calls.flat()

  it('回答ダイアログに締切を日付と時刻で出す', async () => {
    const res = template([field('TEXT')])
    api.getTemplate.mockResolvedValue({ data: { ...res.data, timeline: { deadline: '2027-01-10T18:30:00+09:00' } } })
    const w = await open()
    expect(w.find('[data-testid="form-submission-deadline"]').text()).toBe('forms.deadline_value:01/10/2027 18:30')
  })

  it('締切が無ければ締切の行を出さない', async () => {
    const w = await open()
    expect(w.find('[data-testid="form-submission-deadline"]').exists()).toBe(false)
  })

  it.each([
    ['新規の下書き保存', 'form-submission-save-draft'],
    ['新規の提出', 'form-submission-submit'],
  ])('サーバーに下書きが無い%sが 409 FORM_012 なら、保存も提出も止め、入力は残す', async (_, id) => {
    api.createSubmission.mockRejectedValueOnce(closed())
    const w = await open()
    await text(w).setValue('入力')
    await press(w, id)
    expect(notice(w).text()).toContain('forms.answer.deadline_closed')
    expect(notice(w).text()).not.toContain('forms.answer.deadline_closed_submit')
    expect(disabled(w, 'form-submission-save-draft')).toBe(true)
    expect(disabled(w, 'form-submission-submit')).toBe(true)
    expect((text(w).element as HTMLInputElement).value).toBe('入力')
    expect(warned()).not.toContain('forms.answer.draft_kept')
    expect(notify.success).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toBeUndefined()
  })

  /** 下書きがサーバーに在るときは提出だけを止め、下書きの保存は今までどおり通る（T1）。 */
  async function expectSubmitOnlyClosed(w: Wrapper, key = 'forms.answer.deadline_closed_submit') {
    expect(notice(w).text()).toContain(key)
    expect(disabled(w, 'form-submission-submit')).toBe(true)
    expect(disabled(w, 'form-submission-save-draft')).toBe(false)
    expect(warned()).not.toContain('forms.answer.draft_kept')
    expect(notify.success).not.toHaveBeenCalled()
    expect(w.emitted('saved')).toBeTruthy()
    expect(w.emitted('update:visible')).toBeUndefined()
    await press(w, 'form-submission-save-draft')
    expect(notify.success).toHaveBeenCalledExactlyOnceWith('forms.answer.draft_saved')
    expect(w.emitted('update:visible')).toEqual([[false]])
  }

  it.each(['updateSubmission', 'submitSubmission'] as const)('下書きの提出中の %s が 409 FORM_012 なら、提出だけを止め、下書きは保存できる', async (failing) => {
    api[failing].mockRejectedValueOnce(closed())
    const w = await open({ submissionId: 5 })
    await text(w).setValue('入力')
    await press(w, 'form-submission-submit')
    expect((text(w).element as HTMLInputElement).value).toBe('入力')
    await expectSubmitOnlyClosed(w)
    expect(api.createSubmission).not.toHaveBeenCalled()
  })

  it('RETURNED の回答を締切後に提出して FORM_012 なら、提出だけを止め、保存は押せる（回帰ガード）', async () => {
    api.getSubmission.mockResolvedValue(submission('RETURNED'))
    api.submitSubmission.mockRejectedValueOnce(closed())
    const w = await open({ submissionId: 5 })
    await text(w).setValue('入力')
    await press(w, 'form-submission-submit')
    await expectSubmitOnlyClosed(w)
    expect(api.createSubmission).not.toHaveBeenCalled()
  })

  it.each(['uploadSubmissionFile', 'submitSubmission'] as const)('添付つきの新規提出で下書きを作った後に %s が断られても、提出だけを止める', async (failing) => {
    api.getTemplate.mockResolvedValue(template([field('FILE')]))
    api[failing].mockRejectedValueOnce(closed())
    const w = await open()
    await chooseFile(w, pdf())
    await press(w, 'form-submission-submit')
    await expectSubmitOnlyClosed(w)
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
  })

  // 公開終了（FORM_006）。BE は下書きの新規作成と提出を断り、既存の下書き・差戻しの保存は通す。
  const unpublished = () => Object.assign(new Error('409'), { statusCode: 409, data: { error: { code: 'FORM_006' } } })

  it.each(['DRAFT', 'RETURNED'])('%s の提出が 409 FORM_006 なら、公開終了を案内して提出だけを止め、下書きは保存できる', async (status) => {
    api.getSubmission.mockResolvedValue(submission(status))
    api.submitSubmission.mockRejectedValueOnce(unpublished())
    const w = await open({ submissionId: 5 })
    await text(w).setValue('入力')
    await press(w, 'form-submission-submit')
    expect((text(w).element as HTMLInputElement).value).toBe('入力')
    await expectSubmitOnlyClosed(w, 'forms.answer.publication_closed_submit')
    expect(api.createSubmission).not.toHaveBeenCalled()
  })

  it('添付つきの新規提出で下書きを作った後に公開終了で断られても、提出だけを止める', async () => {
    api.getTemplate.mockResolvedValue(template([field('FILE')]))
    api.submitSubmission.mockRejectedValueOnce(unpublished())
    const w = await open()
    await chooseFile(w, pdf())
    await press(w, 'form-submission-submit')
    await expectSubmitOnlyClosed(w, 'forms.answer.publication_closed_submit')
    expect(api.createSubmission).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['新規の下書き保存', 'form-submission-save-draft'],
    ['新規の提出', 'form-submission-submit'],
  ])('サーバーに下書きが無い%sが 409 FORM_006 なら、保存も提出も止め、入力は残す', async (_, id) => {
    api.createSubmission.mockRejectedValueOnce(unpublished())
    const w = await open()
    await text(w).setValue('入力')
    await press(w, id)
    expect(notice(w).text()).toContain('forms.answer.publication_closed')
    expect(notice(w).text()).not.toContain('forms.answer.publication_closed_submit')
    expect(disabled(w, 'form-submission-save-draft')).toBe(true)
    expect(disabled(w, 'form-submission-submit')).toBe(true)
    expect((text(w).element as HTMLInputElement).value).toBe('入力')
    expect(warned()).not.toContain('forms.answer.draft_kept')
    expect(handleApiError).not.toHaveBeenCalled()
    expect(notify.success).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toBeUndefined()
  })

  it('閉じて開き直したら状態を取り直す', async () => {
    api.createSubmission.mockRejectedValueOnce(closed())
    const w = await open()
    await press(w, 'form-submission-save-draft')
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    expect(notice(w).exists()).toBe(false)
    expect(disabled(w, 'form-submission-submit')).toBe(false)
    expect(api.getTemplate).toHaveBeenCalledTimes(2)
  })
})
