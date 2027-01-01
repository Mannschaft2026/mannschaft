// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { computed, defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import TeamSafety from '~/pages/teams/[slug]/safety.vue'
import OrgSafety from '~/pages/organizations/[slug]/safety.vue'
import TeamQueue from '~/pages/teams/[slug]/queue.vue'
import OrgQueue from '~/pages/organizations/[slug]/queue.vue'
import TeamMail from '~/pages/teams/[slug]/direct-mail.vue'
import OrgMail from '~/pages/organizations/[slug]/direct-mail.vue'
import QueueAdminPanel from '~/components/queue/QueueAdminPanel.vue'
import QueueStatusBoard from '~/components/queue/QueueStatusBoard.vue'
import QueueTicketForm from '~/components/queue/QueueTicketForm.vue'
import SafetyCheckTrigger from '~/components/safety/SafetyCheckTrigger.vue'
import SafetyCheckDetail from '~/components/safety/SafetyCheckDetail.vue'
import SafetyResponseForm from '~/components/safety/SafetyResponseForm.vue'

/**
 * CMP-260905-2214: 安否確認・順番待ち・ダイレクトメールの画面と部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込み・コードの訳・言語切替を見る。
 */
const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const role = ref('ADMIN')
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn(), captureQuiet: vi.fn() }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: computed(() => false), isAdminOrDeputy: computed(() => role.value === 'ADMIN'), roleName: role, roleResolved: ref(true), loadPermissions: async () => ({ ok: true }) }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (v: string) => v }))
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId: async () => 1, resolveScopeNumericIdAndName: async () => ({ id: 1, name: null }) }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: vi.fn() }))
mockNuxtImport('useSafetyCheckApi', () => () => pick(['listSafetyChecks', 'triggerSafetyCheck', 'getSafetyCheck', 'getSafetyCheckResults', 'getUnresponded', 'closeSafetyCheck', 'sendReminder', 'respondToSafetyCheck']))
mockNuxtImport('useQueueApi', () => () => pick(['getCounters', 'getCategories', 'getQueueStatus', 'callNextTicket', 'ticketAction', 'createCounterTicket']))
mockNuxtImport('useDirectMailApi', () => () => pick(['getMails']))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, Object.assign({}, ...['common', 'safety_check', 'queue', 'direct_mail'].map(n => read(l, n)))])) as Record<Locale, Tree>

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
const NAMES = ['PageHeader', 'Button', 'Tag', 'Avatar', 'Dialog', 'InputText', 'Textarea', 'Select', 'ToggleSwitch', 'Skeleton', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'SectionCard', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeNotFound', 'NotificationCreditQuotaPanel', 'SafetyCheckDetail', 'SafetyResponseForm', 'SafetyCheckTrigger', 'QueueStatusBoard', 'QueueAdminPanel', 'QueueTicketForm']

async function render(component: Parameters<typeof mount>[0], locale: Locale, props: Record<string, unknown> = {}, real: string[] = []) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, { props, global: { plugins: [i18n], stubs: Object.fromEntries(NAMES.filter(n => !real.includes(n)).map(n => [n, passthrough(n)])) } })
  await flushPromises()
  // 未解決のキーが残らず、日本語以外では仮名が出ないこと
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:safetyCheck|queue|directMail|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

const attr = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const tags = (w: Wrapper) => w.findAll('[data-stub="Tag"]').map(e => e.attributes('data-value'))
const squash = (s: string) => s.replace(/\s+/g, ' ').trim()
/** ラベルと、その入力欄の入力例の組（画面の並び順）。 */
const fields = (w: Wrapper) => w.findAll('label').map(l => [squash(l.text()), l.element.parentElement?.querySelector('[data-placeholder]')?.getAttribute('data-placeholder') ?? null])
const click = async (w: Wrapper, selector: string) => {
  await w.findAll(selector).at(-1)!.trigger('click')
  await flushPromises()
}
/** 利用者が読む文言（見出しと詳細に分かれた通知では詳細）。 */
const last = (kind: 'success' | 'error') => notify[kind].mock.lastCall?.at(-1)

