import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import FormTemplateEditor from '~/components/form/FormTemplateEditor.vue'
import { apiMock, bodyOf, buttonsOf, calls, deferred, fieldOf, httpError, press, templateOf, useJapanese } from '../../helpers/formsAdmin'

/** CMP-261226-0551: テンプレートの作成・編集（AC-4, 13, 14, 27, 28）。 */
const { notify } = vi.hoisted(() => ({ notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() } }))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notify)

const BASE = '/api/v1/teams/42/form-templates'

function respond(template = templateOf()) {
  apiMock.mockImplementation(async (url, options) => {
    if (!options?.method) return { data: template }
    return { data: template }
  })
}

async function open(templateId?: number) {
  const wrapper = await mountSuspended(FormTemplateEditor, {
    props: { scopeType: 'team', scopeId: 42, templateId, visible: false },
    global: { stubs: { teleport: true } },
  })
  await wrapper.setProps({ visible: true })
  await flushPromises()
  return wrapper
}

const input = (w: VueWrapper, testid: string) => w.find<HTMLInputElement>(`[data-testid="${testid}"]`)
const values = (w: VueWrapper, prefix: string) =>
  w.findAll<HTMLInputElement>(`input[data-testid^="${prefix}"]`).map(e => e.element.value)
const save = async (w: VueWrapper) => {
  await w.find('[data-testid="form-editor-save"]').trigger('click')
  await flushPromises()
  await new Promise(resolve => setTimeout(resolve, 20))
  await flushPromises()
}
async function emit(w: VueWrapper, testid: string, value: unknown) {
  const target = w.findAllComponents({ name: testid.split(':')[0]! })
    .find(c => c.element.getAttribute?.('data-testid') === testid.split(':')[1])
  if (!target) throw new Error(`部品が無い: ${testid}`)
  target.vm.$emit('update:modelValue', value)
  await flushPromises()
}
const saved = (method: 'POST' | 'PUT' = 'PUT') =>
  bodyOf(method, method === 'PUT' ? `${BASE}/5` : BASE) as Record<string, unknown> & { fields: Record<string, unknown>[] } | undefined

beforeAll(useJapanese)
beforeEach(() => {
  apiMock.mockReset()
  Object.values(notify).forEach(f => f.mockReset())
  respond()
})

describe('選択肢の編集（AC-4, 27）', () => {
  const select = (optionsJson: string | null) =>
    templateOf({ fields: [fieldOf({ fieldType: 'SELECT', optionsJson })] })

  it('追加・削除して保存でき、開き直すと残る', async () => {
    respond(select('["赤","青"]'))
    const w = await open(5)
    expect(values(w, 'field-0-option-')).toEqual(['赤', '青'])
    await press(w, '選択肢を追加')
    await input(w, 'field-0-option-2').setValue('緑')
    await press(w, '選択肢 1 を削除')
    await save(w)
    expect(saved()!.fields[0]!.optionsJson).toBe('["青","緑"]')

    respond(select('["青","緑"]'))
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await flushPromises()
    expect(values(w, 'field-0-option-')).toEqual(['青', '緑'])
  })

  it.each([
    ['0件', '[]', '選択肢を1件以上入力してください'],
    ['空', '["赤"," "]', '空の選択肢があります'],
    ['重複', '["赤"," 赤 "]', '同じ選択肢が重複しています'],
  ])('%sは保存できず、欄の下に案内が出る', async (_, optionsJson, message) => {
    respond(select(optionsJson))
    const w = await open(5)
    await save(w)
    expect(w.text()).toContain(message)
    expect(saved()).toBeUndefined()
  })

  it.each(['{', '{"a":1}', '[1,2]', '[null]'])('壊れた既存データ %s でも画面が開き、入力し直すまで保存できない', async (optionsJson) => {
    respond(select(optionsJson))
    const w = await open(5)
    expect(w.text()).toContain('保存されている選択肢を読み取れません')
    await save(w)
    expect(saved()).toBeUndefined()
    await press(w, '選択肢を追加')
    await input(w, 'field-0-option-0').setValue('赤')
    await save(w)
    expect(saved()!.fields[0]!.optionsJson).toBe('["赤"]')
  })

  it('SELECT 以外へ変えたら optionsJson を送らない', async () => {
    respond(select('["赤"]'))
    const w = await open(5)
    await emit(w, 'Select:field-0-type', 'TEXT')
    expect(w.find('[data-testid="field-0-option-0"]').exists()).toBe(false)
    await save(w)
    expect(saved()!.fields[0]!.fieldType).toBe('TEXT')
    expect(saved()!.fields[0]).not.toHaveProperty('optionsJson', expect.anything())
    expect(saved()!.fields[0]!.optionsJson).toBeUndefined()
  })
})

