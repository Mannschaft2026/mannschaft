// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { defineComponent, h, nextTick, ref, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import SupporterManagementPanel from '~/components/SupporterManagementPanel.vue'
import SupporterNameDisclosureWarningDialog from '~/components/admin/SupporterNameDisclosureWarningDialog.vue'
import OrgExtendedProfileDisplay from '~/components/organization/OrgExtendedProfileDisplay.vue'
import OrgInfoTab from '~/components/organization/OrgInfoTab.vue'
import OrgTeamGrid from '~/components/organization/OrgTeamGrid.vue'
import SnsFeedDisplay from '~/components/sns/SnsFeedDisplay.vue'
import SupporterApplicationList from '~/components/supporter/SupporterApplicationList.vue'
import SupporterListGrid from '~/components/supporter/SupporterListGrid.vue'
import TeamExtendedProfileDisplay from '~/components/team/TeamExtendedProfileDisplay.vue'
import OrganizationLayout from '~/layouts/organization.vue'
import TeamLayout from '~/layouts/team.vue'
import { formatEstablishedDate } from '~/utils/establishedDate'

/**
 * CMP-260905-2214: チームと組織の詳細画面の部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込みを見る。
 */
const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), showError: vi.fn() }))
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))
const SUPPORTER_API = vi.hoisted(() => ['getSupporterSettings', 'updateSupporterSettings', 'getSupporters', 'getSupporterApplications', 'approveSupporterApplication', 'rejectSupporterApplication', 'bulkApproveSupporterApplications', 'updateOrganization'])

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (d: string) => `<${d}>`, formatDateTime: (d: string) => `<${d}>` }))
mockNuxtImport('useExtendedScopeOpen', () => () => ref(false))
mockNuxtImport('useRoleAccess', () => () => ({ roleName: ref('ADMIN'), loadPermissions: vi.fn() }))
mockNuxtImport('provideSchoolTeamContext', () => () => ({ load: vi.fn(), error: ref(null), loading: ref(false), template: ref('CLUB'), teamId: ref(1) }))
mockNuxtImport('useTeamApi', () => () => pick(SUPPORTER_API))
mockNuxtImport('useOrganizationApi', () => () => pick(SUPPORTER_API))
mockNuxtImport('useSnsFeedApi', () => () => pick(['listFeeds', 'previewFeed']))
mockNuxtImport('useOrgExtendedProfileApi', () => () => pick(['getProfile', 'getOfficers', 'getCustomFields']))
mockNuxtImport('useTeamExtendedProfileApi', () => () => pick(['getProfile', 'getOfficers', 'getCustomFields']))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
const FILES = ['common', 'scope_detail', 'team_sidebar', 'facility_booking', 'public']
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, Object.assign({}, ...FILES.map(f => read(l, f)))])) as Record<Locale, Tree>

/** 辞書の原文を引き、単数・複数を選んで {名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}, count?: number): string {
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  const forms = found.split(' | ')
  const form = forms[count === 1 ? 0 : forms.length - 1]!.replaceAll('{\'@\'}', '@')
  return Object.entries(values).reduce((s, [name, value]) => s.replaceAll(`{${name}}`, String(value)), form)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false,
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'message', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'onClick': attrs.onClick,
  }, [slots.header?.(), slots.content?.(), slots.default?.(), slots.footer?.()]),
})
const NAMES = ['Button', 'Badge', 'Dialog', 'Select', 'Checkbox', 'ToggleSwitch', 'Skeleton', 'Avatar', 'Tag', 'Card', 'Drawer', 'PageLoading', 'LoadingBounce',
  'NuxtLayout', 'NuxtLink', 'DashboardEmptyState', 'DashboardErrorState', 'TeamSidebar', 'OrganizationSidebar', 'OrgSidebar', 'OrgBasicInfoEditDialog']

async function render(component: Component, locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, { props, global: { plugins: [i18n], stubs: {
    ...Object.fromEntries(NAMES.map(n => [n, passthrough(n)])), SupporterApplicationList, SupporterListGrid, OrgExtendedProfileDisplay: true,
  } } })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']
/** 未解決のキーが残らず、日本語以外では仮名（中国語以外は漢字も）が出ないこと。 */
function assertClean(wrapper: Wrapper, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:scope_detail|scope_settings|teamDetail|facilityBooking|joinRequest|organization|public|extended_profile|common|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
}
const squash = (s: string) => s.replace(/\s+/g, ' ').trim()
const texts = (w: Wrapper, selector: string) => w.findAll(selector).map(e => squash(e.text()))
const labels = (w: Wrapper) => w.findAll('[data-label]').map(e => e.attributes('data-label'))
const click = async (w: Wrapper, label: string) => {
  await w.find(`[data-stub="Button"][data-label="${label}"]`).trigger('click')
  await flushPromises()
}

