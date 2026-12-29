import { defineComponent, h } from 'vue'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ConfirmDialog from 'primevue/confirmdialog'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import FormTemplateList from '~/components/form/FormTemplateList.vue'
import { answerConfirm, apiMock, buttonsOf, calls, confirmMessage, httpError, paged, press, templateOf, useJapanese } from '../../helpers/formsAdmin'

/** CMP-261226-0551: テンプレート一覧（AC-11, 29, 32）。 */
const { notify } = vi.hoisted(() => ({ notify: { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() } }))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notify)

const BASE = '/api/v1/teams/42/form-templates'

const Host = defineComponent({
  emits: ['edit', 'view'],
  setup(_, { emit }) {
    return () => h('div', [
      h(FormTemplateList, {
        scopeType: 'team', scopeId: 42, canEdit: true,
        onEdit: (id: number) => emit('edit', id),
        onViewSubmissions: (id: number) => emit('view', id),
      }),
      h(ConfirmDialog),
    ])
  },
})

async function render(status: string) {
  apiMock.mockImplementation(async (_url, options) =>
    options?.method ? { data: templateOf({ status }) } : paged([templateOf({ status })]))
  const wrapper = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
  await flushPromises()
  return wrapper
}
const names = (w: VueWrapper) => ['フォームテンプレート編集', '公開', '終了', '提出を見る', '削除'].filter(n => buttonsOf(w, n).length > 0)

beforeAll(useJapanese)
beforeEach(() => {
  apiMock.mockReset()
  Object.values(notify).forEach(f => f.mockReset())
})

describe('テンプレート一覧', () => {
  it('状態の絞り込みは最初から「全て」が見え、API へ状態を送らない', async () => {
    const w = await render('DRAFT')
    expect(w.find('.p-select-label').text()).toBe('全て')
    const urls = apiMock.mock.calls.map(([url]) => url)
    expect(urls).toHaveLength(1)
    expect(urls[0]).not.toContain('status=')
  })

  it('状態を選んでから「全て」に戻せる', async () => {
    const w = await render('DRAFT')
    const choose = async (label: string) => {
      await w.find('.p-select').trigger('click')
      await flushPromises()
      const option = w.findAll('[role="option"]').find(o => o.text() === label)
      if (!option) throw new Error(`選択肢が無い: ${label}`)
      await option.trigger('mousedown')
      await flushPromises()
    }
    await choose('終了')
    expect(w.find('.p-select-label').text()).toBe('終了')
    expect(apiMock.mock.calls.at(-1)?.[0]).toContain('status=CLOSED')
    await choose('全て')
    expect(w.find('.p-select-label').text()).toBe('全て')
    expect(apiMock.mock.calls).toHaveLength(3)
    expect(apiMock.mock.calls.at(-1)?.[0]).not.toContain('status=')
  })

  it('締切は日付と時刻で表示する', async () => {
    apiMock.mockImplementation(async () => paged([templateOf({ deadline: '2027-01-10T18:30:00+09:00' })]))
    const w = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
    await flushPromises()
    expect(w.text()).toContain('2027/01/10 18:30')
  })

  it('作成日は audit.createdAt を表示する', async () => {
    const w = await render('DRAFT')
    expect(w.text()).toContain('2026/03/04')
  })

  it.each([
    ['DRAFT', ['フォームテンプレート編集', '公開', '削除']],
    ['PUBLISHED', ['終了', '提出を見る', '削除']],
    ['CLOSED', ['提出を見る', '削除']],
  ])('%s の行の操作（アイコンのボタンに名前がある）', async (status, expected) => {
    expect(names(await render(status))).toEqual(expected)
  })

  it('編集と提出の閲覧はテンプレートの番号を親へ渡す', async () => {
    const draft = await render('DRAFT')
    await press(draft, 'フォームテンプレート編集')
    expect(draft.emitted('edit')).toEqual([[5]])
    const published = await render('PUBLISHED')
    await press(published, '提出を見る')
    expect(published.emitted('view')).toEqual([[5]])
  })

  it.each([
    ['DRAFT', '公開', 'POST', `${BASE}/5/publish`, '回答の受付が始まります'],
    ['PUBLISHED', '終了', 'POST', `${BASE}/5/close`, '新しい回答は受け付けません'],
    ['DRAFT', '削除', 'DELETE', `${BASE}/5`, 'このテンプレートを削除しますか'],
  ])('%s の「%s」は確認し、取消なら API を呼ばず、承諾で呼んで一覧を取り直す', async (status, name, method, path, message) => {
    const w = await render(status)
    await press(w, name)
    expect(confirmMessage(w)).toContain(message)
    await answerConfirm(w, false)
    expect(calls()).toEqual([`GET ${BASE}`])
    await press(w, name)
    await answerConfirm(w, true)
    expect(calls()).toEqual([`GET ${BASE}`, `${method} ${path}`, `GET ${BASE}`])
  })

  it('公開が拒否されたら BE の説明を通知し、一覧を取り直す', async () => {
    const w = await render('DRAFT')
    apiMock.mockImplementation(async (_url, options) => {
      if (options?.method) throw httpError(409, 'FORM_005')
      return paged([templateOf()])
    })
    await press(w, '公開')
    await answerConfirm(w, true)
    expect(notify.error).toHaveBeenCalledWith(expect.anything(), expect.stringContaining('FORM_005'))
    expect(calls().filter(c => c === `GET ${BASE}`)).toHaveLength(2)
  })

  it('取得失敗は 0 件と区別して表示し、再試行できる', async () => {
    apiMock.mockRejectedValue(httpError(500))
    const w = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
    await flushPromises()
    expect(w.find('[data-testid="form-template-list-error-state"]').exists()).toBe(true)
    expect(w.text()).not.toContain('フォームテンプレートはありません')
    apiMock.mockResolvedValue(paged([]))
    await press(w, '再試行')
    expect(w.text()).toContain('フォームテンプレートはありません')
  })

  it.each([404, 403])('%i の失敗でも再試行できる', async (statusCode) => {
    apiMock.mockRejectedValue(httpError(statusCode))
    const w = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
    await flushPromises()
    apiMock.mockResolvedValue(paged([]))
    await press(w, '再試行')
    expect(w.text()).toContain('フォームテンプレートはありません')
  })
})

