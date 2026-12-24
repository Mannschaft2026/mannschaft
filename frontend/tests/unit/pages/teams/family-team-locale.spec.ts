// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import Presence from '~/pages/teams/[slug]/presence.vue'
import CoinToss from '~/pages/teams/[slug]/coin-toss.vue'
import Anniversaries from '~/pages/teams/[slug]/anniversaries.vue'
import Duties from '~/pages/teams/[slug]/duties.vue'
import ShoppingLists from '~/pages/teams/[slug]/shopping-lists.vue'

/**
 * CMP-260905-2214: 在席・コイントス・記念日・当番・買い物リストの5画面を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・値の埋め込み・コードの訳・言語切替を見る。
 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => ({
  presenceStatus: vi.fn(), presenceHistory: vi.fn(), presenceStats: vi.fn(), goingOut: vi.fn(), goHome: vi.fn(),
  create: vi.fn(), toss: vi.fn(), coinHistory: vi.fn(), share: vi.fn(),
  anniversaries: vi.fn(), upcoming: vi.fn(), deleteAnniversary: vi.fn(),
  duties: vi.fn(), todayDuties: vi.fn(), deleteDuty: vi.fn(), updateDuty: vi.fn(), members: vi.fn(), channels: vi.fn(),
  lists: vi.fn(), items: vi.fn(), createItem: vi.fn(), checkItem: vi.fn(), deleteItem: vi.fn(), deleteChecked: vi.fn(), deleteList: vi.fn(),
}))
const showError = vi.hoisted(() => vi.fn())
const showSuccess = vi.hoisted(() => vi.fn())
const showWarn = vi.hoisted(() => vi.fn())
const confirmMock = vi.fn()

mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => ({ showError, showSuccess, showWarn }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(true), loadPermissions: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('usePresenceApi', () => () => ({
  getStatus: api.presenceStatus, getHistory: api.presenceHistory, getStats: api.presenceStats, goingOut: api.goingOut, goHome: api.goHome,
}))
mockNuxtImport('useCoinTossApi', () => () => ({ toss: api.toss, getHistory: api.coinHistory, shareToChat: api.share }))
mockNuxtImport('useAnniversaryApi', () => () => ({ listAnniversaries: api.anniversaries, getUpcoming: api.upcoming, createAnniversary: api.create, deleteAnniversary: api.deleteAnniversary }))
mockNuxtImport('useDutyApi', () => () => ({ listDuties: api.duties, getTodayDuties: api.todayDuties, createDuty: api.create, updateDuty: api.updateDuty, deleteDuty: api.deleteDuty }))
mockNuxtImport('useTeamApi', () => () => ({ getAllMembers: api.members }))
mockNuxtImport('useChatApi', () => () => ({ getChannels: api.channels }))
mockNuxtImport('useTeamShellContext', () => () => ({ team: ref({ numericId: 7 }) }))
mockNuxtImport('useShoppingListApi', () => () => ({
  createShoppingList: api.create, listShoppingLists: api.lists, listItems: api.items, createItem: api.createItem, checkItem: api.checkItem,
  deleteItem: api.deleteItem, deleteCheckedItems: api.deleteChecked, deleteShoppingList: api.deleteList,
}))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'family_team') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, key: string, values: Record<string, string | number> = {}): string {
  const found = `familyTeam.${key}`.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${key}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue'],
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'value', 'icon', 'aria-label'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    ...(Array.isArray(attrs.options) ? { 'data-options': JSON.stringify(attrs.options) } : {}),
    'data-testid': attrs['data-testid'],
    onClick: attrs.onClick,
  }, [slots.header?.(), slots.default?.(), slots.footer?.()]),
})
// タブと切替ボタンは v-model を動かせる代用品にする
const modelStub = (name: string, attr: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:value', 'update:modelValue'],
  setup: (_, { attrs, slots }) => () => h('div', { [attr]: '', 'data-options': Array.isArray(attrs.options) ? JSON.stringify(attrs.options) : undefined }, slots.default?.()),
})

async function render(component: Parameters<typeof mount>[0], locale: Locale) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const names = ['PageHeader', 'SectionCard', 'Button', 'Select', 'Column', 'Dialog', 'InputText', 'InputNumber', 'Checkbox', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'PageLoading', 'LoadingBounce', 'Tag', 'DataTable', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeNotFound']
  const stubs = { ...Object.fromEntries(names.map(n => [n, passthrough(n)])), Tabs: modelStub('Tabs', 'data-tabs'), SelectButton: modelStub('SelectButton', 'data-select-button'), NuxtLink: passthrough('NuxtLink') }
  const wrapper = mount(component, { global: { plugins: [i18n], stubs } })
  await flushPromises()
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function expectTranslated(wrapper: Wrapper, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:familyTeam|button)\.[a-z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
}
/** 属性（ラベル・入力例など）と本文をまとめた文字列に、辞書の文言がすべて出ること。 */
function expectTexts(wrapper: Wrapper, locale: Locale, keys: string[]) {
  const shown = [wrapper.text(), ...wrapper.findAll('*').flatMap(e => Object.values(e.attributes()))]
  for (const key of keys) expect(shown.some(s => s.includes(text(locale, key))), key).toBe(true)
}
const tags = (wrapper: Wrapper) => wrapper.findAll('[data-value]').map(e => e.attributes('data-value'))
const clickIcon = async (wrapper: Wrapper, icon: string) => {
  await wrapper.find(`[data-icon="pi ${icon}"]`).trigger('click')
  await flushPromises()
}

