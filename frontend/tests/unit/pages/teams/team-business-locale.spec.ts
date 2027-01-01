// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { computed, defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import Tickets from '~/pages/teams/[slug]/tickets.vue'
import ServiceRecords from '~/pages/teams/[slug]/service-records.vue'
import Gamification from '~/pages/teams/[slug]/gamification.vue'
import Equipment from '~/pages/teams/[slug]/equipment.vue'
import Performance from '~/pages/teams/[slug]/performance.vue'
import Skills from '~/pages/teams/[slug]/skills.vue'
import EquipmentList from '~/components/equipment/EquipmentList.vue'
import EquipmentTrendingHeader from '~/components/equipment/EquipmentTrendingHeader.vue'
import SkillCategoryManager from '~/components/skill/SkillCategoryManager.vue'
import SkillForm from '~/components/skill/SkillForm.vue'
import SkillList from '~/components/skill/SkillList.vue'
import SkillMatrix from '~/components/skill/SkillMatrix.vue'
import { metricWire, pointSummaryWire, serviceRecordSettingsWire, serviceRecordWire, teamStatsWire } from './teamBusinessWire'

/**
 * CMP-260905-2214: 回数券・サービス履歴・ポイント・備品・パフォーマンス・スキルの画面と部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込み・コードの訳・言語切替を見る。
 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), showError: vi.fn() }))
const confirmAction = vi.hoisted(() => vi.fn())
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

// v-tooltip は PrimeVue の Nuxt モジュールが各部品へ直接取り込むため、モジュールごと差し替えて値を属性で見る
vi.mock('primevue/tooltip', () => ({ default: (el: HTMLElement, b: { value: string }) => el.setAttribute('data-tooltip', b.value) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false, markDenied: vi.fn() }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref('ADMIN'), isAdmin: computed(() => true), isAdminOrDeputy: computed(() => true), isMember: computed(() => true), canManageScope: computed(() => true), can: () => true,
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useTicketApi', () => () => pick(['getProducts', 'getBooks', 'createProduct']))
mockNuxtImport('useServiceRecordApi', () => () => pick(['getRecords', 'createRecord', 'getSettings', 'updateSettings']))
vi.mock('~/composables/team/useTeamMembers', () => ({ useTeamMembers: () => pick(['getAllMembers']) }))
mockNuxtImport('useGamificationApi', () => () => pick(['getMyPoints', 'getMyBadges', 'getRankings']))
mockNuxtImport('useEquipmentApi', () => () => pick(['getEquipmentList', 'createEquipment']))
mockNuxtImport('usePerformanceApi', () => () => pick(['getTeamStats']))
mockNuxtImport('useSkillApi', () => () => pick([
  'getSkillCategories', 'createSkillCategory', 'updateSkillCategory', 'deleteSkillCategory', 'searchSkills', 'getMySkills', 'getSkill',
  'deleteSkill', 'verifySkill', 'getCertificateUrl', 'getSkillMatrix', 'registerSkill', 'updateSkill', 'getSkillUploadUrl',
]))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'payment'), ...read(l, 'equipment'), ...read(l, 'team_business') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, key: string, values: Record<string, string | number> = {}): string {
  const path = key.startsWith('button.') ? key : `teamBusiness.${key}`
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue'],
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'icon'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'data-options': Array.isArray(attrs.options) ? JSON.stringify((attrs.options as { label: string }[]).map(o => o.label)) : undefined,
    'onClick': attrs.onClick,
  }, [slots.header?.(), slots.content?.(), slots.default?.(), slots.footer?.()]),
})
const NAMES = ['PageHeader', 'SectionCard', 'Button', 'Select', 'SelectButton', 'Dialog', 'InputText', 'InputNumber', 'Textarea', 'Checkbox', 'ToggleSwitch', 'Avatar', 'Card', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'PageLoading', 'LoadingBounce', 'DashboardEmptyState', 'DashboardErrorState', 'ScopeNotFound', 'EquipmentTrending']
const CHILDREN = ['EquipmentList', 'SkillList', 'SkillMatrix', 'SkillCategoryManager', 'SkillForm']

async function render(component: Parameters<typeof mount>[0], locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, {
    props,
    global: { plugins: [i18n], stubs: Object.fromEntries([...NAMES, ...CHILDREN].map(n => [n, passthrough(n)])) },
  })
  await flushPromises()
  // 未解決のキーが残らず、日本語以外では仮名が出ないこと
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:teamBusiness|button|skill|equipment|payment)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

const attr = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const options = (w: Wrapper) => w.findAll('[data-options]').map(e => JSON.parse(e.attributes('data-options')!) as string[])
/** ラベルと、その入力欄の入力例の組（画面の並び順）。隣の欄との取り違えを検出する。 */
const fields = (w: Wrapper) => w.findAll('label').map(l => [l.text().replace(/\s*\*$/, ''), l.element.parentElement?.querySelector('[data-placeholder]')?.getAttribute('data-placeholder') ?? null])
const click = async (w: Wrapper, selector: string) => {
  await w.findAll(selector).at(-1)!.trigger('click')
  await flushPromises()
}
const lastError = () => notify.error.mock.lastCall?.[0]
const lastSuccess = () => notify.success.mock.lastCall?.[0]

