import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import FormAnswerWorkspace from '~/components/form/FormAnswerWorkspace.vue'

/** CMP-261226-0551（K1）: カードの下書き・上限の検索が、後から開いた回答を奪わない。 */
const api = vi.hoisted(() => ({ listTemplates: vi.fn(), listMySubmissions: vi.fn(), getTemplate: vi.fn() }))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useI18n', () => () => ({
  t: (key: string, values?: { date?: string }) => values?.date ? `${key}:${values.date}` : key, te: () => true,
}))

const tpl = (max = 0, deadline: string | null = null) => ({ id: 3, content: { name: '入会届' }, editPolicy: { maxSubmissionsPerUser: max }, stats: { submissionCount: 0, targetCount: 0 }, timeline: { deadline } })
const page = (data: unknown[], total = data.length) => ({ data, meta: { total, page: 0, size: 20, totalPages: 1 } })
const stubs = {
  FormSubmissionList: {
    emits: ['open'],
    template: '<button data-testid="from-list" @click="$emit(\'open\', { id: 9, meta: { templateId: 4 } })">list</button>',
  },
  FormSubmissionForm: {
    props: ['visible', 'templateId', 'submissionId'],
    emits: ['update:visible', 'saved'],
    template: '<section v-if="visible" data-testid="dialog">{{ templateId }}/{{ submissionId ?? "new" }}<button data-testid="dialog-close" @click="$emit(\'update:visible\', false)">x</button></section>',
  },
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

let wrappers: { unmount: () => void }[] = []
async function render(max = 0, deadline: string | null = null) {
  api.listTemplates.mockResolvedValue(page([tpl(max, deadline)]))
  const wrapper = await mountSuspended(FormAnswerWorkspace, { props: { scopeType: 'team', scopeId: 42 }, global: { stubs } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof render>>
async function press(w: Wrapper, testid: string) {
  await w.find(`[data-testid="${testid}"]`).trigger('click')
  await flushPromises()
}
const dialog = (w: Wrapper) => w.find('[data-testid="dialog"]')
const notices = () => Object.values(notify).flatMap(fn => fn.mock.calls)

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(notify)]) fn.mockReset()
})
afterEach(() => { for (const w of wrappers) w.unmount(); wrappers = [] })

describe('カードの検索中に一覧から別の回答を開く（K1）', () => {
  it.each([
    ['下書きがある', page([{ id: 77 }])],
    ['下書きが無い', page([])],
  ])('遅れて終わった検索（%s）は画面を切り替えず、案内も出さない', async (_, result) => {
    const search = deferred<unknown>()
    api.listMySubmissions.mockReturnValueOnce(search.promise)
    const w = await render()
    await press(w, 'form-card-3')
    await press(w, 'from-list')
    search.resolve(result)
    await flushPromises()
    expect(dialog(w).text()).toContain('4/9')
    expect(notices()).toEqual([])
  })

  it('閉じた後に終わった検索は、ダイアログを開き直さない', async () => {
    const search = deferred<unknown>()
    api.listMySubmissions.mockReturnValueOnce(search.promise)
    const w = await render()
    await press(w, 'form-card-3')
    await press(w, 'from-list')
    await press(w, 'dialog-close')
    search.resolve(page([{ id: 77 }]))
    await flushPromises()
    expect(dialog(w).exists()).toBe(false)
    expect(notices()).toEqual([])
  })

  it('遅れて失敗した検索も案内を出さない', async () => {
    const search = deferred<unknown>()
    api.listMySubmissions.mockReturnValueOnce(search.promise)
    const w = await render()
    await press(w, 'form-card-3')
    await press(w, 'from-list')
    search.reject(new Error('x'))
    await flushPromises()
    expect(notices()).toEqual([])
  })

  it('上限の確認中に開いた場合も、上限の案内を出さない', async () => {
    const limit = deferred<unknown>()
    api.listMySubmissions.mockResolvedValueOnce(page([])).mockReturnValueOnce(limit.promise)
    const w = await render(1)
    await press(w, 'form-card-3')
    await press(w, 'from-list')
    limit.resolve(page([], 1))
    await flushPromises()
    expect(dialog(w).text()).toContain('4/9')
    expect(notices()).toEqual([])
  })

  it('古い検索が残っていても、閉じた後のカードは新しく検索でき、古い結果に奪われない', async () => {
    const stale = deferred<unknown>()
    const fresh = deferred<unknown>()
    api.listMySubmissions.mockReturnValueOnce(stale.promise).mockReturnValueOnce(fresh.promise)
    const w = await render()
    await press(w, 'form-card-3')
    await press(w, 'from-list')
    await press(w, 'dialog-close')
    await press(w, 'form-card-3')
    stale.resolve(page([{ id: 77 }]))
    await flushPromises()
    expect(dialog(w).exists()).toBe(false)
    // 古い検索の後始末で、実行中の検索の連打止めが外れない
    await press(w, 'form-card-3')
    expect(api.listMySubmissions).toHaveBeenCalledTimes(2)
    fresh.resolve(page([{ id: 88 }]))
    await flushPromises()
    expect(dialog(w).text()).toContain('3/88')
  })

  it('一覧から開いて閉じた後、カードから開ける', async () => {
    api.listMySubmissions.mockResolvedValue(page([]))
    const w = await render()
    await press(w, 'from-list')
    await press(w, 'dialog-close')
    await press(w, 'form-card-3')
    expect(dialog(w).text()).toContain('3/new')
  })
})