const buttonLabel = (wrapper: Wrapper, icon: string) => wrapper.find(`[data-icon="pi ${icon}"]`).attributes('data-label')
/** ラベルと、その入力欄の入力例の組（画面の並び順）。隣の欄との取り違えを検出する。 */
const fields = (wrapper: Wrapper) => wrapper.findAll('label').map(l => [l.text(), l.element.parentElement?.querySelector('[data-placeholder]')?.getAttribute('data-placeholder') ?? null])
const common = (locale: Locale, key: string) => ((messages[locale].button as Tree)[key] as string)
const footer = async (wrapper: Wrapper, label: string) => {
  await wrapper.findAll(`[data-label="${label}"]`).at(-1)!.trigger('click')
  await flushPromises()
}

const user = { id: 1, displayName: 'A' }
beforeEach(() => {
  vi.resetAllMocks()
  vi.stubGlobal('confirm', confirmMock)
  confirmMock.mockReturnValue(true)
  api.presenceStatus.mockResolvedValue({ data: [
    { user, status: 'HOME', destination: null, expectedReturnAt: null },
    { user: { id: 2, displayName: 'B' }, status: 'GOING_OUT', destination: 'X', expectedReturnAt: '18:00' },
    { user: { id: 4, displayName: 'D' }, status: 'UNKNOWN', destination: null, expectedReturnAt: null },
    { user: { id: 3, displayName: 'C' }, status: 'NEW_STATUS', destination: null, expectedReturnAt: null },
  ] })
  api.presenceHistory.mockResolvedValue({ data: [{ id: 1, eventType: 'GOING_OUT', user, createdAt: 't1' }, { id: 2, eventType: 'HOME', user, createdAt: 't2' }] })
  api.presenceStats.mockResolvedValue({ data: { totalEvents: 11, totalGoingOutEvents: 6, totalHomeEvents: 5, overdueCount: 2, memberStats: [{ userId: 1 }] } })
  api.toss.mockResolvedValue({ data: { id: 1, mode: 'COIN', resultIndex: 1, result: '裏', question: null, sharedToChat: false } })
  api.coinHistory.mockResolvedValue({ data: [
    { id: 1, mode: 'COIN', resultIndex: 0, result: '表', createdAt: 't' },
    { id: 2, mode: 'CUSTOM', resultIndex: 0, result: 'Pizza', createdAt: 't' },
    { id: 3, mode: 'NEW_MODE', resultIndex: 0, result: 'Z', createdAt: 't' },
  ] })
  const anniversary = { id: 1, name: 'N', date: '2026-05-01', repeatAnnually: true, notifyDaysBefore: 9 }
  api.anniversaries.mockResolvedValue({ data: [anniversary] })
  api.upcoming.mockResolvedValue({ data: [anniversary] })
  api.duties.mockResolvedValue({ data: ['DAILY', 'WEEKLY', 'NEW_TYPE'].map((rotationType, id) => ({ id, dutyName: 'N', rotationType, memberOrder: [1], startDate: '2026-05-01', icon: '*', enabled: id !== 0 })) })
  api.todayDuties.mockResolvedValue({ data: [{ dutyId: 1, dutyName: 'N', icon: '*', assigneeUserId: 42 }] })
  api.members.mockResolvedValue({ data: [{ userId: 1, displayName: 'A', roleName: 'MEMBER' }] })
  api.channels.mockResolvedValue({ data: [{
    id: 30, identity: { channelType: 'TEAM_PUBLIC', teamId: 7 }, meta: { name: 'general' },
    settings: { isArchived: false, isInquiryChannel: false }, dmPartner: null, derivedName: null,
  }] })
  api.lists.mockResolvedValue({ data: [{ id: 1, name: 'N', template: true, status: 'ARCHIVED' }] })
  api.items.mockResolvedValue({ data: [{ id: 1, name: 'I', checked: true }] })
})

