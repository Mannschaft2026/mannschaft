// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import CirculationList from './CirculationList.vue'
import type { CirculationDocumentListItem } from '~/types/circulation'
import jaRaw from '~/locales/ja/circulation.json?raw'
import enRaw from '~/locales/en/circulation.json?raw'
import zhRaw from '~/locales/zh/circulation.json?raw'
import koRaw from '~/locales/ko/circulation.json?raw'
import esRaw from '~/locales/es/circulation.json?raw'
import deRaw from '~/locales/de/circulation.json?raw'

// Nuxt i18n のコンパイル前の辞書を比較対象にする。
const ja = JSON.parse(jaRaw) as typeof import('~/locales/ja/circulation.json')
const en = JSON.parse(enRaw) as typeof import('~/locales/en/circulation.json')
const zh = JSON.parse(zhRaw) as typeof import('~/locales/zh/circulation.json')
const ko = JSON.parse(koRaw) as typeof import('~/locales/ko/circulation.json')
const es = JSON.parse(esRaw) as typeof import('~/locales/es/circulation.json')
const de = JSON.parse(deRaw) as typeof import('~/locales/de/circulation.json')

const api = vi.hoisted(() => ({ list: vi.fn(), activate: vi.fn(), success: vi.fn(), error: vi.fn(), confirm: vi.fn() }))
mockNuxtImport('useCirculationApi', () => () => ({ listScopedCirculations: api.list, activateCirculation: api.activate, cancelScopedCirculation: vi.fn(), deleteScopedCirculation: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: api.confirm }))
mockNuxtImport('useNotification', () => () => ({ success: api.success }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: api.error }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: (value: string) => value }))

const messages = { ja, en, zh, ko, es, de }
const Button = defineComponent({ props: ['label', 'loading', 'disabled'], setup: props => () => h('button', { disabled: props.disabled, 'data-loading': String(!!props.loading) }, props.label) })
function item(id: number, status: CirculationDocumentListItem['status']): CirculationDocumentListItem {
  return { id, scopeType: 'TEAM', scopeId: 12, title: 'Draft title', body: null, status, createdBy: 1, createdByName: 'A', dueDate: null, stampDisplayStyle: 'DEFAULT', totalRecipientCount: 2, stampedCount: 0, createdAt: '2026-10-01T00:00:00Z', updatedAt: '2026-10-01T00:00:00Z' }
}
function render(canManage: boolean | undefined = true, scopeType: 'TEAM' | 'ORGANIZATION' = 'TEAM', locale: keyof typeof messages = 'ja') {
  return mount(CirculationList, { props: { scopeType, scopeId: 'scope-slug', canManage }, global: { plugins: [createI18n({ legacy: false, locale, fallbackLocale: false, messages })], stubs: { Button, Select: true, LoadingBounce: true } } })
}
type Wrapper = ReturnType<typeof render>
const wrappers: Wrapper[] = []
async function setup(canManage: boolean | undefined = true, scopeType: 'TEAM' | 'ORGANIZATION' = 'TEAM', locale: keyof typeof messages = 'ja') {
  const wrapper = render(canManage, scopeType, locale); wrappers.push(wrapper); await flushPromises(); return wrapper
}
function confirmation(): { header: string, message: string, acceptLabel: string, accept: () => Promise<void> } { return api.confirm.mock.lastCall![0] }
async function open(wrapper: Wrapper) { await wrapper.get('[data-testid="circulation-activate-1"]').trigger('click'); return confirmation() }
beforeEach(() => {
  vi.resetAllMocks()
  api.list.mockResolvedValue({ data: [item(1, 'DRAFT'), item(2, 'ACTIVE'), item(3, 'COMPLETED'), item(4, 'CANCELLED')] })
  api.activate.mockResolvedValue(undefined)
})
afterEach(() => wrappers.splice(0).forEach(wrapper => wrapper.unmount()))