describe('名前だけの編集で項目の定義が消えない（AC-28）', () => {
  it('autoFillKey・画面で作れない種類・sortOrder・optionsJson を保つ', async () => {
    respond(templateOf({ fields: [
      fieldOf({ fieldKey: 'field_1', sortOrder: 3, autoFillKey: 'user.name', placeholder: 'ヒント' }),
      fieldOf({ fieldKey: 'multi', fieldType: 'MULTI_SELECT', sortOrder: 7, optionsJson: '["a","b"]' }),
      fieldOf({ fieldKey: 'seal', fieldType: 'SEAL', sortOrder: 9, optionsJson: '{"size":1}' }),
    ] }))
    const w = await open(5)
    expect(w.text()).toContain('複数選択')
    await input(w, 'form-editor-name').setValue('改名')
    await save(w)
    expect(saved()!.name).toBe('改名')
    expect(saved()!.fields.map(f => [f.fieldKey, f.fieldType, f.sortOrder, f.autoFillKey, f.optionsJson])).toEqual([
      ['field_1', 'TEXT', 3, 'user.name', undefined],
      ['multi', 'MULTI_SELECT', 7, undefined, '["a","b"]'],
      ['seal', 'SEAL', 9, undefined, '{"size":1}'],
    ])
  })

  it('途中の項目を消して足しても fieldKey と sortOrder が重複しない', async () => {
    respond(templateOf({ fields: [1, 2, 3].map(n => fieldOf({ fieldKey: `field_${n}`, fieldLabel: `L${n}`, sortOrder: n - 1 })) }))
    const w = await open(5)
    await press(w, 'フィールド 2 を削除')
    await press(w, 'フィールド追加')
    await input(w, 'field-2-label').setValue('追加')
    await save(w)
    const fields = saved()!.fields
    expect(fields.map(f => f.fieldKey)).toEqual(['field_1', 'field_3', 'field_4'])
    expect(new Set(fields.map(f => f.sortOrder)).size).toBe(3)
  })

  const addedKey = async (keys: string[]) => {
    respond(templateOf({ fields: keys.map((fieldKey, i) => fieldOf({ fieldKey, fieldLabel: `L${i}`, sortOrder: i })) }))
    const w = await open(5)
    await press(w, 'フィールド追加')
    return input(w, `field-${keys.length}-key`).element.value
  }

  it('自動採番は小さい番号から未使用を探す（H4）', async () => {
    expect(await addedKey(['field_1', 'field_3', 'field_10'])).toBe('field_2')
  })

  // 修正前は無限ループになる（red の確認は外側の timeout で打ち切った）
  it('手入力の巨大な番号があっても固まらない（H4）', async () => {
    expect(await addedKey(['field_9007199254740992'])).toBe('field_1')
  })

  it.each([
    ['field-0-label', '', 'ラベルを入力してください'],
    ['field-0-key', '', 'フィールドキーを入力してください'],
    ['field-1-key', 'field_1', 'フィールドキーが重複しています'],
  ])('%s が「%s」なら保存できない', async (testid, value, message) => {
    respond(templateOf({ fields: [fieldOf(), fieldOf({ fieldKey: 'field_2' })] }))
    const w = await open(5)
    await input(w, testid).setValue(value)
    await save(w)
    expect(w.text()).toContain(message)
    expect(saved()).toBeUndefined()
  })
})

describe('目標数・上限・締切・説明（AC-13, 14）', () => {
  const numbers = (w: VueWrapper) => ['form-editor-target', 'form-editor-max']
    .map(id => w.find<HTMLInputElement>(`[data-testid="${id}"] input`).element.value)

  it('0 は空欄で表示し、そのまま保存できる（0 を送る）', async () => {
    const w = await open(5)
    expect(numbers(w)).toEqual(['', ''])
    await save(w)
    expect(saved()).toMatchObject({ targetCount: 0, maxSubmissionsPerUser: 0 })
  })

  it('値を空にすると 0 を送る', async () => {
    respond(templateOf({ targetCount: 8, max: 2 }))
    const w = await open(5)
    expect(numbers(w)).toEqual(['8', '2'])
    await emit(w, 'InputNumber:form-editor-target', null)
    await emit(w, 'InputNumber:form-editor-max', null)
    await save(w)
    expect(saved()).toMatchObject({ targetCount: 0, maxSubmissionsPerUser: 0 })
  })

  it.each(['form-editor-target', 'form-editor-max'])('%s の負の値は案内を出して保存しない', async (testid) => {
    const w = await open(5)
    await emit(w, `InputNumber:${testid}`, -1)
    await save(w)
    expect(w.text()).toContain('1以上の値を入力してください')
    expect(saved()).toBeUndefined()
  })

  it('締切を消すと clearDeadline=true で deadline は送らない。説明を消すと空文字', async () => {
    respond(templateOf({ deadline: '2027-01-10T12:00:00+09:00', description: '説明' }))
    const w = await open(5)
    await emit(w, 'DatePicker:form-editor-deadline', null)
    await input(w, 'form-editor-description').setValue('')
    await save(w)
    expect(saved()).toMatchObject({ clearDeadline: true, description: '' })
    expect(saved()!.deadline).toBeUndefined()
  })

  it('締切に触れない保存は締切を保つ', async () => {
    respond(templateOf({ deadline: '2027-01-10T12:00:00+09:00' }))
    const w = await open(5)
    await save(w)
    expect(saved()!.deadline).toBe(new Date('2027-01-10T12:00:00+09:00').toISOString())
    expect(saved()!.clearDeadline).toBeUndefined()
  })
})