describe('公開後の案内と確認（L2・M3・M4）', () => {
  it.each(['PUBLISHED', 'CLOSED'])('%s の行に、公開後は編集できないことが出る', async (status) => {
    expect((await render(status)).find('tbody').text()).toContain('公開後は編集不可')
  })

  it('下書きの行には出さない', async () => {
    expect((await render('DRAFT')).find('tbody').text()).not.toContain('公開後は編集不可')
  })

  it('行の操作は、名前が見える', async () => {
    const w = await render('DRAFT')
    expect(w.find('tbody').findAll('button').map(b => b.text().trim())).toEqual(['編集', '公開', '削除'])
  })

  it('公開の確認に、公開後は編集できず作り直すことを書く', async () => {
    const w = await render('DRAFT')
    await press(w, '公開')
    expect(confirmMessage(w)).toContain('公開後は内容を編集できません')
    expect(confirmMessage(w)).toContain('新しく作り直して')
    expect(confirmMessage(w)).not.toContain('締切を過ぎている')
  })

  it.each([
    ['2000-01-01T00:00:00+09:00', true],
    ['2999-01-01T00:00:00+09:00', false],
  ])('締切 %s の公開の確認', async (deadline, passed) => {
    apiMock.mockImplementation(async () => paged([templateOf({ deadline })]))
    const w = await mountSuspended(Host, { global: { stubs: { teleport: true } } })
    await flushPromises()
    await press(w, '公開')
    expect(confirmMessage(w).includes('締切を過ぎているため、回答できません')).toBe(passed)
  })

  it('確認の「はい」を連打しても公開は1回', async () => {
    const w = await render('DRAFT')
    await press(w, '公開')
    const accept = w.find('.p-confirmdialog-accept-button').element as HTMLButtonElement
    accept.click()
    await flushPromises()
    accept.click()
    await flushPromises()
    expect(calls().filter(c => c.startsWith('POST'))).toHaveLength(1)
  })
})