// 応答は BE の実際の形（SafetyCheckResponse / SafetyCheckResultsResponse / UnrespondedUserResponse）
const check = (id: number, status: string, isDrill: boolean, over: Record<string, unknown> = {}) => ({ id, scopeType: 'TEAM', scopeId: 1, title: `C${id}`, status, isDrill, totalTargetCount: 12, respondedCount: 5, myResponse: null, createdAt: 'd', ...over })
const results = {
  safetyCheckId: 1, totalTargetCount: 9, respondedCount: 6, safeCount: 1, needSupportCount: 2, otherCount: 3, unrespondedCount: 2,
  responses: ['SAFE', 'NEED_SUPPORT', 'OTHER'].map((s, id) => ({ id, safetyCheckId: 1, userId: id, displayName: 'N', avatarUrl: null, status: s, respondedAt: 'd' })),
}
const unresponded = [7, 8].map(userId => ({ userId, displayName: 'M', avatarUrl: null }))
const MAIL = ['DRAFT', 'SCHEDULED', 'SENDING', 'SENT', 'FAILED', 'CANCELLED']

beforeEach(() => {
  vi.resetAllMocks()
  vi.stubGlobal('confirm', vi.fn(() => true))
  api.listSafetyChecks!.mockResolvedValue({ data: [check(1, 'ACTIVE', true), check(2, 'CLOSED', false)] })
  api.getSafetyCheck!.mockResolvedValue({ data: check(1, 'ACTIVE', true) })
  api.getSafetyCheckResults!.mockResolvedValue({ data: results })
  api.getUnresponded!.mockResolvedValue({ data: unresponded })
  api.triggerSafetyCheck!.mockResolvedValue({ data: check(1, 'ACTIVE', true) })
  role.value = 'ADMIN'
  api.getCounters!.mockResolvedValue({ data: [{ id: 1, name: 'K', categoryId: 1, isActive: true, currentTicket: 'A1' }, { id: 2, name: 'L', categoryId: 1, isActive: true, currentTicket: null }] })
  api.getCategories!.mockResolvedValue({ data: [{ id: 1, name: 'G', prefix: 'A' }] })
  api.callNextTicket!.mockResolvedValue({ data: { ticketNumber: 'A2' } })
  api.createCounterTicket!.mockResolvedValue({ data: { ticketNumber: 'A3', position: 1, estimatedWaitMinutes: 1 } })
  api.getMails!.mockResolvedValue({ data: [...MAIL, 'NEW_CODE'].map((status, id) => ({ id, title: 'T', subject: 'S', status, sentCount: 3, recipientCount: 8, openCount: 2 })) })
})
afterEach(() => vi.unstubAllGlobals())