describe('CMP-261127-0607 下書き回覧の配布開始', () => {
  it.each(['TEAM', 'ORGANIZATION'] as const)('%s の下書きにだけ開始を出し、確認後に数値スコープIDで開始して一覧を更新する', async (scope) => {
    const wrapper = await setup(true, scope)
    expect(wrapper.findAll('[data-testid^="circulation-activate-"]')).toHaveLength(1)
    const options = await open(wrapper)
    expect(api.activate).not.toHaveBeenCalled()
    api.list.mockResolvedValue({ data: [item(1, 'ACTIVE')] })
    await options.accept(); await flushPromises()
    expect(api.activate).toHaveBeenCalledExactlyOnceWith(scope === 'TEAM' ? 'team' : 'organization', '12', 1)
    expect(api.list).toHaveBeenCalledTimes(2)
    expect(api.success).toHaveBeenCalledOnce()
    expect(wrapper.find('[data-testid="circulation-activate-1"]').exists()).toBe(false)
    expect(wrapper.emitted('select')).toBeUndefined()
  })
  it.each([false, undefined])('管理権限%sでは開始を表示しない', async (permission) => {
    const wrapper = await setup(false)
    await wrapper.setProps({ canManage: permission })
    expect(wrapper.findAll('[data-testid^="circulation-activate-"]')).toHaveLength(0)
  })
  it('確認を取り消したときは開始も再取得もしない', async () => {
    const wrapper = await setup(); await open(wrapper)
    expect(api.activate).not.toHaveBeenCalled(); expect(api.list).toHaveBeenCalledTimes(1)
  })
  it('確認中に管理権限を失ったら開始しない', async () => {
    const wrapper = await setup(); const options = await open(wrapper)
    await wrapper.setProps({ canManage: false }); await options.accept()
    expect(api.activate).not.toHaveBeenCalled()
  })
  it('スコープのpropsだけ切り替わって旧一覧が残っても開始を出さず、旧確認も送信しない', async () => {
    const wrapper = await setup(); const options = await open(wrapper)
    await wrapper.setProps({ scopeId: 'another-scope' })
    expect(wrapper.find('[data-testid="circulation-activate-1"]').exists()).toBe(false)
    await options.accept(); expect(api.activate).not.toHaveBeenCalled()
  })
  it.each([{ data: [] }, { data: [item(1, 'CANCELLED')] }])('確認中の再取得で下書きが消えた・取消済みになった場合は開始しない', async (updated) => {
    const wrapper = await setup(); const options = await open(wrapper)
    api.list.mockResolvedValue(updated)
    await (wrapper.vm.$.exposed as { refresh: () => Promise<void> }).refresh()
    await options.accept(); expect(api.activate).not.toHaveBeenCalled()
  })
  it.each([400, 403, 404, 500])('開始が%sで拒否されたら理由を通知し成功・再取得を行わない', async (statusCode) => {
    const wrapper = await setup(); const options = await open(wrapper)
    const error = { statusCode }; api.activate.mockRejectedValue(error)
    await options.accept()
    expect(api.error).toHaveBeenCalledWith(error, ja.circulation.list.activate.failed)
    expect(api.success).not.toHaveBeenCalled(); expect(api.list).toHaveBeenCalledTimes(1)
  })
  it('同じ確認を連続承認しても通信中・成功後とも開始は一度だけ', async () => {
    let resolve!: () => void
    api.activate.mockReturnValue(new Promise<void>((done) => { resolve = done }))
    const wrapper = await setup(); const options = await open(wrapper)
    const pending = options.accept(); await options.accept(); await flushPromises()
    expect(wrapper.get('[data-testid="circulation-activate-1"]').attributes('disabled')).toBeDefined()
    expect(api.activate).toHaveBeenCalledOnce()
    resolve(); await pending; await options.accept()
    expect(api.activate).toHaveBeenCalledOnce()
  })
  it.each(['scope', 'unmount'] as const)('開始待ちに%sが起きたら別画面へ成功通知や再取得をしない', async (change) => {
    let resolve!: () => void
    api.activate.mockReturnValue(new Promise<void>((done) => { resolve = done }))
    const wrapper = await setup(); const options = await open(wrapper)
    const pending = options.accept()
    if (change === 'scope') await wrapper.setProps({ scopeId: 'another-scope' })
    else wrapper.unmount()
    resolve(); await pending
    expect(api.success).not.toHaveBeenCalled()
    expect(api.list).toHaveBeenCalledTimes(1)
  })
  it('開始成功後の再取得失敗は取得エラーとし、再試行では開始を再送しない', async () => {
    const wrapper = await setup(); const options = await open(wrapper)
    api.list.mockRejectedValueOnce(new Error('reload'))
    await options.accept(); await flushPromises()
    expect(api.success).toHaveBeenCalledOnce(); expect(api.error).not.toHaveBeenCalled()
    const retry = wrapper.findAll('button').find(button => button.text() === 'common.scopeShell.retry')!
    expect(retry.exists()).toBe(true)
    api.list.mockResolvedValue({ data: [item(1, 'ACTIVE')] }); await retry.trigger('click'); await flushPromises()
    expect(api.activate).toHaveBeenCalledOnce()
    expect(wrapper.find('[data-testid="circulation-activate-1"]').exists()).toBe(false)
  })
  it.each(Object.keys(messages) as (keyof typeof messages)[])('%s の実辞書で開始・確認・成功文言を表示する', async (locale) => {
    const wrapper = await setup(true, 'TEAM', locale); const dictionary = messages[locale].circulation.list.activate
    expect(wrapper.get('[data-testid="circulation-activate-1"]').text()).toBe(dictionary.button)
    const options = await open(wrapper)
    expect(options.header).toBe(dictionary.confirm_title)
    expect(options.message).toBe(dictionary.confirm_message.replace('{title}', 'Draft title'))
    expect(options.acceptLabel).toBe(dictionary.accept)
    await options.accept(); expect(api.success).toHaveBeenCalledWith(dictionary.success)
  })
})