describe('失敗・連打・開き直し', () => {
  it('BE の fieldErrors が欄の近くと一覧に出て、入力が残る', async () => {
    const w = await open()
    await input(w, 'form-editor-name').setValue('新しい届')
    apiMock.mockRejectedValue(httpError(400, 'COMMON_001', { fieldErrors: [
      { field: 'name', message: 'must not be blank' },
      { field: 'fields[0].fieldLabel', message: 'size must be at most 100' },
      { field: 'color', message: 'invalid value' },
    ] }))
    await press(w, 'フィールド追加')
    await input(w, 'field-0-label').setValue('ラベル')
    await save(w)
    expect(w.text()).toContain('必須項目です')
    expect(w.findAll('[data-testid="form-editor-server-errors"] li')).toHaveLength(1)
    expect(input(w, 'form-editor-name').element.value).toBe('新しい届')
    expect(input(w, 'field-0-label').element.value).toBe('ラベル')
    expect(w.emitted('saved')).toBeUndefined()
  })

  it('業務エラーは BE の説明を通知し、入力が残る', async () => {
    const w = await open(5)
    apiMock.mockRejectedValue(httpError(400, 'FORM_023'))
    await save(w)
    expect(notify.error).toHaveBeenCalledWith(expect.anything(), expect.stringContaining('FORM_023'))
    expect(input(w, 'form-editor-name').element.value).toBe('参加届')
  })

  it('保存の連打は 1 回だけ送る', async () => {
    const w = await open()
    await input(w, 'form-editor-name').setValue('新しい届')
    const pending = deferred<unknown>()
    apiMock.mockReturnValue(pending.promise)
    await save(w)
    await save(w)
    expect(calls().filter(c => c === `POST ${BASE}`)).toHaveLength(1)
    pending.resolve({ data: templateOf() })
    await flushPromises()
  })

  it('取得に失敗したら保存できず、再試行で読み直せる', async () => {
    apiMock.mockRejectedValue(httpError(500))
    const w = await open(5)
    expect(w.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(w.find('[data-testid="form-editor-save"]').attributes('disabled')).toBeDefined()
    respond(templateOf({ name: '読み直し' }))
    await press(w, '再試行')
    expect(input(w, 'form-editor-name').element.value).toBe('読み直し')
  })

  it('別のテンプレートを開いた後に届いた古い応答は反映しない。開き直しで前の内容が残らない', async () => {
    const slow = deferred<unknown>()
    apiMock.mockReturnValueOnce(slow.promise)
    const w = await open(5)
    await w.setProps({ visible: false })
    await w.setProps({ visible: true, templateId: undefined })
    await flushPromises()
    slow.resolve({ data: templateOf({ name: '古い応答' }) })
    await flushPromises()
    expect(input(w, 'form-editor-name').element.value).toBe('')
    expect(w.find('[data-testid="field-0-label"]').exists()).toBe(false)
    expect(buttonsOf(w, '作成')).toHaveLength(1)
  })
})

describe('VeeValidate と Zod の検証（K4）', () => {
  it('保存に失敗した後は、直した欄の案内が保存し直さなくても消える', async () => {
    respond(templateOf({ fields: [fieldOf({ fieldLabel: '' })] }))
    const w = await open(5)
    await input(w, 'form-editor-name').setValue(' ')
    await save(w)
    expect(w.text()).toContain('フォーム名は必須です')
    expect(w.text()).toContain('ラベルを入力してください')
    await input(w, 'form-editor-name').setValue('直した')
    await input(w, 'field-0-label').setValue('直した')
    await new Promise(resolve => setTimeout(resolve, 20))
    await flushPromises()
    expect(w.text()).not.toContain('フォーム名は必須です')
    expect(w.text()).not.toContain('ラベルを入力してください')
    expect(saved()).toBeUndefined()
  })

  it('項目を消すと、残った項目の案内が正しい行に付き直す', async () => {
    respond(templateOf({ fields: [fieldOf(), fieldOf({ fieldKey: 'field_2', fieldLabel: '' })] }))
    const w = await open(5)
    await save(w)
    await press(w, 'フィールド 1 を削除')
    await new Promise(resolve => setTimeout(resolve, 20))
    await flushPromises()
    expect(w.text().split('ラベルを入力してください')).toHaveLength(2)
    await input(w, 'field-0-label').setValue('直した')
    await save(w)
    expect(saved()!.fields.map(f => f.fieldKey)).toEqual(['field_2'])
  })

  it('保存に失敗した後で足した項目は、次の保存まで案内を出さない', async () => {
    respond(templateOf({ fields: [fieldOf({ fieldLabel: '' })] }))
    const w = await open(5)
    await save(w)
    await press(w, 'フィールド追加')
    await new Promise(resolve => setTimeout(resolve, 20))
    await flushPromises()
    expect(w.text().split('ラベルを入力してください')).toHaveLength(2)
    await save(w)
    expect(w.text().split('ラベルを入力してください')).toHaveLength(3)
  })

  it('項目のある画面を開き直して新規作成にしても、前の項目が残らない', async () => {
    respond(templateOf({ fields: [fieldOf(), fieldOf({ fieldKey: 'field_2' })] }))
    const w = await open(5)
    await w.setProps({ visible: false })
    await w.setProps({ visible: true, templateId: undefined })
    await flushPromises()
    expect(w.find('[data-testid="field-0-label"]').exists()).toBe(false)
    expect(input(w, 'form-editor-name').element.value).toBe('')
  })
})

describe('入力欄の対応と焦点（L5）', () => {
  it('label はすべて実在する入力欄を指す', async () => {
    const w = await open(5)
    const labels = w.findAll('label')
    expect(labels.length).toBeGreaterThan(4)
    for (const label of labels) {
      const id = label.attributes('for')
      expect(id, label.text()).toBeTruthy()
      expect(w.find(`[id="${id}"]`).exists(), label.text()).toBe(true)
    }
  })

  it('保存を断ったら、最初の誤りの欄へ焦点を移す', async () => {
    respond(templateOf({ fields: [fieldOf({ fieldLabel: '' })] }))
    const w = await mountSuspended(FormTemplateEditor, {
      props: { scopeType: 'team', scopeId: 42, templateId: 5, visible: true },
      global: { stubs: { teleport: true } }, attachTo: document.body,
    })
    await flushPromises()
    await save(w)
    expect(document.activeElement).toBe(input(w, 'field-0-label').element)
    w.unmount()
  })
})

describe('未保存の変更の確認（N1）', () => {
  // happy-dom には window.confirm が無いので差し込む。
  const asked = vi.fn<(message?: string) => boolean>()
  const original = window.confirm
  beforeEach(() => { asked.mockReset().mockReturnValue(false); window.confirm = asked })
  afterEach(() => { window.confirm = original })

  it.each([
    ['読み込んだだけ', 5],
    ['新規で開いただけ', undefined],
  ])('%s では聞かない', async (_, id) => {
    respond(templateOf({
      deadline: '2030-01-01T10:00:00+09:00', max: 2, targetCount: 3,
      fields: [fieldOf({ fieldType: 'SELECT', optionsJson: '["a"]' }), fieldOf({ fieldKey: 'field_2', fieldType: 'DATE' })],
    }))
    const w = await open(id)
    await press(w, 'キャンセル')
    expect(asked).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toEqual([[false]])
    w.unmount()
  })

  it('変更があれば聞き、やめたら閉じない', async () => {
    const w = await open(5)
    await input(w, 'form-editor-name').setValue('直した')
    await press(w, 'キャンセル')
    expect(asked).toHaveBeenCalledTimes(1)
    expect(w.emitted('update:visible')).toBeUndefined()
    w.unmount()
  })

  it('保存に成功した後は聞かない', async () => {
    const w = await open(5)
    await input(w, 'form-editor-name').setValue('直した')
    await save(w)
    expect(asked).not.toHaveBeenCalled()
    expect(w.emitted('update:visible')).toEqual([[false]])
    w.unmount()
  })
})

describe('通信できなかったとき（N4）', () => {
  it('通信の失敗と、入力が残っていることを伝える', async () => {
    apiMock.mockImplementation(async (_url, options) => {
      if (options?.method) throw new Error('<no response> Failed to fetch')
      return { data: templateOf() }
    })
    const w = await open(5)
    await save(w)
    expect(notify.error).toHaveBeenCalledExactlyOnceWith('通信できませんでした', expect.stringContaining('入力した内容は残っています'))
    w.unmount()
  })
})