const application = (id: number) => ({ id, userId: id, fullName: `U${id}`, avatarUrl: null, message: null, status: 'PENDING' as const, createdAt: '2026-01-01' })
const listProps = (n: number) => ({ applications: Array.from({ length: n }, (_, i) => application(i + 1)), selectedIds: [], processingIds: [], bulkApproving: false, loading: false })
const profile = (precision: string | null) => ({ data: { id: 1, homepage_url: null, established_date: '2020-04-01', established_date_precision: precision, philosophy: null, profile_visibility: null } })

beforeEach(() => {
  vi.clearAllMocks()
  api.getSupporterSettings!.mockResolvedValue({ data: { autoApprove: false } })
  api.getSupporters!.mockResolvedValue({ data: [{ userId: 1, fullName: 'S1', avatarUrl: null, followedAt: '2026-02-03' }] })
  api.getSupporterApplications!.mockResolvedValue({ data: [application(1), application(2)], meta: { totalPages: 1 } })
  api.getOfficers!.mockResolvedValue({ data: [] })
  api.getCustomFields!.mockResolvedValue({ data: [] })
})

describe.each(locales)('チームと組織の詳細画面の部品（%s）', (locale) => {
  const s = (key: string, values: Record<string, string | number> = {}, count?: number) => text(locale, `scope_detail.supporters.${key}`, values, count)

  it('サポーター管理: 設定・申請・一覧の見出しと、承認・却下の通知が表示言語で出る', async () => {
    const { wrapper } = await render(SupporterManagementPanel, locale, { scopeType: 'team', scopeId: 's' })
    expect(texts(wrapper, 'h3')).toEqual([s('approval_settings'), s('pending_title'), `${s('list_title')} ${s('list_count', { count: 1 }).trim()}`])
    expect(wrapper.text()).toContain(text(locale, 'facilityBooking.autoApprove'))
    expect(wrapper.text()).toContain(s('auto_approve_note'))
    expect(wrapper.text()).toContain(s('since', { date: '<2026-02-03>' }))
    await click(wrapper, text(locale, 'joinRequest.admin.approve'))
    await click(wrapper, text(locale, 'joinRequest.admin.reject'))
    expect(notify.success.mock.calls).toEqual([[s('approved')], [s('rejected')]])
  })

  it.each([1, 2])('サポーター管理: %i件の一括承認と、自動承認の切替の通知が表示言語で出る', async (count) => {
    api.getSupporterApplications!.mockResolvedValue({ data: listProps(count).applications, meta: { totalPages: 1 } })
    const { wrapper } = await render(SupporterManagementPanel, locale, { scopeType: 'organization', scopeId: 's' })
    wrapper.findComponent(SupporterApplicationList).vm.$emit('toggleSelectAll')
    await nextTick()
    await click(wrapper, s('bulk_approve'))
    const toggle = wrapper.findComponent({ name: 'ToggleSwitch' }).vm.$attrs['onUpdate:modelValue'] as (v: boolean) => Promise<void>
    await toggle(true)
    await toggle(false)
    expect(notify.success.mock.calls).toEqual([[s('bulk_approved', { count }, count)], [s('auto_approve_on')], [s('auto_approve_off')]])
  })

  it('申請の一覧: 件数・申請日・ボタンと、0件の案内', async () => {
    const { wrapper } = await render(SupporterApplicationList, locale, listProps(2))
    expect(wrapper.text()).toContain(s('select_all', { count: 2 }))
    expect(wrapper.text()).toContain(s('applied_on', { date: '<2026-01-01>' }))
    const [approve, reject] = [text(locale, 'joinRequest.admin.approve'), text(locale, 'joinRequest.admin.reject')]
    expect(labels(wrapper).filter(l => l && !/^U/.test(l))).toEqual([s('bulk_approve'), approve, reject, approve, reject])
    expect((await render(SupporterApplicationList, locale, listProps(0))).wrapper.text()).toContain(s('pending_empty'))
    expect((await render(SupporterListGrid, locale, { supporters: [], loading: false })).wrapper.text()).toContain(s('list_empty'))
  })

  it('組織の情報: 欄の名前と未設定の表示', async () => {
    const org = { id: 's', basicInfo: { name: 'N', nameKana: 'K', nickname1: 'A', nickname2: 'B' }, location: null, visibility: { visibility: 'PUBLIC' }, metadata: { memberCount: 1 }, description: 'D' }
    const { wrapper } = await render(OrgInfoTab, locale, { org, isAdmin: true, canManageScope: false, reloadDetail: vi.fn() })
    expect(texts(wrapper, 'label')).toEqual([
      ...['name', 'nameKana', 'nickname1', 'nickname2'].map(k => text(locale, `organization.basicInfoEdit.${k}`)),
      text(locale, 'teamDetail.location'), text(locale, 'scope_settings.visibility.label'), text(locale, 'teamDetail.memberCount'),
      text(locale, 'scope_settings.supporter.label'), text(locale, 'teamDetail.description'),
    ])
    expect(texts(wrapper, 'p')).toContain(text(locale, 'teamDetail.unset'))
  })

  it.each([1, 3])('組織のチーム一覧: 人数（%i人）', async (memberCount) => {
    const { wrapper } = await render(OrgTeamGrid, locale, { teams: [{ id: 1, slug: 't', name: 'T', nickname1: null, iconUrl: null, template: 'CLUB', memberCount }] })
    expect(texts(wrapper, '.text-gray-500')).toEqual([text(locale, 'scope_settings.memberCount', { count: memberCount }, memberCount)])
  })

  it.each([['組織', OrgExtendedProfileDisplay, 'orgId'], ['チーム', TeamExtendedProfileDisplay, 'teamId']] as const)('%sの設立日: 精度に応じた書式で出て、言語の切替に追従する', async (_, component, idProp) => {
    api.getProfile!.mockResolvedValue(profile('YEAR_MONTH'))
    const { wrapper, i18n } = await render(component, locale, { [idProp]: 's', isAdminOrDeputy: true })
    expect(texts(wrapper, 'p.mt-1')).toEqual([MONTH[locale]])
    const other = locale === 'en' ? 'de' : 'en'
    ;(i18n.global.locale as unknown as { value: string }).value = other
    await nextTick()
    expect(texts(wrapper, 'p.mt-1')).toEqual([MONTH[other]])
  })

  it.each([['組織', OrganizationLayout], ['チーム', TeamLayout]] as const)('%sのメニューの見出し', async (_, component) => {
    const { wrapper } = await render(component, locale)
    expect(texts(wrapper, '[data-stub="Drawer"] > span')).toEqual([text(locale, 'common.menu')])
  })

  it('SNSフィードと、投稿者識別モードの確認', async () => {
    const f = (key: string, values = {}) => text(locale, `scope_detail.sns_feed.${key}`, values)
    api.listFeeds!.mockResolvedValue({ data: [{ id: 1, isActive: true, provider: 'X', accountUsername: 'acc' }] })
    api.previewFeed!.mockResolvedValue({ data: { items: [
      { postId: 'a', imageUrl: 'http://localhost/a.png', caption: null, permalink: 'http://localhost/a', postedAt: '2026-01-02' },
      { postId: 'b', imageUrl: null, caption: null, permalink: null, postedAt: '2026-01-01' },
    ] } })
    const { wrapper } = await render(SnsFeedDisplay, locale, { scopeType: 'team', scopeId: 's' })
    expect(wrapper.find('h2').text()).toBe(f('title'))
    expect(labels(wrapper)).toEqual([f('refresh')])
    expect(wrapper.find('img').attributes('alt')).toBe(f('image_alt', { name: 'acc' }))
    for (const key of ['x_label', 'no_text', 'view_post']) expect(wrapper.text()).toContain(f(key))
    api.listFeeds!.mockResolvedValue({ data: [] })
    const empty = await render(SnsFeedDisplay, locale, { scopeType: 'team', scopeId: 's' })
    expect(empty.wrapper.find('[data-message]').attributes('data-message')).toBe(f('empty'))
    const dialog = await render(SupporterNameDisclosureWarningDialog, locale, { modelValue: true, currentMode: 'REAL_NAME', targetMode: 'DISPLAY_NAME' })
    expect(texts(dialog.wrapper, 'p')).toEqual([text(locale, 'scope_detail.disclosure.switch_to_display_name')])
  })
})