const item = (over: Record<string, unknown>) => ({ id: 1, name: 'N', category: 'C', availableQuantity: 2, quantity: 5, assignedTo: null, imageUrl: null, ...over })
const skill = (over: Record<string, unknown>) => ({
  memberSkillId: 1, userId: 1, categoryId: 7, skillName: 'S', issuer: 'I', acquiredOn: 'd1', expiresAt: 'd2', status: 'ACTIVE', hasCertificate: true, verifiedAt: 'd3', ...over,
})
const category = { id: 7, name: 'Cat', description: '', icon: null, sortOrder: 3, isActive: false }

beforeEach(() => {
  vi.resetAllMocks()
  api.getProducts!.mockResolvedValue({ data: [{ id: 1, meta: { name: 'P', description: '', totalTickets: 10 }, pricing: { price: 1000, validityDays: 90 } }] })
  api.getBooks!.mockResolvedValue({ data: ['PENDING', 'ACTIVE', 'EXPIRED', 'EXHAUSTED', 'CANCELLED', 'NEW_CODE'].map((status, id) => ({ id, userName: 'U', productName: 'P', status: { status }, quantity: { remainingTickets: 3, totalTickets: 8 } })) })
  api.getRecords!.mockResolvedValue({ data: ['CONFIRMED', 'DRAFT'].map((status, id) => ({ ...serviceRecordWire, id, title: 'R', memberName: id === 0 ? 'U' : null, serviceDate: 'd', status })) })
  api.getSettings!.mockResolvedValue({ data: serviceRecordSettingsWire })
  api.getAllMembers!.mockResolvedValue({ data: [{ userId: 9, displayName: 'U', avatarUrl: null, roleName: 'MEMBER', joinedAt: 'd' }] })
  api.getMyPoints!.mockResolvedValue({ ...pointSummaryWire, totalPoints: 11, monthlyPoints: 7, badgeCount: 3 })
  api.getMyBadges!.mockResolvedValue([])
  api.getRankings!.mockResolvedValue([])
  api.getEquipmentList!.mockResolvedValue({ data: ['AVAILABLE', 'ALL_ASSIGNED', 'ASSIGNED', 'MAINTENANCE', 'RETIRED', 'NEW_CODE'].map((status, id) => item({ id, status })) })
  api.getTeamStats!.mockResolvedValue({ data: { ...teamStatsWire, metrics: [{ ...metricWire, name: 'M' }, { ...metricWire, metricId: 2, name: 'M', unit: null, teamBest: null, recordCount: 0 }] } })
  api.getSkillCategories!.mockResolvedValue({ data: [category] })
  api.searchSkills!.mockResolvedValue({ data: [skill({}), skill({ memberSkillId: 2, status: 'EXPIRED' }), skill({ memberSkillId: 3, status: 'PENDING_REVIEW' }), skill({ memberSkillId: 4, status: 'NEW_CODE' })] })
  api.getSkillMatrix!.mockResolvedValue({ data: { categories: [{ id: 1, name: 'A' }, { id: 2, name: 'B' }, { id: 3, name: 'C' }], rows: [{ userId: 1, displayName: 'U', cells: { 1: { status: 'ACTIVE' }, 2: { status: 'EXPIRED' } } }] } })
})