describe.each(locales)('在席・コイントス・記念日・当番・買い物リスト（%s）', (locale) => {
  it('在席: 状態・外出の入力欄', async () => {
    const { wrapper } = await render(Presence, locale)
    expectTranslated(wrapper, locale)
    expect(wrapper.findAll('p.font-medium').slice(0, 4).map(p => p.text())).toEqual([text(locale, 'presence.status.HOME'), text(locale, 'presence.status.GOING_OUT'), text(locale, 'presence.status.UNKNOWN'), 'NEW_STATUS'])
    expect(wrapper.text()).toContain(text(locale, 'presence.expected_return_value', { datetime: '18:00' }))
    expectTexts(wrapper, locale, ['title', 'go_out', 'go_home', 'tab_status', 'tab_history', 'tab_stats', 'stats.loading', 'form.title', 'form.destination', 'form.destination_placeholder', 'form.expected_return', 'form.message', 'form.message_placeholder'].map(k => `presence.${k}`))
  })

  it('在席: 履歴と統計の値の対応', async () => {
    const { wrapper } = await render(Presence, locale)
    const tabs = wrapper.findComponent({ name: 'Tabs' })
    tabs.vm.$emit('update:value', 1)
    await flushPromises()
    expect(tags(wrapper)).toEqual([text(locale, 'presence.event.GOING_OUT'), text(locale, 'presence.event.HOME')])
    tabs.vm.$emit('update:value', 2)
    await flushPromises()
    expectTranslated(wrapper, locale)
    const numbers = wrapper.findAll('p.text-2xl').map(p => `${p.element.previousElementSibling?.textContent}=${p.text()}`)
    expect(numbers).toEqual([['total', 11], ['going_out', 6], ['home', 5], ['overdue', 2]].map(([k, v]) => `${text(locale, `presence.stats.${k}`)}=${v}`))
    expectTexts(wrapper, locale, ['by_member', 'user_id', 'going_out_count', 'home_count', 'overdue_count'].map(k => `presence.stats.${k}`))
  })

  it('ボタンと入力欄の並び（取り違えの検出）', async () => {
    const f = (g: string, ...keys: (string | [string, string])[]) => keys.map(k => typeof k === 'string' ? [text(locale, `${g}.${k}`), null] : k.map(x => text(locale, `${g}.${x}`)))
    const presence = (await render(Presence, locale)).wrapper
    expect(buttonLabel(presence, 'pi-sign-out')).toBe(text(locale, 'presence.go_out'))
    expect(buttonLabel(presence, 'pi-home')).toBe(text(locale, 'presence.go_home'))
    expect(fields(presence)).toEqual(f('presence.form', ['destination', 'destination_placeholder'], 'expected_return', ['message', 'message_placeholder']))
    presence.findComponent({ name: 'Tabs' }).vm.$emit('update:value', 2)
    await flushPromises()
    expect(presence.findAll('[data-header]').map(e => e.attributes('data-header')).slice(0, 4)).toEqual(['user_id', 'going_out_count', 'home_count', 'overdue_count'].map(k => text(locale, `presence.stats.${k}`)))
    const coin = (await render(CoinToss, locale)).wrapper
    expect(buttonLabel(coin, 'pi-history')).toBe(text(locale, 'coin_toss.history'))
    expect(fields(coin)).toEqual(f('coin_toss', 'mode_label', ['question', 'question_placeholder']))
    const anniversaries = (await render(Anniversaries, locale)).wrapper
    expect(fields(anniversaries)).toEqual(f('anniversary.form', ['name', 'name_placeholder'], 'date', 'repeat', 'notify_days'))
    const duties = (await render(Duties, locale)).wrapper
    expect(fields(duties)).toEqual(f('duty.form', ['name', 'name_placeholder'], 'rotation_type', 'start_date', 'icon', 'enabled'))
    const shopping = (await render(ShoppingLists, locale)).wrapper
    expect(fields(shopping)).toEqual(f('shopping.form', ['name', 'name_placeholder'], 'save_as_template'))
    for (const page of [anniversaries, duties, shopping]) {
      const labels = () => page.findAll('[data-label]').map(e => e.attributes('data-label')).slice(-2)
      expect(labels()).toEqual([common(locale, 'cancel'), common(locale, 'create')])
      await clickIcon(page, 'pi-pencil')
      expect(labels()).toEqual([common(locale, 'cancel'), common(locale, 'update')])
    }
  })

  it('保存・共有・品物の操作の失敗と、空の表示', async () => {
    for (const fn of [api.create, api.updateDuty, api.share, api.createItem, api.checkItem, api.deleteItem, api.deleteList]) fn.mockRejectedValue(new Error('x'))
    const last = () => showError.mock.lastCall?.[0]
    for (const page of [Anniversaries, ShoppingLists]) {
      showError.mockClear()
      await footer((await render(page, locale)).wrapper, common(locale, 'create'))
      expect(last()).toBe(text(locale, 'common.save_failed'))
    }
    showError.mockClear()
    const duties = (await render(Duties, locale)).wrapper
    await clickIcon(duties, 'pi-pencil')
    await footer(duties, common(locale, 'update'))
    expect(last()).toBe(text(locale, 'common.save_failed'))
    const { wrapper } = await render(ShoppingLists, locale)
    wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'I')
    await wrapper.findAll('[data-icon="pi pi-plus"]')[1]!.trigger('click')
    await flushPromises()
    expect(last()).toBe(text(locale, 'shopping.item_add_failed'))
    wrapper.findComponent({ name: 'Checkbox' }).vm.$emit('update:modelValue', false)
    await flushPromises()
    expect(last()).toBe(text(locale, 'common.update_failed'))
    await clickIcon(wrapper, 'pi-times')
    expect(last()).toBe(text(locale, 'common.delete_failed'))
    await clickIcon(wrapper, 'pi-trash')
    expect(confirmMock).toHaveBeenLastCalledWith(text(locale, 'common.delete_confirm', { name: 'N' }))
    api.lists.mockResolvedValue({ data: [] })
    expectTexts((await render(ShoppingLists, locale)).wrapper, locale, ['shopping.select_prompt'])

    api.presenceStatus.mockResolvedValue({ data: [] })
    api.presenceHistory.mockResolvedValue({ data: [] })
    api.coinHistory.mockResolvedValue({ data: [] })
    const presence = (await render(Presence, locale)).wrapper
    expectTexts(presence, locale, ['presence.empty', 'common.history_empty'])
    const coin = (await render(CoinToss, locale)).wrapper
    expectTexts(coin, locale, ['common.history_empty'])
    vi.useFakeTimers()
    try {
      await coin.find(`[data-label="${text(locale, 'coin_toss.action.COIN')}"]`).trigger('click')
      await vi.advanceTimersByTimeAsync(1100)
      await coin.find('[data-icon="pi pi-share-alt"]').trigger('click')
      await vi.advanceTimersByTimeAsync(10)
      await coin.find(`[data-label="${text(locale, 'coin_toss.share_submit')}"]`).trigger('click')
      await vi.advanceTimersByTimeAsync(10)
    }
    finally {
      vi.useRealTimers()
    }
    expect(last()).toBe(text(locale, 'coin_toss.share_failed'))
  })

  it('在席: 失敗の通知', async () => {
    for (const fn of [api.presenceStatus, api.presenceHistory, api.presenceStats, api.goHome, api.goingOut]) fn.mockRejectedValue(new Error('x'))
    const { wrapper } = await render(Presence, locale)
    wrapper.findComponent({ name: 'Tabs' }).vm.$emit('update:value', 1)
    await flushPromises()
    wrapper.findComponent({ name: 'Tabs' }).vm.$emit('update:value', 2)
    await flushPromises()
    await clickIcon(wrapper, 'pi-home')
    await wrapper.findAll(`[data-label="${text(locale, 'presence.go_out')}"]`)[1]!.trigger('click')
    await flushPromises()
    expect(showError.mock.calls.map(c => c[0])).toEqual(
      ['presence.load_failed', 'common.history_load_failed', 'presence.stats_load_failed', 'presence.home_failed', 'presence.going_out_failed'].map(k => text(locale, k)),
    )
  })

  it('コイントス: モード・ボタン・結果の面・履歴', async () => {
    vi.useFakeTimers()
    try {
      const { wrapper } = await render(CoinToss, locale)
      const select = wrapper.findComponent({ name: 'SelectButton' })
      expect((JSON.parse(select.attributes('data-options')!) as { label: string }[]).map(o => o.label)).toEqual(['COIN', 'DICE', 'CUSTOM'].map(m => text(locale, `coin_toss.mode.${m}`)))
      await wrapper.find(`[data-label="${text(locale, 'coin_toss.action.COIN')}"]`).trigger('click')
      await vi.advanceTimersByTimeAsync(1100)
      expect(wrapper.find('p.text-2xl').text()).toBe(text(locale, 'coin_toss.side.tails'))
      await wrapper.find('[data-icon="pi pi-history"]').trigger('click')
      await vi.advanceTimersByTimeAsync(10)
      expect(wrapper.findAll('p.font-semibold').map(p => p.text())).toEqual([text(locale, 'coin_toss.side.heads'), 'Pizza', 'Z'])
      expect(tags(wrapper)).toEqual([text(locale, 'coin_toss.mode.COIN'), text(locale, 'coin_toss.mode.CUSTOM'), 'NEW_MODE'])
      for (const mode of ['DICE', 'CUSTOM']) {
        select.vm.$emit('update:modelValue', mode)
        await vi.advanceTimersByTimeAsync(10)
        expectTexts(wrapper, locale, [`coin_toss.action.${mode}`])
      }
      expectTranslated(wrapper, locale)
      expect(wrapper.html()).toContain(text(locale, 'coin_toss.option_placeholder', { number: 2 }))
      expectTexts(wrapper, locale, ['title', 'mode_label', 'question', 'question_placeholder', 'options', 'add_option', 'share', 'history_title'].map(k => `coin_toss.${k}`))
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('コイントス: 失敗の通知', async () => {
    const { wrapper } = await render(CoinToss, locale)
    api.toss.mockRejectedValue(new Error('x'))
    api.coinHistory.mockRejectedValue(new Error('x'))
    await wrapper.find(`[data-label="${text(locale, 'coin_toss.action.COIN')}"]`).trigger('click')
    await clickIcon(wrapper, 'pi-history')
    expect(showError.mock.calls.map(c => c[0])).toEqual([text(locale, 'coin_toss.toss_failed'), text(locale, 'common.history_load_failed')])
  })

  it('記念日: 一覧・作成と編集・削除の確認', async () => {
    api.deleteAnniversary.mockRejectedValue(new Error('x'))
    const { wrapper } = await render(Anniversaries, locale)
    expectTranslated(wrapper, locale)
    const [before, after] = text(locale, 'anniversary.days_left').split('{count}') as [string, string]
    const badge = tags(wrapper)[0]!
    expect(badge.startsWith(before) && badge.endsWith(after)).toBe(true)
    expect(badge.slice(before.length, badge.length - after.length)).toMatch(/^\d+$/)
    expect(wrapper.text()).toContain(text(locale, 'anniversary.notify_before', { count: 9 }))
    expectTexts(wrapper, locale, ['title', 'add', 'upcoming', 'yearly', 'form.name', 'form.name_placeholder', 'form.date', 'form.repeat', 'form.notify_days'].map(k => `anniversary.${k}`))
    await clickIcon(wrapper, 'pi-pencil')
    expectTexts(wrapper, locale, ['anniversary.edit'])
    await clickIcon(wrapper, 'pi-trash')
    expect(confirmMock).toHaveBeenCalledWith(text(locale, 'common.delete_confirm', { name: 'N' }))
    expect(showError).toHaveBeenCalledWith(text(locale, 'common.delete_failed'))
  })

  it('当番: 種別・担当者・開始日・無効・削除の確認', async () => {
    api.deleteDuty.mockRejectedValue(new Error('x'))
    const { wrapper } = await render(Duties, locale)
    expectTranslated(wrapper, locale)
    expect(tags(wrapper)).toEqual([text(locale, 'duty.rotation.DAILY'), text(locale, 'duty.disabled'), text(locale, 'duty.rotation.WEEKLY'), 'NEW_TYPE'])
    expect(wrapper.text()).toContain(text(locale, 'duty.assignee_id', { id: 42 }))
    expect(wrapper.text()).toContain(text(locale, 'duty.start_date_value', { date: '2026-05-01' }))
    expect((JSON.parse(wrapper.find('[data-options]').attributes('data-options')!) as { label: string }[]).map(o => o.label)).toEqual(['DAILY', 'WEEKLY'].map(k => text(locale, `duty.rotation.${k}`)))
    expectTexts(wrapper, locale, ['title', 'add', 'today', 'form.name', 'form.name_placeholder', 'form.rotation_type', 'form.start_date', 'form.icon', 'form.enabled'].map(k => `duty.${k}`))
    await clickIcon(wrapper, 'pi-pencil')
    expectTexts(wrapper, locale, ['duty.edit'])
    await clickIcon(wrapper, 'pi-trash')
    expect(confirmMock).toHaveBeenCalledWith(text(locale, 'common.delete_confirm', { name: 'N' }))
    expect(showError).toHaveBeenCalledWith(text(locale, 'common.delete_failed'))
  })

  it('当番: 担当メンバーの選択と保存の失敗', async () => {
    const members = (...names: string[]) => ({ data: names.map((displayName, i) => ({ userId: i + 1, displayName, roleName: 'MEMBER' })) })
    const openCreate = async () => {
      const { wrapper } = await render(Duties, locale)
      await clickIcon(wrapper, 'pi-plus')
      return wrapper
    }
    const form = (...keys: string[]) => keys.map(k => `duty.form.${k}`)

    api.members.mockResolvedValue(members('A', 'B'))
    const picker = await openCreate()
    expectTexts(picker, locale, form('members', 'members_required'))
    await picker.find('[data-testid="duty-add-1"]').trigger('click')
    for (const [key, name] of [['member_add', 'B'], ['member_up', 'A'], ['member_down', 'A'], ['member_remove', 'A']] as const) {
      expect(picker.html(), key).toContain(text(locale, `duty.form.${key}`, { name }))
    }
    expectTranslated(picker, locale)

    // 候補に居ない担当者
    api.duties.mockResolvedValue({ data: [{ id: 9, dutyName: 'N', rotationType: 'DAILY', memberOrder: [99], startDate: '2026-05-01', icon: '*', enabled: true }] })
    const unavailable = (await render(Duties, locale)).wrapper
    await clickIcon(unavailable, 'pi-pencil')
    expectTexts(unavailable, locale, form('member_unavailable', 'member_unavailable_remove'))
    expectTranslated(unavailable, locale)

    api.create.mockRejectedValue(Object.assign(new Error('x'), { statusCode: 400, data: { error: { code: 'FAMILY_033' } } }))
    const rejected = await openCreate()
    rejected.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'N')
    await rejected.find('[data-testid="duty-add-1"]').trigger('click')
    await rejected.find('[data-testid="duty-save"]').trigger('click')
    await flushPromises()
    expect(showWarn).toHaveBeenLastCalledWith(text(locale, 'duty.form.member_reselect'))

    api.members.mockReturnValue(new Promise(() => {}))
    expectTexts(await openCreate(), locale, form('members_loading'))
    api.members.mockResolvedValue({ data: [] })
    expectTexts(await openCreate(), locale, form('members_empty'))
    api.members.mockRejectedValue(new Error('x'))
    const failed = await openCreate()
    expectTexts(failed, locale, [...form('members_load_failed'), 'common.retry'])
    expectTranslated(failed, locale)
  })

  it('コイントス: 共有ダイアログと共有後の表示', async () => {
    // 共有に成功すると画面が結果を書き換えるので、開くたびに新しい結果を返す
    api.toss.mockImplementation(async () => ({ data: { id: 1, mode: 'COIN', resultIndex: 1, result: '裏', question: null, sharedToChat: false } }))
    const open = async () => {
      const { wrapper } = await render(CoinToss, locale)
      vi.useFakeTimers({ toFake: ['setTimeout'] })
      try {
        await wrapper.find(`[data-label="${text(locale, 'coin_toss.action.COIN')}"]`).trigger('click')
        await vi.advanceTimersByTimeAsync(1100)
      }
      finally {
        vi.useRealTimers()
      }
      await clickIcon(wrapper, 'pi-share-alt')
      return wrapper
    }
    const keys = (...names: string[]) => names.map(k => `coin_toss.${k}`)
    const submit = async (wrapper: Wrapper) => {
      await wrapper.find('[data-testid="coin-share-submit"]').trigger('click')
      await flushPromises()
    }
    const apiError = (status: number, code: string) => Object.assign(new Error(code), { statusCode: status, data: { error: { code } } })

    const ready = await open()
    expectTexts(ready, locale, keys('share_dialog_title', 'share_channel_label', 'share_submit'))
    expectTranslated(ready, locale)
    api.share.mockRejectedValueOnce(apiError(404, 'FAMILY_034'))
    await submit(ready)
    expect(showWarn).toHaveBeenLastCalledWith(text(locale, 'coin_toss.share_channel_not_found'))
    api.share.mockResolvedValueOnce({})
    await submit(ready)
    expect(showSuccess).toHaveBeenLastCalledWith(text(locale, 'coin_toss.share_succeeded'))
    expectTexts(ready, locale, keys('shared', 'share_view_chat'))

    api.share.mockRejectedValueOnce(apiError(409, 'FAMILY_009'))
    await submit(await open())
    expect(showWarn).toHaveBeenLastCalledWith(text(locale, 'coin_toss.share_already'))

    api.channels.mockReturnValue(new Promise(() => {}))
    expectTexts(await open(), locale, keys('share_channels_loading'))
    api.channels.mockResolvedValue({ data: [] })
    const empty = await open()
    expectTexts(empty, locale, keys('share_no_channel', 'share_open_chat'))
    expectTranslated(empty, locale)
    api.channels.mockRejectedValue(new Error('x'))
    const failed = await open()
    expectTexts(failed, locale, [...keys('share_channels_load_failed'), 'common.retry'])
    expectTranslated(failed, locale)
  })

  it('買い物リスト: 一覧・入力欄・チェック済みの削除', async () => {
    api.deleteChecked.mockRejectedValue(new Error('x'))
    const { wrapper } = await render(ShoppingLists, locale)
    expectTranslated(wrapper, locale)
    expect(tags(wrapper)).toEqual([text(locale, 'shopping.template'), text(locale, 'shopping.archived')])
    expectTexts(wrapper, locale, ['title', 'create_list', 'create_title', 'item_placeholder', 'form.name', 'form.name_placeholder', 'form.save_as_template'].map(k => `shopping.${k}`))
    await wrapper.find(`[data-label="${text(locale, 'shopping.clear_checked')}"]`).trigger('click')
    await flushPromises()
    expect(confirmMock).toHaveBeenCalledWith(text(locale, 'shopping.clear_checked_confirm'))
    expect(showError).toHaveBeenCalledWith(text(locale, 'common.delete_failed'))
    await clickIcon(wrapper, 'pi-pencil')
    expectTexts(wrapper, locale, ['shopping.edit_title'])
  })

  it('取得の失敗と空の表示', async () => {
    for (const [page, load, failed, empty] of [
      [Anniversaries, api.anniversaries, 'anniversary.load_failed', 'anniversary.empty'],
      [Duties, api.duties, 'duty.load_failed', 'duty.empty'],
      [ShoppingLists, api.lists, 'shopping.load_failed', 'shopping.empty'],
    ] as const) {
      load.mockRejectedValue(new Error('x'))
      const { wrapper } = await render(page, locale)
      expect(showError).toHaveBeenLastCalledWith(text(locale, failed))
      expectTexts(wrapper, locale, [empty])
    }
    api.lists.mockResolvedValue({ data: [{ id: 1, name: 'N' }] })
    api.items.mockRejectedValue(new Error('x'))
    const { wrapper } = await render(ShoppingLists, locale)
    expect(showError).toHaveBeenLastCalledWith(text(locale, 'shopping.items_load_failed'))
    expectTexts(wrapper, locale, ['shopping.items_empty'])
  })
})

it('日本語の文言は直書きだったときのまま', () => {
  const expected = {
    'presence.go_out': '外出する', 'presence.go_home': '帰宅する', 'presence.stats.overdue': '超過',
    'coin_toss.side.heads': '表', 'coin_toss.side.tails': '裏', 'coin_toss.action.COIN': 'トス！', 'coin_toss.action.DICE': '振る！', 'coin_toss.action.CUSTOM': '決定！',
    'anniversary.days_left': 'あと{count}日', 'anniversary.notify_before': '{count}日前に通知', 'duty.title': '当番管理', 'shopping.title': '買い物リスト',
  }
  for (const [key, value] of Object.entries(expected)) expect(text('ja', key), key).toBe(value)
})

it('表示中に言語を変えると選択肢も変わる', async () => {
  const { wrapper, i18n } = await render(Duties, 'ja')
  expect(wrapper.html()).toContain(text('ja', 'duty.rotation.WEEKLY'))
  i18n.global.locale.value = 'de'
  await flushPromises()
  expect(wrapper.html()).toContain(text('de', 'duty.rotation.WEEKLY'))
  expectTranslated(wrapper, 'de')
})