describe.each(locales)('安否確認・順番待ち・ダイレクトメール（%s）', (locale) => {
  const sc = (key: string, values?: Record<string, string | number>) => text(locale, `safetyCheck.${key}`, values)
  const q = (key: string, values?: Record<string, string | number>) => text(locale, `queue.${key}`, values)
  const dm = (key: string, values?: Record<string, string | number>) => text(locale, `directMail.${key}`, values)
  const cancel = text(locale, 'button.cancel')

  it.each([['チーム', TeamSafety], ['組織', OrgSafety]] as const)('%sの安否確認', async (_, page) => {
    const { wrapper } = await render(page, locale)
    expect(attr(wrapper, 'title')).toEqual([sc('title')])
    expect(attr(wrapper, 'label')).toEqual([sc('start')])
    expect(tags(wrapper)).toEqual([sc('active'), sc('closed')])
    expect(wrapper.findAll('[data-testid="safety-check-title"]').map(p => squash(p.text()))).toEqual([`${sc('drill')} C1`, 'C2'])
    expect(wrapper.text().split(sc('list_rate', { rate: 42 }))).toHaveLength(3)
    expect(attr(wrapper, 'message')).toEqual([sc('select')])
    role.value = 'MEMBER'
    api.listSafetyChecks!.mockResolvedValue({ data: [check(1, 'ACTIVE', false, { respondedCount: null }), check(2, 'ACTIVE', false, { respondedCount: null, myResponse: { status: 'SAFE' } })] })
    expect(tags((await render(page, locale)).wrapper)).toEqual([sc('active'), sc('results.unresponded'), sc('active'), sc('responded')])
    role.value = 'ADMIN'
    api.listSafetyChecks!.mockResolvedValue({ data: [] })
    expect(attr((await render(page, locale)).wrapper, 'message')).toEqual([sc('empty'), sc('select')])
    api.listSafetyChecks!.mockRejectedValue(new Error('x'))
    await render(page, locale)
    expect(last('error')).toBe(sc('load_failed'))
  })

  it('安否確認の発動', async () => {
    const tr = (key: string) => sc(`trigger.${key}`)
    const { wrapper } = await render(SafetyCheckTrigger, locale, { visible: true, scopeType: 'TEAM', scopeId: 1 })
    expect(attr(wrapper, 'header')).toEqual([sc('start')])
    expect(wrapper.find('p').text()).toBe(tr('warning'))
    expect(fields(wrapper)).toEqual([[`${tr('name')} *`, tr('name_placeholder')], [tr('details'), tr('details_placeholder')], [tr('drill_mode'), null]])
    expect(attr(wrapper, 'label')).toEqual([cancel, tr('submit')])
    await click(wrapper, '[data-stub="Button"]')
    expect(wrapper.find('[role="alert"]').text()).toBe(tr('title_required'))
    const fill = async (drill: boolean) => {
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      wrapper.findComponent({ name: 'ToggleSwitch' }).vm.$emit('update:modelValue', drill)
      await flushPromises()
    }
    await fill(false)
    await click(wrapper, '[data-stub="Button"]')
    expect(last('success')).toBe(tr('started'))
    await fill(true)
    expect(attr(wrapper, 'label')).toEqual([cancel, tr('submit_drill')])
    await click(wrapper, '[data-stub="Button"]')
    expect(last('success')).toBe(tr('started_drill'))
    api.triggerSafetyCheck!.mockRejectedValue(new Error('x'))
    await fill(false)
    await click(wrapper, '[data-stub="Button"]')
    expect(last('error')).toBe(tr('failed'))
  })

  it('安否確認の結果', async () => {
    const r = (key: string, values?: Record<string, string | number>) => sc(`results.${key}`, values)
    const detailProps = { checkId: 1, scopeType: 'TEAM', scopeId: 1, canManage: true, reloadList: vi.fn(), listFailure: async () => null }
    const states = ['SAFE', 'NEED_SUPPORT', 'OTHER'].map(s => sc(`response.${s}`))
    const { wrapper } = await render(SafetyCheckDetail, locale, detailProps)
    expect(squash(wrapper.find('h2').text())).toBe(`${sc('drill')} C1`)
    expect(attr(wrapper, 'label').slice(0, 2)).toEqual([r('remind'), r('end')])
    // 数字と見出しの組で見て、隣の欄との取り違えを検出する
    expect(wrapper.findAll('.text-center').map(e => e.findAll('p').map(p => p.text()))).toEqual([['67%', r('rate')], ['1', states[0]], ['2', states[1]], ['3', states[2]], ['2', r('unresponded')]])
    expect(tags(wrapper)).toEqual([sc('active'), ...states])
    expect(wrapper.findAll('h3').map(e => e.text())).toEqual([r('responses'), r('unresponded_count', { count: 2 })])
    await click(wrapper, '[data-icon="pi pi-bell"]')
    expect(last('success')).toBe(r('reminded'))
    api.sendReminder!.mockRejectedValue(new Error('x'))
    await click(wrapper, '[data-icon="pi pi-bell"]')
    expect(last('error')).toBe(r('remind_failed'))
    api.closeSafetyCheck!.mockRejectedValueOnce(new Error('x'))
    await click(wrapper, '[data-icon="pi pi-times"]')
    expect(globalThis.confirm).toHaveBeenLastCalledWith(r('end_confirm'))
    expect(last('error')).toBe(r('end_failed'))
    api.getSafetyCheck!.mockResolvedValue({ data: check(1, 'CLOSED', true) })
    await click(wrapper, '[data-icon="pi pi-times"]')
    expect(last('success')).toBe(r('ended'))
    expect(tags(wrapper)[0]).toBe(sc('closed'))
    api.getSafetyCheckResults!.mockRejectedValue(new Error('x'))
    await render(SafetyCheckDetail, locale, detailProps)
    expect(last('error')).toBe(r('load_failed'))
    api.getSafetyCheckResults!.mockResolvedValue({ data: { ...results, responses: [] } })
    expect((await render(SafetyCheckDetail, locale, detailProps)).wrapper.text()).toContain(r('empty'))
    // 退会して氏名が消えた人
    const gone = { displayName: '', avatarUrl: null }
    api.getSafetyCheckResults!.mockResolvedValue({ data: { ...results, responses: [{ ...results.responses[0]!, ...gone }] } })
    api.getUnresponded!.mockResolvedValue({ data: [{ userId: 7, ...gone }] })
    const names = (await render(SafetyCheckDetail, locale, detailProps)).wrapper.text()
    expect(names.split(text(locale, 'confirmable.withdrawn_user'))).toHaveLength(3)
    // 理由の分かる失敗は、BE の日本語文言ではなく利用中の言語で出す
    api.getSafetyCheck!.mockResolvedValue({ data: check(1, 'ACTIVE', true) })
    const again = (await render(SafetyCheckDetail, locale, detailProps)).wrapper
    for (const [code, key] of [['SAFETY_001', 'not_found'], ['SAFETY_002', 'closed'], ['SAFETY_004', 'invalid_status'], ['SAFETY_010', 'access_denied'], ['SAFETY_011', 'remind_too_frequent']] as const) {
      api.sendReminder!.mockRejectedValue({ statusCode: 400, data: { error: { code, message: 'BE の日本語' } } })
      await click(again, '[data-icon="pi pi-bell"]')
      expect(last('error')).toBe(sc(`error.${key}`))
    }
    for (const [code, expected] of [['COMMON_001', text(locale, 'error.COMMON_001')], ['COMMON_002', text(locale, 'error.COMMON_002')], ['NEW_001', r('remind_failed')]] as const) {
      api.sendReminder!.mockRejectedValue({ statusCode: 400, data: { error: { code, message: 'BE の日本語' } } })
      await click(again, '[data-icon="pi pi-bell"]')
      expect(last('error')).toBe(expected)
    }
  })

  it('安否確認の回答', async () => {
    const re = (key: string) => sc(`respond.${key}`)
    const states = ['SAFE', 'NEED_SUPPORT', 'OTHER'].map(s => sc(`response.${s}`))
    const { wrapper } = await render(SafetyResponseForm, locale, { check: check(1, 'ACTIVE', false), submitting: false, disabled: false })
    expect(wrapper.find('h3').text()).toBe(re('title'))
    expect(wrapper.find('legend').text()).toBe(re('prompt'))
    expect(wrapper.findAll('label').map(l => l.text())).toEqual([...states, re('message')])
    expect(attr(wrapper, 'label')).toEqual([re('submit')])
    await wrapper.find('form').trigger('submit')
    expect(wrapper.find('[role="alert"]').text()).toBe(re('status_required'))
    const sender = (await render(SafetyCheckDetail, locale, { checkId: 1, scopeType: 'TEAM', scopeId: 1, canManage: false, reloadList: vi.fn(), listFailure: async () => null }, ['SafetyResponseForm'])).wrapper
    const send = async () => {
      await sender.find('input[value="SAFE"]').setValue()
      await sender.find('form').trigger('submit')
      await flushPromises()
    }
    await send()
    expect(last('success')).toBe(re('submitted'))
    api.respondToSafetyCheck!.mockRejectedValue(new Error('x'))
    await send()
    expect(last('error')).toBe(re('failed'))
    api.respondToSafetyCheck!.mockRejectedValue({ statusCode: 409, data: { error: { code: 'SAFETY_003', message: 'BE の日本語' } } })
    await send()
    expect(last('error')).toBe(sc('error.already_responded'))
    await wrapper.setProps({ check: check(1, 'CLOSED', false) } as never)
    expect(wrapper.find('p').text()).toBe(re('closed'))
    await wrapper.setProps({ check: check(1, 'CLOSED', false, { myResponse: { status: 'NEED_SUPPORT', message: null, respondedAt: 'd' } }) } as never)
    expect(tags(wrapper)).toEqual([states[1]])
  })

  it.each([['チーム', TeamQueue], ['組織', OrgQueue]] as const)('%sの順番待ち', async (_, page) => {
    const { wrapper } = await render(page, locale)
    expect(attr(wrapper, 'title')).toEqual([q('title')])
    expect(attr(wrapper, 'label')).toEqual([q('take_ticket')])
    expect(wrapper.findAll('[data-stub="Tab"]').map(e => e.text())).toEqual([q('tab_status'), q('counter_control')])
  })

  it('待ち状況', async () => {
    const counter = { id: 1, name: 'K', isActive: true, currentTicket: 'A1', waitingCount: 4, estimatedWaitMinutes: 12 }
    api.getQueueStatus!.mockResolvedValue({ data: { totalWaiting: 9, averageWaitMinutes: 15, counters: [counter, { ...counter, id: 2, isActive: false, currentTicket: null }] } })
    const { wrapper } = await render(QueueStatusBoard, locale, { teamId: 's' })
    expect(wrapper.findAll('p').map(p => p.text())).toEqual(['9', q('board.total_waiting'), q('board.minutes', { count: 15 }), q('board.average_wait'), q('board.now_serving'), 'A1'])
    expect(tags(wrapper)).toEqual([q('board.open'), q('board.stopped')])
    expect(wrapper.findAll('span').slice(0, 2).map(e => e.text())).toEqual([q('board.waiting', { count: 4 }), q('board.about_minutes', { count: 12 })])
    wrapper.unmount()
  })

  it('窓口操作', async () => {
    const { wrapper } = await render(QueueAdminPanel, locale, { teamId: 's' })
    expect(wrapper.find('h3').text()).toBe(q('counter_control'))
    expect(wrapper.findAll('p').map(p => p.text())).toEqual(['K', q('admin.serving', { ticket: 'A1' }), 'L', q('admin.idle')])
    expect(attr(wrapper, 'label')).toEqual([q('admin.call_next'), cancel, q('admin.call_next')])
    await click(wrapper, '[data-icon="pi pi-megaphone"]')
    expect(last('success')).toBe(q('admin.called', { ticket: 'A2' }))
    await click(wrapper, '[data-icon="pi pi-times"]')
    expect(last('success')).toBe(q('admin.cancelled', { ticket: 'A1' }))
    api.callNextTicket!.mockRejectedValue(new Error('x'))
    api.ticketAction!.mockRejectedValue(new Error('x'))
    await click(wrapper, '[data-icon="pi pi-megaphone"]')
    expect(last('error')).toBe(q('admin.call_failed'))
    await click(wrapper, '[data-icon="pi pi-times"]')
    expect(last('error')).toBe(q('admin.cancel_failed'))
    api.getCounters!.mockResolvedValue({ data: [] })
    expect(attr((await render(QueueAdminPanel, locale, { teamId: 's' })).wrapper, 'message')).toEqual([q('admin.empty')])
  })

  it('受付フォーム', async () => {
    const f = (key: string) => q(`form.${key}`)
    const { wrapper } = await render(QueueTicketForm, locale, { visible: false, teamId: 's' })
    await wrapper.setProps({ visible: true } as never)
    await flushPromises()
    const choose = async () => {
      wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 1)
      await flushPromises()
    }
    await choose()
    expect(attr(wrapper, 'header')).toEqual([f('title')])
    expect(fields(wrapper)).toEqual([[`${f('category')} *`, f('select')], [f('counter'), f('auto')], [f('phone'), '090-xxxx-xxxx']])
    expect(attr(wrapper, 'label')).toEqual([cancel, q('take_ticket')])
    await click(wrapper, '[data-icon="pi pi-ticket"]')
    expect(last('success')).toBe(q('form.issued', { ticket: 'A3' }))
    api.createCounterTicket!.mockRejectedValue(new Error('x'))
    await choose()
    await click(wrapper, '[data-icon="pi pi-ticket"]')
    expect(last('error')).toBe(f('failed'))
  })

  it.each([['チーム', TeamMail], ['組織', OrgMail]] as const)('%sのダイレクトメール', async (_, page) => {
    const { wrapper } = await render(page, locale)
    expect(attr(wrapper, 'title')).toEqual([dm('title')])
    expect(attr(wrapper, 'label')).toEqual([dm('create')])
    expect(wrapper.findAll('span').map(e => e.text())).toEqual([...MAIL.map(s => dm(`status.${s}`)), 'NEW_CODE'])
    expect(wrapper.findAll('.text-right')[0]!.findAll('p').map(p => p.text())).toEqual([dm('sent_count', { sent: 3, total: 8 }), dm('open_count', { count: 2 })])
    api.getMails!.mockRejectedValue(new Error('x'))
    const failed = (await render(page, locale)).wrapper
    expect(last('error')).toBe(dm('load_failed'))
    if (page === OrgMail) expect(attr(failed, 'message')).toEqual([dm('empty')])
  })
})