describe.each(locales)('回数券・サービス履歴・ポイント・備品・パフォーマンス・スキル（%s）', (locale) => {
  const tx = (key: string, values?: Record<string, string | number>) => text(locale, key, values)
  const pairs = (g: string, ...keys: (string | [string, string])[]) => keys.map(k => (Array.isArray(k) ? k : [k, null])).map(k => k.map(x => (x === null ? null : tx(x.includes('.') ? x : `${g}.${x}`))))

  it('回数券', async () => {
    const { wrapper } = await render(Tickets, locale)
    expect(attr(wrapper, 'title')).toEqual([tx('ticket.title'), 'P'])
    expect(options(wrapper)[0]).toEqual([tx('ticket.tab_products'), tx('ticket.tab_books')])
    expect(wrapper.text()).toContain(tx('ticket.per_tickets', { count: 10 }))
    expect(wrapper.text()).toContain(tx('ticket.valid_days', { count: 90 }))
    expect(attr(wrapper, 'header')).toEqual([tx('ticket.form.title')])
    expect(fields(wrapper)).toEqual(pairs('ticket.form', ['name', 'name_placeholder'], 'common.description', 'total', 'validity_days', 'price', 'tax_rate', 'online_purchase'))
    expect(attr(wrapper, 'label')).toEqual([tx('ticket.add'), tx('button.cancel'), tx('common.add')])
    wrapper.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'books')
    await flushPromises()
    expect(wrapper.findAll('span.rounded').map(e => e.text())).toEqual([...['PENDING', 'ACTIVE', 'EXPIRED', 'EXHAUSTED', 'CANCELLED'].map(s => tx(`ticket.status.${s}`)), 'NEW_CODE'])
    expect(wrapper.text()).toContain(tx('ticket.remaining', { remaining: 3, total: 8 }))
  })

  it('サービス履歴', async () => {
    const { wrapper } = await render(ServiceRecords, locale)
    const share = (key: string) => tx(`service_record.share.${key}`)
    expect(attr(wrapper, 'title')).toEqual([tx('service_record.title'), share('title')])
    expect(wrapper.findAll('p').map(e => e.text())).toEqual([share('description'), share('confirm_message')])
    expect(attr(wrapper, 'label')).toEqual([tx('service_record.add'), tx('button.cancel'), share('confirm_accept'), 'U', '?', tx('button.cancel'), tx('common.register')])
    expect(wrapper.text()).toContain(tx('service_record.member_unknown'))
    await click(wrapper, '[data-icon="pi pi-plus"]')
    expect(attr(wrapper, 'header')).toEqual([share('confirm_title'), tx('service_record.form.title')])
    expect(wrapper.findAll('span.rounded').map(e => e.text())).toEqual([tx('service_record.confirmed'), tx('service_record.draft')])
    expect(fields(wrapper)).toEqual(pairs('service_record.form', 'service_record.share.toggle', ['member', 'member_placeholder'], ['name', 'name_placeholder'], 'date', 'status', 'memo'))
    expect(options(wrapper).at(-1)).toEqual([tx('service_record.draft'), tx('service_record.confirmed')])
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(wrapper.findAll('[role="alert"]').map(e => e.text())).toEqual([tx('service_record.form.member_required'), tx('service_record.form.name_required')])
    const submit = async () => {
      wrapper.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 9)
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      await click(wrapper, '[data-icon="pi pi-check"]')
    }
    await submit()
    expect(lastSuccess()).toBe(tx('service_record.created'))
    api.createRecord!.mockRejectedValue(new Error('x'))
    await submit()
    expect(lastError()).toBe(tx('service_record.create_failed'))
    api.createRecord!.mockRejectedValue({ statusCode: 422, data: { error: { code: 'SERVICE_RECORD_024' } } })
    await submit()
    expect(wrapper.findAll('[role="alert"]').map(e => e.text())).toEqual([tx('service_record.form.member_ineligible')])
    api.getRecords!.mockResolvedValue({ data: [] })
    expect(attr((await render(ServiceRecords, locale)).wrapper, 'message')).toEqual([tx('service_record.empty')])
    api.getRecords!.mockRejectedValue(new Error('x'))
    expect(attr((await render(ServiceRecords, locale)).wrapper, 'message')).toEqual([])
    expect(lastError()).toBe(tx('service_record.load_failed'))
    api.getAllMembers!.mockRejectedValue(new Error('x'))
    await click(wrapper, '[data-icon="pi pi-plus"]')
    expect(attr(wrapper, 'title')).toContain(tx('service_record.form.members_load_failed'))

    const flip = async (enabled: boolean) => {
      wrapper.findComponent({ name: 'ToggleSwitch' }).vm.$emit('update:modelValue', enabled)
      await flushPromises()
      if (enabled) await click(wrapper, `[data-label="${share('confirm_accept')}"]`)
    }
    for (const [enabled, message] of [[true, 'enabled'], [false, 'disabled']] as const) {
      api.updateSettings!.mockResolvedValue({ data: { ...serviceRecordSettingsWire, isDashboardEnabled: enabled } })
      await flip(enabled)
      expect(lastSuccess()).toBe(share(message))
    }
    for (const [error, message] of [[{ statusCode: 403 }, 'update_failed'], [new Error('x'), 'update_unconfirmed']] as const) {
      api.updateSettings!.mockRejectedValue(error)
      await flip(true)
      expect(lastError()).toBe(share(message))
    }
    api.getSettings!.mockRejectedValue(new Error('x'))
    expect(attr((await render(ServiceRecords, locale)).wrapper, 'title')).toContain(share('load_failed'))
  })

  it('ポイント・バッジ', async () => {
    const { wrapper } = await render(Gamification, locale)
    expect(attr(wrapper, 'title')).toEqual([tx('gamification.title')])
    expect(wrapper.findAll('p.text-3xl').map(p => [p.element.previousElementSibling?.textContent, p.text()])).toEqual([[tx('gamification.total_points'), '11'], [tx('gamification.monthly_points'), '7'], [tx('gamification.badge_count'), '3']])
    expect(wrapper.findAll('[data-stub="Tab"]').map(e => e.text())).toEqual([tx('gamification.tab_badges'), tx('gamification.tab_ranking')])
    expect(attr(wrapper, 'message')).toEqual([tx('gamification.badges_empty'), tx('gamification.ranking_empty')])
    expect(options(wrapper)).toEqual([['WEEKLY', 'MONTHLY', 'YEARLY'].map(p => tx(`gamification.period.${p}`))])
    api.getRankings!.mockRejectedValue(new Error('x'))
    wrapper.findComponent({ name: 'SelectButton' }).vm.$emit('update:modelValue', 'WEEKLY')
    await flushPromises()
    expect(lastError()).toBe(tx('gamification.ranking_load_failed'))
    await render(Gamification, locale)
    expect(lastError()).toBe(tx('gamification.load_failed'))
  })

  it('備品', async () => {
    const { wrapper } = await render(Equipment, locale)
    expect(attr(wrapper, 'header')).toEqual([tx('equipment.form.title')])
    expect(fields(wrapper)).toEqual(pairs('equipment.form', ['name', 'name_placeholder'], 'quantity', 'type', ['category', 'category_placeholder'], 'common.description'))
    expect(options(wrapper)).toEqual([[tx('equipment.type.REUSABLE'), tx('equipment.type.CONSUMABLE')]])
    expect(attr(wrapper, 'label')).toEqual([tx('button.cancel'), tx('common.register')])
    const submit = async () => {
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      await click(wrapper, '[data-icon="pi pi-check"]')
    }
    await submit()
    expect(lastSuccess()).toBe(tx('equipment.created'))
    api.createEquipment!.mockRejectedValue(new Error('x'))
    await submit()
    expect(lastError()).toBe(tx('equipment.create_failed'))

    const list = (await render(EquipmentList, locale, { scopeType: 'team', scopeId: 's', canManage: true })).wrapper
    expect(list.find('h2').text()).toBe(tx('equipment.title'))
    expect(attr(list, 'label')).toEqual([tx('equipment.add')])
    expect(list.findAll('span.rounded').map(e => e.text())).toEqual([...['AVAILABLE', 'ASSIGNED', 'ASSIGNED', 'MAINTENANCE', 'RETIRED'].map(s => tx(`equipment.status.${s}`)), 'NEW_CODE'])
    expect(list.text()).toContain(tx('equipment.remaining', { available: 2, total: 5 }))
    api.getEquipmentList!.mockRejectedValue(new Error('x'))
    expect((await render(EquipmentList, locale, { scopeType: 'team', scopeId: 's' })).wrapper.text()).toContain(tx('equipment.empty'))
    expect(notify.showError).toHaveBeenLastCalledWith(tx('equipment.list_load_failed'))

    for (const [hours, expected] of [[5, tx('equipment.updated_hours_ago', { count: 5 })], [50, tx('equipment.updated_days_ago', { count: 2 })]] as const) {
      const header = await render(EquipmentTrendingHeader, locale, { totalTeams: 1, optOut: false, calculatedAt: new Date(Date.now() - hours * 3600000 - 1000).toISOString() })
      expect(header.wrapper.text()).toContain(expected)
      expect(header.wrapper.find('h3').text()).toBe(String(((messages[locale].equipment as Tree).trending as Tree).title))
    }
    // 機能が無効・テンプレート未設定のときは日時が無いので、更新時刻の行を出さない
    expect((await render(EquipmentTrendingHeader, locale, { totalTeams: 0, optOut: false, calculatedAt: null })).wrapper.findAll('p')).toHaveLength(1)
  })

  it('パフォーマンス', async () => {
    const { wrapper } = await render(Performance, locale)
    expect(attr(wrapper, 'title')).toEqual([tx('performance.title'), 'M', 'M'])
    expect(wrapper.findAll('p.text-xs').map(p => p.text())).toEqual([
      tx('performance.team_average_unit', { unit: 'km' }), tx('performance.best'), tx('performance.records', { count: 4 }),
      tx('performance.team_average'), tx('performance.best'), tx('performance.records', { count: 0 }),
    ])
    api.getTeamStats!.mockRejectedValue(new Error('x'))
    const failed = (await render(Performance, locale)).wrapper
    expect(attr(failed, 'message')).toEqual([])
    expect(failed.find('[data-stub="DashboardErrorState"]').exists()).toBe(true)
    expect(notify.showError).toHaveBeenLastCalledWith(tx('performance.load_failed'))
  })

  it('スキル: 画面とマトリクス', async () => {
    const { wrapper } = await render(Skills, locale)
    expect(attr(wrapper, 'title')).toEqual([tx('skill.title')])
    expect(wrapper.findAll('[data-stub="Tab"]').map(e => e.text())).toEqual([tx('skill.list_title'), tx('skill.matrix_title'), tx('skill.category_title')])
    api.getSkillCategories!.mockRejectedValue(new Error('x'))
    await render(Skills, locale)
    expect(lastError()).toBe(tx('skill.load_failed'))

    const matrix = (await render(SkillMatrix, locale, { teamId: 's' })).wrapper
    expect(matrix.find('h2').text()).toBe(tx('skill.matrix_title'))
    expect(matrix.find('th').text()).toBe(tx('skill.matrix.member'))
    const states = ['ACTIVE', 'EXPIRED', 'NONE'].map(s => tx(`skill.status.${s}`))
    expect(attr(matrix, 'tooltip')).toEqual(states)
    expect(matrix.findAll('span.flex').map(e => e.text())).toEqual(states)
    api.getSkillMatrix!.mockRejectedValue(new Error('x'))
    expect((await render(SkillMatrix, locale, { teamId: 's' })).wrapper.text()).toContain(tx('skill.matrix.empty'))
    expect(lastError()).toBe(tx('skill.matrix.load_failed'))
  })

  it('スキル: 一覧', async () => {
    const { wrapper } = await render(SkillList, locale, { teamId: 's', canManage: true })
    expect(wrapper.find('h2').text()).toBe(tx('skill.list_title'))
    expect(attr(wrapper, 'label')).toEqual([tx('skill.list.register')])
    expect(attr(wrapper, 'placeholder')).toEqual([tx('skill.list.keyword'), tx('skill.category'), tx('skill.status_label')])
    const states = ['ACTIVE', 'EXPIRED', 'PENDING_REVIEW'].map(s => tx(`skill.status.${s}`))
    expect(options(wrapper)).toEqual([[tx('skill.list.all_categories')], [tx('skill.list.all'), ...states]])
    expect(wrapper.findAll('span.font-medium').map(e => e.text())).toEqual([...states, 'NEW_CODE'])
    for (const s of [tx('skill.list.acquired', { date: 'd1' }), tx('skill.list.expires', { date: 'd2' }), tx('skill.list.approved_on', { date: 'd3' })]) expect(wrapper.text()).toContain(s)

    const remove = async () => {
      await click(wrapper, '[data-icon="pi pi-trash"]')
      await confirmAction.mock.lastCall![0].onAccept()
    }
    await remove()
    expect(lastSuccess()).toBe(tx('skill.list.deleted'))
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(lastSuccess()).toBe(tx('skill.list.verified'))
    for (const n of ['deleteSkill', 'verifySkill', 'getCertificateUrl']) api[n]!.mockRejectedValue(new Error('x'))
    await remove()
    expect(lastError()).toBe(tx('skill.list.delete_failed'))
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(lastError()).toBe(tx('skill.list.verify_failed'))
    await click(wrapper, '[data-icon="pi pi-download"]')
    expect(lastError()).toBe(tx('skill.list.certificate_failed'))
    api.searchSkills!.mockRejectedValue(new Error('x'))
    expect((await render(SkillList, locale, { teamId: 's' })).wrapper.text()).toContain(tx('skill.list.empty'))
    expect(lastError()).toBe(tx('skill.list.load_failed'))
  })

  it('スキル: カテゴリ管理', async () => {
    const { wrapper } = await render(SkillCategoryManager, locale, { teamId: 's' })
    const g = 'skill.category_form'
    expect(wrapper.find('h2').text()).toBe(tx('skill.category_title'))
    expect(wrapper.find('span.rounded').text()).toBe(tx(`${g}.inactive`))
    expect(wrapper.text()).toContain(tx(`${g}.order_value`, { order: 3 }))
    expect(wrapper.text()).toContain(tx(`${g}.icon_hint`))
    const common = [['name', 'name_placeholder'], ['common.description', `${g}.description_placeholder`], ['icon', 'icon_placeholder'], 'order'] as (string | [string, string])[]
    expect(fields(wrapper)).toEqual(pairs(g, ...common))
    expect(attr(wrapper, 'header')).toEqual([tx(`${g}.add`)])
    expect(attr(wrapper, 'label')).toEqual([tx(`${g}.add`), tx('button.cancel'), tx('button.create')])
    const submit = async () => {
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      await click(wrapper, '[data-icon="pi pi-check"]')
    }
    await submit()
    expect(lastSuccess()).toBe(tx(`${g}.created`))
    await click(wrapper, '[data-icon="pi pi-pencil"]')
    expect(attr(wrapper, 'header')).toEqual([tx(`${g}.edit`)])
    expect(attr(wrapper, 'label')).toEqual([tx(`${g}.add`), tx('button.cancel'), tx('button.update')])
    expect(fields(wrapper)).toEqual(pairs(g, ...common, 'active'))
    await submit()
    expect(lastSuccess()).toBe(tx(`${g}.updated`))
    const remove = async () => {
      await click(wrapper, '[data-icon="pi pi-trash"]')
      await confirmAction.mock.lastCall![0].onAccept()
    }
    await remove()
    expect(lastSuccess()).toBe(tx(`${g}.deleted`))
    for (const n of ['updateSkillCategory', 'deleteSkillCategory']) api[n]!.mockRejectedValue(new Error('x'))
    await remove()
    expect(lastError()).toBe(tx(`${g}.delete_failed`))
    await submit()
    expect(lastError()).toBe(tx(`${g}.save_failed`))
    api.getSkillCategories!.mockRejectedValue(new Error('x'))
    expect((await render(SkillCategoryManager, locale, { teamId: 's' })).wrapper.text()).toContain(tx(`${g}.empty`))
    expect(lastError()).toBe(tx(`${g}.load_failed`))
  })

  it('スキル: 登録と編集のフォーム', async () => {
    const g = 'skill.form'
    const active = { ...category, isActive: true }
    const open = async (edit: boolean) => {
      const { wrapper } = await render(SkillForm, locale, { teamId: 's', categories: [active], visible: false, skill: edit ? { id: 1, skillCategoryId: 7, name: 'S', hasCertificate: true, version: 1 } : null })
      await wrapper.setProps({ visible: true } as never)
      return wrapper
    }
    const submit = async (w: Wrapper) => {
      w.findComponent({ name: 'Select' }).vm.$emit('update:modelValue', 7)
      w.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      await click(w, '[data-icon="pi pi-check"]')
    }
    const create = await open(false)
    expect(attr(create, 'header')).toEqual([tx(`${g}.create_title`)])
    expect(attr(create, 'label')).toEqual([tx('button.cancel'), tx('common.register')])
    expect(fields(create)).toEqual(pairs(g, ['skill.category', `${g}.category_placeholder`], ['name', 'name_placeholder'], ['issuer', 'issuer_placeholder'], ['number', 'number_placeholder'], 'acquired_on', 'expires_at', 'certificate'))
    await submit(create)
    expect(lastSuccess()).toBe(tx(`${g}.created`))
    const edit = await open(true)
    expect(attr(edit, 'header')).toEqual([tx(`${g}.edit_title`)])
    expect(attr(edit, 'label')).toEqual([tx('button.cancel'), tx('button.update')])
    expect(edit.text()).toContain(tx(`${g}.certificate_uploaded`))
    await submit(edit)
    expect(lastSuccess()).toBe(tx(`${g}.updated`))
    api.updateSkill!.mockRejectedValue(new Error('x'))
    const failing = await open(true)
    await submit(failing)
    expect(lastError()).toBe(tx(`${g}.save_failed`))
    api.getSkillUploadUrl!.mockRejectedValue(new Error('x'))
    const file = failing.find('input[type="file"]')
    Object.defineProperty(file.element, 'files', { value: [new File(['x'], 'a.pdf')] })
    await file.trigger('change')
    await submit(failing)
    expect(lastError()).toBe(tx(`${g}.upload_failed`))
  })
})

