// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import CoinToss from '~/pages/teams/[slug]/coin-toss.vue'
import Anniversaries from '~/pages/teams/[slug]/anniversaries.vue'
import Duties from '~/pages/teams/[slug]/duties.vue'

/** CMP-261224-0933: 当番の担当者選択・コイントスの共有先選択・記念日の残り日数。 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => ({
  duties: vi.fn(), todayDuties: vi.fn(), createDuty: vi.fn(), updateDuty: vi.fn(), members: vi.fn(),
  toss: vi.fn(), coinHistory: vi.fn(), share: vi.fn(), channels: vi.fn(),
  anniversaries: vi.fn(), upcoming: vi.fn(), team: vi.fn(),
}))
const notify = vi.hoisted(() => ({ showError: vi.fn(), showSuccess: vi.fn(), showWarn: vi.fn(), showInfo: vi.fn() }))
const zone = vi.hoisted(() => ({ value: 'Asia/Tokyo' }))

mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(true), loadPermissions: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (v: string) => v, userTimezone: ref(zone.value) }))
mockNuxtImport('useDutyApi', () => () => ({ listDuties: api.duties, getTodayDuties: api.todayDuties, createDuty: api.createDuty, updateDuty: api.updateDuty, deleteDuty: vi.fn() }))
// チームは本物の useTeamAccessGate が取得する（実際のページと同じ経路）。coin-toss はシェル外なのでシェルの値は使えない
mockNuxtImport('useTeamApi', () => () => ({ getTeam: api.team, getAllMembers: api.members }))
mockNuxtImport('useCoinTossApi', () => () => ({ toss: api.toss, getHistory: api.coinHistory, shareToChat: api.share }))
mockNuxtImport('useChatApi', () => () => ({ getChannels: api.channels }))
mockNuxtImport('useAnniversaryApi', () => () => ({ listAnniversaries: api.anniversaries, getUpcoming: api.upcoming }))

const read = (name: string) => JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/ja/${name}.json`), 'utf8').replace(/^\uFEFF/, ''))
const messages = { ja: { ...read('common'), ...read('family_team') } }

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false,
  setup: (_, { slots }) => () => h('div', [slots.default?.()]),
})
const Button = defineComponent({
  name: 'Button', inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => h('button', {
    ...attrs,
    'data-label': attrs.label,
    'data-icon': attrs.icon,
    disabled: Boolean(attrs.disabled) || Boolean(attrs.loading),
  }, [attrs.label as string, slots.default?.()]),
})
const Dialog = defineComponent({
  name: 'Dialog', inheritAttrs: false, props: { visible: Boolean },
  setup: (props, { slots }) => () => props.visible ? h('div', { 'data-dialog': '' }, [slots.default?.(), slots.footer?.()]) : null,
})
const InputText = defineComponent({
  name: 'InputText', inheritAttrs: false, props: { modelValue: String }, emits: ['update:modelValue'],
  setup: (props, { attrs, emit }) => () => h('input', {
    ...attrs, value: props.modelValue,
    onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value),
  }),
})
const Select = defineComponent({
  name: 'Select', inheritAttrs: false, props: { options: { type: Array, default: () => [] } },
  setup: props => () => h('div', { 'data-options': JSON.stringify(props.options) }),
})
const Tag = defineComponent({
  name: 'Tag', inheritAttrs: false,
  setup: (_, { attrs }) => () => h('span', { ...attrs, 'data-tag': '' }, attrs.value as string),
})
const NuxtLink = defineComponent({
  name: 'NuxtLink', props: { to: { type: String, default: '' } },
  setup: (props, { slots }) => () => h('a', { href: props.to }, slots.default?.()),
})

async function render(component: Parameters<typeof mount>[0]) {
  const i18n = createI18n({ legacy: false, locale: 'ja', fallbackLocale: false, messages: messages as never })
  const names = ['PageHeader', 'SectionCard', 'InputNumber', 'Checkbox', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeNotFound', 'SelectButton']
  const stubs = { ...Object.fromEntries(names.map(n => [n, passthrough(n)])), Button, Dialog, InputText, Select, Tag, NuxtLink }
  const wrapper = mount(component, { global: { plugins: [i18n], stubs } })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof render>>

const q = (w: Wrapper, id: string) => w.find(`[data-testid="${id}"]`)
const all = (w: Wrapper, id: string) => w.findAll(`[data-testid="${id}"]`)
async function click(w: Wrapper, id: string) {
  await q(w, id).trigger('click')
  await flushPromises()
}
const disabled = (w: Wrapper, id: string) => (q(w, id).element as HTMLButtonElement).disabled
function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}
const apiError = (status: number, code: string) => Object.assign(new Error(code), { statusCode: status, data: { error: { code, message: code } } })

const member = (userId: number, displayName: string, roleName = 'MEMBER') => ({ userId, displayName, roleName, avatarUrl: null, joinedAt: '' })
const members = [member(1, '青木', 'ADMIN'), member(2, '井上'), member(3, '上田', 'DEPUTY_ADMIN'), member(4, '応援', 'SUPPORTER'), member(5, '客', 'GUEST')]
const duty = (memberOrder: number[]) => ({ id: 9, dutyName: 'ゴミ出し', rotationType: 'DAILY', memberOrder, startDate: '2026-05-01', icon: '*', enabled: true })
const channel = (id: number, extra: { teamId?: number; type?: string; archived?: boolean; inquiry?: boolean } = {}) => ({
  id,
  identity: { channelType: extra.type ?? 'TEAM_PUBLIC', teamId: extra.teamId ?? 7, organizationId: null },
  meta: { name: `ch${id}` },
  settings: { isArchived: extra.archived ?? false, isInquiryChannel: extra.inquiry ?? false, isPrivate: false },
  dmPartner: null, derivedName: null,
})

beforeEach(() => {
  vi.resetAllMocks()
  zone.value = 'Asia/Tokyo'
  api.team.mockResolvedValue({ data: { numericId: 7 } })
  api.duties.mockResolvedValue({ data: [] })
  api.todayDuties.mockResolvedValue({ data: [] })
  api.members.mockResolvedValue({ data: members })
  api.createDuty.mockResolvedValue({})
  api.updateDuty.mockResolvedValue({})
  api.toss.mockResolvedValue({ data: { id: 11, mode: 'COIN', resultIndex: 0, result: '表', question: null, sharedToChat: false } })
  api.coinHistory.mockResolvedValue({ data: [{ id: 11, mode: 'COIN', resultIndex: 0, result: '表', createdAt: 't', sharedToChat: false }] })
  api.share.mockResolvedValue({})
  api.channels.mockResolvedValue({ data: [channel(30)] })
  api.anniversaries.mockResolvedValue({ data: [] })
  api.upcoming.mockResolvedValue({ data: [] })
})

describe('当番の担当メンバー', () => {
  async function openCreate() {
    const w = await render(Duties)
    await w.find('[data-icon="pi pi-plus"]').trigger('click')
    await flushPromises()
    return w
  }
  async function openEdit(order: number[]) {
    api.duties.mockResolvedValue({ data: [duty(order)] })
    const w = await render(Duties)
    await w.find('[data-icon="pi pi-pencil"]').trigger('click')
    await flushPromises()
    return w
  }
  const selected = (w: Wrapper) => all(w, 'duty-selected-name').map(e => e.text())
  const fillName = (w: Wrapper) => q(w, 'duty-name').setValue('ゴミ出し')

  it('ダイアログを開くまで候補を取らない', async () => {
    await render(Duties)
    expect(api.members).not.toHaveBeenCalled()
  })

  it('候補は SUPPORTER・GUEST を除く正式メンバー', async () => {
    const w = await openCreate()
    expect(api.members).toHaveBeenCalledWith('s')
    expect(w.findAll('[data-testid^="duty-add-"]').map(e => e.text())).toEqual(['青木', '井上', '上田'])
  })

  it('選んで並べ替えた順に送る', async () => {
    const w = await openCreate()
    await fillName(w)
    for (const id of [1, 2, 3]) await click(w, `duty-add-${id}`)
    await click(w, 'duty-up-3')
    await click(w, 'duty-down-1')
    await click(w, 'duty-remove-2')
    expect(selected(w)).toEqual(['上田', '青木'])
    await click(w, 'duty-save')
    expect(api.createDuty).toHaveBeenCalledWith('s', expect.objectContaining({ dutyName: 'ゴミ出し', memberOrder: [3, 1] }))
  })

  it('操作ボタンに読み上げ名がある', async () => {
    const w = await openCreate()
    await click(w, 'duty-add-1')
    for (const id of ['duty-up-1', 'duty-down-1', 'duty-remove-1']) expect(q(w, id).attributes('aria-label')).toContain('青木')
    expect(disabled(w, 'duty-up-1')).toBe(true)
    expect(disabled(w, 'duty-down-1')).toBe(true)
  })

  it('担当0人・当番名が空・開始日が空では保存できない', async () => {
    const w = await openCreate()
    await fillName(w)
    expect(disabled(w, 'duty-save')).toBe(true)
    expect(q(w, 'duty-members-required').exists()).toBe(true)
    await click(w, 'duty-add-1')
    expect(disabled(w, 'duty-save')).toBe(false)
    expect(q(w, 'duty-members-required').exists()).toBe(false)
    await q(w, 'duty-name').setValue('  ')
    expect(disabled(w, 'duty-save')).toBe(true)
    await fillName(w)
    await q(w, 'duty-start-date').setValue('')
    expect(disabled(w, 'duty-save')).toBe(true)
  })

  it('未選択の案内は補足の色、担当にできない人の案内はエラー色', async () => {
    const created = await openCreate()
    expect(q(created, 'duty-members-required').classes()).toContain('text-surface-500')
    expect(q(created, 'duty-members-required').classes()).not.toContain('text-red-600')
    const edited = await openEdit([99])
    const warning = edited.findAll('p').find(p => p.text() === '担当にできないメンバーを外してください')!
    expect(warning.classes()).toContain('text-red-600')
  })

  it('保存中は二重に送らない', async () => {
    const d = deferred<unknown>()
    api.createDuty.mockReturnValue(d.promise)
    const w = await openCreate()
    await fillName(w)
    await click(w, 'duty-add-1')
    await click(w, 'duty-save')
    await click(w, 'duty-save')
    expect(api.createDuty).toHaveBeenCalledTimes(1)
    expect(disabled(w, 'duty-save')).toBe(true)
    d.resolve({})
    await flushPromises()
  })

  it('保存中はキャンセル・×・Esc で閉じられない', async () => {
    const d = deferred<unknown>()
    api.createDuty.mockReturnValue(d.promise)
    const w = await openCreate()
    await fillName(w)
    await click(w, 'duty-add-1')
    const dialog = w.findComponent({ name: 'Dialog' })
    expect(dialog.vm.$attrs.closable).toBe(true)
    await click(w, 'duty-save')
    expect(dialog.vm.$attrs.closable).toBe(false)
    expect((w.find('[data-label="キャンセル"]').element as HTMLButtonElement).disabled).toBe(true)
    // × と Esc はどちらも Dialog の update:visible で閉じる
    dialog.vm.$emit('update:visible', false)
    await flushPromises()
    expect(w.find('[data-dialog]').exists()).toBe(true)
    d.resolve({})
    await flushPromises()
    expect(w.find('[data-dialog]').exists()).toBe(false)
  })

  it('保存していないときは閉じられる', async () => {
    const w = await openCreate()
    w.findComponent({ name: 'Dialog' }).vm.$emit('update:visible', false)
    await flushPromises()
    expect(w.find('[data-dialog]').exists()).toBe(false)
  })

  it('FAMILY_033 は担当者の選び直しを案内し、ダイアログは開いたまま', async () => {
    api.createDuty.mockRejectedValue(apiError(400, 'FAMILY_033'))
    const w = await openCreate()
    await fillName(w)
    await click(w, 'duty-add-1')
    await click(w, 'duty-add-2')
    // 保存までの間に井上が担当にできなくなった
    api.members.mockResolvedValue({ data: [member(1, '青木', 'ADMIN'), member(2, '井上', 'SUPPORTER')] })
    await click(w, 'duty-save')
    expect(notify.showWarn).toHaveBeenCalledWith('担当にできないメンバーが含まれています。担当者を選び直してください')
    expect(notify.showError).not.toHaveBeenCalled()
    expect(w.find('[data-dialog]').exists()).toBe(true)
    expect(selected(w)).toEqual(['青木', '担当にできないメンバー'])
    expect(disabled(w, 'duty-save')).toBe(true)
  })

  it('その他の保存の失敗は従来の失敗通知', async () => {
    api.createDuty.mockRejectedValue(apiError(400, 'COMMON_001'))
    const w = await openCreate()
    await fillName(w)
    await click(w, 'duty-add-1')
    await click(w, 'duty-save')
    expect(notify.showError).toHaveBeenCalledWith('保存に失敗しました')
    expect(notify.showWarn).not.toHaveBeenCalled()
    expect(w.find('[data-dialog]').exists()).toBe(true)
  })

  it('担当にできないメンバーは示して、外すまで保存できない', async () => {
    const w = await openEdit([2, 99])
    expect(selected(w)).toEqual(['井上', '担当にできないメンバー'])
    expect(disabled(w, 'duty-save')).toBe(true)
    await click(w, 'duty-remove-99')
    expect(disabled(w, 'duty-save')).toBe(false)
    await click(w, 'duty-save')
    expect(api.updateDuty).toHaveBeenCalledWith('s', 9, expect.objectContaining({ memberOrder: [2] }))
  })

  it('候補の取得に失敗している間は担当にできないと断定せず、再試行できる', async () => {
    api.members.mockRejectedValueOnce(new Error('x'))
    const w = await openEdit([2])
    expect(q(w, 'duty-members-error').exists()).toBe(true)
    expect(w.text()).not.toContain('担当にできないメンバー')
    await click(w, 'duty-members-retry')
    expect(selected(w)).toEqual(['井上'])
    expect(q(w, 'duty-members-error').exists()).toBe(false)
  })

  it('取得中と0人の表示', async () => {
    const d = deferred<unknown>()
    api.members.mockReturnValueOnce(d.promise)
    const w = await openCreate()
    expect(q(w, 'duty-members-loading').exists()).toBe(true)
    d.resolve({ data: [member(4, '応援', 'SUPPORTER')] })
    await flushPromises()
    expect(q(w, 'duty-members-loading').exists()).toBe(false)
    expect(q(w, 'duty-members-empty').exists()).toBe(true)
  })

  it('古い応答で上書きしない', async () => {
    const old = deferred<unknown>()
    api.members.mockReturnValueOnce(old.promise)
    const w = await openCreate()
    await w.find('[data-icon="pi pi-plus"]').trigger('click')
    await flushPromises()
    old.resolve({ data: [member(8, '古い')] })
    await flushPromises()
    expect(w.findAll('[data-testid^="duty-add-"]').map(e => e.text())).toEqual(['青木', '井上', '上田'])
  })

  it('月替わりは選べない', async () => {
    const w = await openCreate()
    const options = JSON.parse(w.find('[data-options]').attributes('data-options')!) as { value: string }[]
    expect(options.map(o => o.value)).toEqual(['DAILY', 'WEEKLY'])
  })
})

describe('コイントスのチャット共有', () => {
  async function tossAndOpen() {
    const w = await render(CoinToss)
    // Date まで偽装すると、Vue が後から付けたリスナーより古い時刻のクリックを無視するため setTimeout だけ
    vi.useFakeTimers({ toFake: ['setTimeout'] })
    try {
      await w.find('[data-label="トス！"]').trigger('click')
      await vi.advanceTimersByTimeAsync(1100)
    }
    finally {
      vi.useRealTimers()
    }
    await click(w, 'coin-share-open')
    return w
  }
  const choices = (w: Wrapper) => all(w, 'coin-share-channel').map(e => e.text())

  it('このチームの参加中・未アーカイブのチームチャンネルだけを候補にする', async () => {
    api.channels.mockResolvedValue({ data: [
      channel(1), channel(2, { type: 'TEAM_PRIVATE' }), channel(3, { teamId: 8 }), channel(4, { type: 'DM' }),
      channel(5, { type: 'ORG_PUBLIC' }), channel(6, { archived: true }), channel(7, { inquiry: true }),
    ] })
    const w = await tossAndOpen()
    expect(api.channels).toHaveBeenCalledWith({ teamId: 7 })
    expect(choices(w)).toEqual(['ch1', 'ch2'])
    expect(disabled(w, 'coin-share-submit')).toBe(true)
    await w.find('input[type="radio"][value="2"]').setValue(true)
    await click(w, 'coin-share-submit')
    expect(api.share).toHaveBeenCalledWith('s', 11, 2)
  })

  it('1件なら選択済み。成功したら共有済みとリンクを出し、再共有できない', async () => {
    const w = await tossAndOpen()
    // 読み込み済みの履歴の行も、取り直さずに共有済みへ変わる
    await w.find('[data-icon="pi pi-history"]').trigger('click')
    await flushPromises()
    expect(q(w, 'coin-history-shared').exists()).toBe(false)
    await click(w, 'coin-share-submit')
    expect(api.share).toHaveBeenCalledWith('s', 11, 30)
    expect(notify.showSuccess).toHaveBeenCalledTimes(1)
    expect(q(w, 'coin-share-submit').exists()).toBe(false)
    expect(q(w, 'coin-share-open').exists()).toBe(false)
    expect(q(w, 'coin-shared').text()).toBe('共有済み')
    expect(w.find('a').attributes('href')).toBe('/teams/s/chat?channel=30')
    expect(q(w, 'coin-history-shared').exists()).toBe(true)
    expect(api.coinHistory).toHaveBeenCalledTimes(1)
  })

  it('0件なら説明とチャットへのリンク', async () => {
    api.channels.mockResolvedValue({ data: [] })
    const w = await tossAndOpen()
    expect(q(w, 'coin-share-empty').exists()).toBe(true)
    expect(w.find('a').attributes('href')).toBe('/teams/s/chat')
    expect(disabled(w, 'coin-share-submit')).toBe(true)
  })

  it('チームの数値 ID が無ければ、読み込み中で止まらず再試行できる失敗表示にする', async () => {
    api.team.mockResolvedValue({ data: {} })
    const w = await tossAndOpen()
    expect(q(w, 'coin-share-loading').exists()).toBe(false)
    expect(q(w, 'coin-share-error').exists()).toBe(true)
    expect(q(w, 'coin-share-retry').exists()).toBe(true)
    expect(disabled(w, 'coin-share-submit')).toBe(true)
    expect(api.channels).not.toHaveBeenCalled()
  })

  it('候補の取得失敗は再試行できる', async () => {
    api.channels.mockRejectedValueOnce(new Error('x'))
    const w = await tossAndOpen()
    expect(q(w, 'coin-share-error').exists()).toBe(true)
    await click(w, 'coin-share-retry')
    expect(choices(w)).toEqual(['ch30'])
  })

  it('送信中は二重に送らない', async () => {
    const d = deferred<unknown>()
    api.share.mockReturnValue(d.promise)
    const w = await tossAndOpen()
    await click(w, 'coin-share-submit')
    await click(w, 'coin-share-submit')
    expect(api.share).toHaveBeenCalledTimes(1)
    d.resolve({})
    await flushPromises()
  })

  it('409（共有済み）は共有済み表示にして知らせる', async () => {
    api.share.mockRejectedValue(apiError(409, 'FAMILY_009'))
    const w = await tossAndOpen()
    await click(w, 'coin-share-submit')
    expect(q(w, 'coin-shared').exists()).toBe(true)
    expect(q(w, 'coin-share-open').exists()).toBe(false)
    expect(notify.showWarn).toHaveBeenCalledTimes(1)
    expect(w.find('a').exists()).toBe(false)
  })

  it('404 FAMILY_034 は候補を取り直して知らせる', async () => {
    api.share.mockRejectedValue(apiError(404, 'FAMILY_034'))
    const w = await tossAndOpen()
    api.channels.mockResolvedValue({ data: [channel(31)] })
    await click(w, 'coin-share-submit')
    expect(notify.showWarn).toHaveBeenCalledTimes(1)
    expect(api.channels).toHaveBeenCalledTimes(2)
    expect(choices(w)).toEqual(['ch31'])
    expect(q(w, 'coin-shared').exists()).toBe(false)
  })

  it('1回目が失敗しても、2回目が成功すれば共有済みになる', async () => {
    api.share.mockRejectedValueOnce(new Error('x'))
    const w = await tossAndOpen()
    await click(w, 'coin-share-submit')
    expect(q(w, 'coin-shared').exists()).toBe(false)
    expect(disabled(w, 'coin-share-submit')).toBe(false)
    await click(w, 'coin-share-submit')
    expect(api.share).toHaveBeenCalledTimes(2)
    expect(notify.showSuccess).toHaveBeenCalledTimes(1)
    expect(q(w, 'coin-shared').exists()).toBe(true)
    expect(q(w, 'coin-share-open').exists()).toBe(false)
    expect(w.find('a').attributes('href')).toBe('/teams/s/chat?channel=30')
  })

  it('その他の失敗は従来の失敗通知', async () => {
    api.share.mockRejectedValue(new Error('x'))
    const w = await tossAndOpen()
    await click(w, 'coin-share-submit')
    expect(notify.showError).toHaveBeenCalledWith('共有に失敗しました')
    expect(q(w, 'coin-shared').exists()).toBe(false)
  })
})

describe('近日の記念日の残り日数', () => {
  afterEach(() => vi.useRealTimers())
  async function badge(now: string, date: string, repeatAnnually = true) {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date(now))
    api.upcoming.mockResolvedValue({ data: [{ id: 1, name: 'N', date, repeatAnnually, notifyDaysBefore: null }] })
    return (await render(Anniversaries)).find('[data-tag]').text()
  }

  it('年をまたぐ', async () => {
    expect(await badge('2026-12-23T12:00:00+09:00', '2020-01-03')).toBe('あと11日')
  })
  it('当日は「今日」', async () => {
    expect(await badge('2026-12-23T12:00:00+09:00', '2020-12-23')).toBe('今日')
  })
  it('利用者のタイムゾーンで日付を決める', async () => {
    zone.value = 'America/Los_Angeles'
    // 日本では 1/1、ロサンゼルスではまだ 12/31
    expect(await badge('2027-01-01T09:00:00+09:00', '2020-01-01')).toBe('あと1日')
  })
  it('繰り返さない記念日はその日付まで', async () => {
    expect(await badge('2026-12-23T12:00:00+09:00', '2027-01-03', false)).toBe('あと11日')
  })
})