describe('締切（R5）', () => {
  const PAST = '2020-01-02T09:30:00+09:00'
  const FUTURE = '2099-01-02T18:45:00+09:00'
  const card = (w: Wrapper) => w.find('[data-testid="form-card-3"]')
  const closedMark = (w: Wrapper) => card(w).find('[data-testid="form-card-closed"]')

  it('締切は日付と時刻で出し、前なら締切済みの印を出さず、新しい回答を開く', async () => {
    api.listMySubmissions.mockResolvedValue(page([]))
    const w = await render(0, FUTURE)
    expect(card(w).text()).toMatch(/Due: 01\/02\/2099\D+18:45/)
    expect(closedMark(w).exists()).toBe(false)
    await press(w, 'form-card-3')
    expect(dialog(w).text()).toContain('3/new')
  })

  it('締切を過ぎたカードは締切済みと分かり、続きが無ければ開かずに案内する', async () => {
    api.listMySubmissions.mockResolvedValue(page([]))
    api.getTemplate.mockResolvedValue({ data: tpl(0, PAST) })
    const w = await render(0, PAST)
    expect(card(w).text()).toMatch(/Due: 01\/02\/2020\D+09:30/)
    expect(closedMark(w).text()).toBe('Deadline passed')
    await press(w, 'form-card-3')
    expect(dialog(w).exists()).toBe(false)
    expect(notify.warn).toHaveBeenCalledExactlyOnceWith('forms.answer.deadline_passed_new')
  })

  it('締切を過ぎていても、下書き・差戻しの続きは開く', async () => {
    api.listMySubmissions.mockResolvedValue(page([{ id: 77 }]))
    const w = await render(0, PAST)
    await press(w, 'form-card-3')
    expect(dialog(w).text()).toContain('3/77')
    expect(notify.warn).not.toHaveBeenCalled()
  })
})

describe('締切を過ぎて見えるカードは取り直してから決める（T2）', () => {
  const PAST = '2020-01-02T09:30:00+09:00'
  const card = (w: Wrapper) => w.find('[data-testid="form-card-3"]')

  it.each([
    ['延長', '2099-01-02T18:45:00+09:00'],
    ['解除', null],
  ])('締切が%sされていれば開き、カードも最新の締切にする', async (_, deadline) => {
    api.listMySubmissions.mockResolvedValue(page([]))
    api.getTemplate.mockResolvedValue({ data: tpl(0, deadline) })
    const w = await render(0, PAST)
    await press(w, 'form-card-3')
    expect(api.getTemplate).toHaveBeenCalledExactlyOnceWith('team', 42, 3)
    expect(dialog(w).text()).toContain('3/new')
    expect(card(w).find('[data-testid="form-card-closed"]').exists()).toBe(false)
    expect(card(w).text()).not.toContain('2020')
    expect(card(w).text().includes('2099')).toBe(deadline !== null)
    expect(notify.warn).not.toHaveBeenCalled()
  })

  it('取り直しに失敗したら開かず、締切超過とは言わずに失敗を伝える', async () => {
    api.listMySubmissions.mockResolvedValue(page([]))
    api.getTemplate.mockRejectedValue(new Error('x'))
    const w = await render(0, PAST)
    await press(w, 'form-card-3')
    expect(dialog(w).exists()).toBe(false)
    expect(notify.error).toHaveBeenCalledExactlyOnceWith('forms.load_template_failed')
    expect(notify.warn).not.toHaveBeenCalled()
  })

  it('取り直しの途中で別の回答を開いたら、遅れた結果は捨てる', async () => {
    api.listMySubmissions.mockResolvedValue(page([]))
    const fetch = deferred<unknown>()
    api.getTemplate.mockReturnValueOnce(fetch.promise)
    const w = await render(0, PAST)
    await press(w, 'form-card-3')
    await press(w, 'from-list')
    fetch.resolve({ data: tpl(0, null) })
    await flushPromises()
    expect(dialog(w).text()).toContain('4/9')
    expect(notices()).toEqual([])
  })
})