const MONTH: Record<Locale, string> = { ja: '2020年4月', en: 'April 2020', zh: '2020年4月', ko: '2020년 4월', es: 'abril de 2020', de: 'April 2020' }

describe('設立日の整形', () => {
  it('精度ごとに出し分け、精度が無ければ年月日、読めない値はそのまま返す', () => {
    expect(formatEstablishedDate('2020-04-01', 'YEAR', 'ja')).toBe('2020年')
    expect(formatEstablishedDate('2020-04-01', 'FULL', 'ja')).toBe('2020年4月1日')
    expect(formatEstablishedDate('2020-04-01', null, 'de')).toBe('1. April 2020')
    expect(formatEstablishedDate('2020', 'YEAR', 'ja')).toBe('2020')
    expect(formatEstablishedDate(null, 'YEAR', 'ja')).toBe('')
  })
})

it('日本語の文言が、画面に直書きされていたものから変わっていない（かぎ括弧を足した投稿者識別モードの確認を除く）', () => {
  expect(read('ja', 'scope_detail')).toEqual({ scope_detail: {
    supporters: {
      approval_settings: '承認設定',
      auto_approve_note: 'ONにするとサポーター申請を自動で承認します',
      auto_approve_on: '自動承認をONにしました',
      auto_approve_off: '自動承認をOFFにしました',
      pending_title: '承認待ちの申請',
      pending_empty: '承認待ちの申請はありません',
      bulk_approve: '一括承認',
      select_all: 'すべて選択（{count}件）',
      applied_on: '申請日: {date}',
      approved: '申請を承認しました',
      rejected: '申請を却下しました',
      bulk_approved: '{count}件の申請を一括承認しました',
      list_title: 'サポーター一覧',
      list_count: '（{count}人）',
      list_empty: 'まだサポーターがいません',
      since: '{date}から',
    },
    disclosure: {
      switch_to_display_name: '「表示名で表示」に切り替えます。',
    },
    sns_feed: {
      title: 'SNSフィード',
      refresh: '更新',
      empty: 'SNSフィードはまだ接続されていません',
      x_label: 'X（旧Twitter）',
      image_alt: '{\'@\'}{name}の投稿',
      no_text: '（テキストなし）',
      view_post: '投稿を見る',
    },
  } })
})