it('日本語の文言は直書きだったときのまま', () => {
  const expected = {
    'ticket.title': '回数券', 'ticket.valid_days': '有効{count}日', 'ticket.per_tickets': '{count}回', 'ticket.form.price': '価格（税抜）',
    'service_record.title': 'サービス履歴', 'service_record.form.date': '施術日', 'gamification.title': 'ポイント・バッジ',
    'equipment.title': '備品管理', 'equipment.status.RETIRED': '廃棄', 'performance.records': '{count}件のデータ',
    'skill.title': 'スキル・資格', 'skill.status.ACTIVE': '有効', 'skill.status.PENDING_REVIEW': '確認待ち', 'skill.status.NONE': '未登録',
    // 入れ替わっても描画の検査では気づけない、近い意味の組
    'ticket.tab_products': '商品', 'ticket.tab_books': '発行済み', 'ticket.form.total': '枚数', 'ticket.form.validity_days': '有効日数', 'ticket.form.tax_rate': '税率',
    'ticket.status.PENDING': '決済待ち', 'ticket.status.ACTIVE': '利用可能', 'ticket.status.EXPIRED': '期限切れ', 'ticket.status.EXHAUSTED': '使い切り', 'ticket.status.CANCELLED': 'キャンセル',
    'service_record.confirmed': '確定', 'service_record.draft': '下書き', 'gamification.total_points': '累計ポイント', 'gamification.monthly_points': '今月のポイント',
    'gamification.period.WEEKLY': '週間', 'gamification.period.MONTHLY': '月間', 'gamification.period.YEARLY': '年間',
    'equipment.status.AVAILABLE': '利用可能', 'equipment.status.ASSIGNED': '貸出中', 'equipment.status.MAINTENANCE': 'メンテナンス',
    'equipment.type.REUSABLE': '再利用可能', 'equipment.type.CONSUMABLE': '消耗品', 'equipment.updated_hours_ago': '{count}時間前更新', 'equipment.updated_days_ago': '{count}日前更新',
    'performance.team_average': 'チーム平均', 'performance.best': '最高記録', 'skill.status.EXPIRED': '期限切れ', 'skill.category_form.active': '有効', 'skill.category_form.inactive': '無効',
    'skill.list.acquired': '取得: {date}', 'skill.list.expires': '有効期限: {date}', 'skill.form.acquired_on': '取得日', 'skill.form.expires_at': '有効期限',
  }
  for (const [key, value] of Object.entries(expected)) expect(text('ja', key), key).toBe(value)
})

it('表示中に言語を変えると選択肢も変わる', async () => {
  const { wrapper, i18n } = await render(SkillList, 'ja', { teamId: 's' })
  i18n.global.locale.value = 'de'
  await flushPromises()
  expect(options(wrapper)[1]).toEqual(['list.all', 'status.ACTIVE', 'status.EXPIRED', 'status.PENDING_REVIEW'].map(k => text('de', `skill.${k}`)))
})