it('日本語の文言は直書きだったときのまま', () => {
  const expected = {
    'safetyCheck.title': '安否確認',
    'safetyCheck.load_failed': '安否確認の取得に失敗しました',
    'safetyCheck.start': '安否確認を発動',
    'safetyCheck.drill': '【訓練】',
    'safetyCheck.active': '受付中',
    'safetyCheck.closed': '終了',
    'safetyCheck.list_rate': '回答率: {rate}%',
    'safetyCheck.empty': '安否確認の履歴はありません',
    'safetyCheck.select': '安否確認を選択してください',
    'safetyCheck.trigger.started': '安否確認を発動しました',
    'safetyCheck.trigger.started_drill': '【訓練】安否確認を発動しました',
    'safetyCheck.trigger.failed': '安否確認の発動に失敗しました',
    'safetyCheck.trigger.warning': 'この操作は全メンバーに通知が送信されます',
    'safetyCheck.trigger.name': 'タイトル',
    'safetyCheck.trigger.name_placeholder': '例: 地震発生に伴う安否確認',
    'safetyCheck.trigger.details': '詳細説明',
    'safetyCheck.trigger.details_placeholder': '状況の説明（任意）',
    'safetyCheck.trigger.drill_mode': '訓練モード（【訓練】が付与されます）',
    'safetyCheck.trigger.submit': '発動する',
    'safetyCheck.trigger.submit_drill': '【訓練】発動する',
    'safetyCheck.results.load_failed': '結果の取得に失敗しました',
    'safetyCheck.results.ended': '安否確認を終了しました',
    'safetyCheck.results.end_failed': '終了に失敗しました',
    'safetyCheck.results.reminded': 'リマインダーを送信しました',
    'safetyCheck.results.remind_failed': '送信に失敗しました',
    'safetyCheck.results.remind': 'リマインダー送信',
    'safetyCheck.results.end': '終了する',
    'safetyCheck.results.rate': '回答率',
    'safetyCheck.results.unresponded': '未回答',
    'safetyCheck.results.responses': '回答一覧',
    'safetyCheck.results.unresponded_count': '未回答（{count}名）',
    'safetyCheck.response.SAFE': '無事',
    'safetyCheck.response.NEED_SUPPORT': '支援必要',
    'safetyCheck.response.OTHER': 'その他',
    'queue.title': '順番待ち',
    'queue.take_ticket': '受付する',
    'queue.tab_status': '待ち状況',
    'queue.counter_control': '窓口操作',
    'queue.admin.called': '{ticket} を呼び出しました',
    'queue.admin.call_failed': '呼び出しに失敗しました',
    'queue.admin.cancelled': '{ticket} をキャンセルしました',
    'queue.admin.cancel_failed': 'キャンセルに失敗しました',
    'queue.admin.serving': '対応中: {ticket}',
    'queue.admin.idle': '待機中',
    'queue.admin.call_next': '次を呼ぶ',
    'queue.admin.empty': '窓口はまだ設定されていません',
    'queue.board.total_waiting': '待ち人数',
    'queue.board.average_wait': '平均待ち時間',
    'queue.board.minutes': '{count}分',
    'queue.board.about_minutes': '約{count}分',
    'queue.board.waiting': '待ち: {count}人',
    'queue.board.open': '稼働中',
    'queue.board.stopped': '停止',
    'queue.board.now_serving': '現在対応中',
    'queue.form.title': '受付',
    'queue.form.issued': '受付番号: {ticket}',
    'queue.form.failed': '受付に失敗しました',
    'queue.form.category': 'カテゴリ',
    'queue.form.select': '選択',
    'queue.form.counter': '窓口（任意）',
    'queue.form.auto': '自動割当',
    'queue.form.phone': '電話番号（非会員用）',
    'directMail.title': 'ダイレクトメール',
    'directMail.create': 'メール作成',
    'directMail.load_failed': 'メール一覧の取得に失敗しました',
    'directMail.empty': 'メールがありません',
    'directMail.sent_count': '{sent}/{total}送信',
    'directMail.open_count': '開封{count}',
    'directMail.status.DRAFT': '下書き', 'directMail.status.SCHEDULED': '予約済み', 'directMail.status.SENDING': '送信中',
    'directMail.status.SENT': '送信済み', 'directMail.status.FAILED': '送信失敗', 'directMail.status.CANCELLED': 'キャンセル',
    'safetyCheck.results.end_confirm': '安否確認を終了しますか？',
  }
  for (const [key, value] of Object.entries(expected)) expect(text('ja', key), key).toBe(value)
})

// 緊急時に読む回答の状態は、訳の取り違え（無事と支援必要など）を辞書どうしの比較では検出できないので、6言語の値を直接固定する。
it.each([
  ['ja', '無事', '支援必要', 'その他'], ['en', 'Safe', 'Needs help', 'Other'], ['zh', '平安', '需要帮助', '其他'],
  ['ko', '무사', '지원 필요', '기타'], ['es', 'A salvo', 'Necesita ayuda', 'Otro'], ['de', 'In Sicherheit', 'Braucht Hilfe', 'Sonstiges'],
] as const)('安否の回答の訳（%s）', (locale, ...values) => {
  expect(['SAFE', 'NEED_SUPPORT', 'OTHER'].map(s => text(locale, `safetyCheck.response.${s}`))).toEqual(values)
})

it('表示中に言語を変えると、画面と状態の表示も変わる', async () => {
  const { wrapper, i18n } = await render(TeamMail, 'ja')
  i18n.global.locale.value = 'de'
  await flushPromises()
  expect(attr(wrapper, 'title')).toEqual([text('de', 'directMail.title')])
  expect(wrapper.findAll('span').map(e => e.text())).toEqual([...MAIL.map(s => text('de', `directMail.status.${s}`)), 'NEW_CODE'])
})