describe('CMP-261227-0758 作成途中で残った下書きを見せる', () => {
  it.each([
    ['COMPLETED', undefined],
    ['DRAFT', 'DRAFT'],
    [undefined, undefined],
  ] as const)('絞り込み %s からは %s で取り直す', async (current, expected) => {
    const wrapper = await setup()
    wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', current)
    await flushPromises()
    api.list.mockClear()
    await (wrapper.vm as unknown as { showDrafts: () => Promise<void> | void }).showDrafts()
    await flushPromises()
    expect(api.list).toHaveBeenCalledExactlyOnceWith('team', 'scope-slug', { status: expected })
  })
})

describe('CMP-261227-0758 一覧の取得が重なったときは、最後の取得だけを反映する', () => {
  function deferred() {
    let resolve!: (value: { data: CirculationDocumentListItem[] }) => void
    let reject!: (reason: unknown) => void
    const promise = new Promise<{ data: CirculationDocumentListItem[] }>((res, rej) => { resolve = res; reject = rej })
    return { promise, resolve, reject }
  }
  /** 絞り込みの取得を保留にしたまま showDrafts で下書きの見える取り直しを始める。 */
  async function overlap() {
    const wrapper = await setup()
    const older = deferred()
    const newer = deferred()
    api.list.mockReturnValueOnce(older.promise).mockReturnValueOnce(newer.promise)
    wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 'ACTIVE')
    await flushPromises()
    ;(wrapper.vm as unknown as { showDrafts: () => void }).showDrafts()
    await flushPromises()
    expect(api.list).toHaveBeenCalledTimes(3)
    return { wrapper, older, newer }
  }
  const draftShown = (wrapper: Wrapper) => wrapper.find('[data-testid="circulation-item-1"]').exists()

  it.each(['成功', '失敗'])('古い取得の%sが後から届いても、下書きのある一覧を保つ', async (result) => {
    const { wrapper, older, newer } = await overlap()
    newer.resolve({ data: [item(1, 'DRAFT')] })
    await flushPromises()
    if (result === '成功') older.resolve({ data: [item(2, 'ACTIVE')] })
    else older.reject(new Error('x'))
    await flushPromises()
    expect(draftShown(wrapper)).toBe(true)
    expect(wrapper.find('[data-testid="circulation-item-2"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('common.scopeShell.load_error_title')
    expect(wrapper.find('[data-testid="circulation-activate-1"]').exists()).toBe(true)
  })

  it.each(['成功', '失敗'])('古い取得の%sが先に届いても、最新の取得を待っている表示を崩さない', async (result) => {
    const { wrapper, older, newer } = await overlap()
    if (result === '成功') older.resolve({ data: [item(2, 'ACTIVE')] })
    else older.reject(new Error('x'))
    await flushPromises()
    expect(wrapper.findComponent({ name: 'LoadingBounce' }).exists()).toBe(true)
    newer.resolve({ data: [item(1, 'DRAFT')] })
    await flushPromises()
    expect(draftShown(wrapper)).toBe(true)
    expect(wrapper.findComponent({ name: 'LoadingBounce' }).exists()).toBe(false)
  })
})

describe('CMP-261227-0758 F2: 配布開始の確認に添付の件数を出す', () => {
  async function message(attachmentCount: number | null | undefined) {
    api.list.mockResolvedValue({ data: [{ ...item(1, 'DRAFT'), attachmentCount }] })
    const wrapper = await setup()
    return (await open(wrapper)).message
  }
  const base = '「Draft title」の配布を開始しますか？'

  it('件数があれば出し、0件なら添付なしと出す', async () => {
    expect(await message(2)).toBe(`${base}（添付ファイル2件）`)
    expect(await message(0)).toBe(`${base}（添付ファイルなし）`)
  })

  it.each([null, undefined])('件数が%sなら件数の文を出さない', async (count) => {
    expect(await message(count)).toBe(base)
  })
})
