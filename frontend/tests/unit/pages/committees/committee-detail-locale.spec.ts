// @vitest-environment nuxt
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { createI18n } from 'vue-i18n'
import CommitteeDetailPage from '~/pages/committees/[id]/index.vue'

/**
 * CMP-260905-2214: 委員会の詳細画面を本番の辞書（6言語）で描画し、
 * 離脱の確認文・メンバー数の見出し・招集ダイアログの入力欄名を検証する。
 */
const m = vi.hoisted(() => ({
  getCommittee: vi.fn(), listMembers: vi.fn(), leaveCommittee: vi.fn(), listInvitations: vi.fn(), navigateTo: vi.fn(),
}))
mockNuxtImport('useRoute', () => () => ({ params: { id: '1' }, query: {}, path: '/', fullPath: '/' }))
mockNuxtImport('useCommitteeApi', () => () => m)
mockNuxtImport('useCommitteeInvitationApi', () => () => m)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: { value: 'Asia/Tokyo' } }))
mockNuxtImport('navigateTo', () => m.navigateTo)

const EXPECTED = {
  ja: ['委員会を離脱しますか？', 'メンバー（2）', '招集対象（ユーザーID、カンマ区切り）', 'メンバー'],
  en: ['Leave the committee?', 'Members (2)', 'Invitees (user IDs, comma-separated)', 'Members'],
  zh: ['确定要离开委员会吗？', '成员（2）', '受邀者（用户ID，以逗号分隔）', '成员'],
  ko: ['위원회에서 탈퇴하시겠습니까?', '멤버 (2)', '초대 대상 (사용자 ID, 쉼표로 구분)', '멤버'],
  es: ['¿Abandonar el comité?', 'Miembros (2)', 'Invitados (ID de usuario, separados por comas)', 'Miembros'],
  de: ['Komitee verlassen?', 'Mitglieder (2)', 'Eingeladene (Benutzer-IDs, durch Kommas getrennt)', 'Mitglieder'],
} as const
type Locale = keyof typeof EXPECTED
const locales = Object.keys(EXPECTED) as Locale[]
const messages = Object.fromEntries(locales.map((l) => [l, Object.assign({}, ...['common', 'committee'].map((f) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${l}/${f}.json`), 'utf8').replace(/^\uFEFF/, ''))))]))

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, props: ['label', 'title', 'message'], emits: ['click'],
  setup: (props, { slots, emit }) => () => h('div', { 'data-stub': name, onClick: () => emit('click') },
    [props.label, props.title, props.message, slots.header?.(), slots.default?.(), slots.footer?.()]),
})
const NAMES = ['PageLoading', 'DashboardErrorState', 'PageHeader', 'SectionCard', 'Tag', 'Button', 'Avatar', 'NuxtLink', 'Dialog',
  'InputText', 'Textarea', 'Select', 'CommitteeDiscloseFields']

async function render(locale: Locale, myRole: string) {
  m.getCommittee.mockResolvedValue({ data: { id: 1, name: 'C', viewLevel: 'FULL', status: 'ACTIVE', description: null, purposeTag: null, startDate: null, endDate: null, myRole } })
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(CommitteeDetailPage, {
    global: { plugins: [i18n], stubs: Object.fromEntries(NAMES.map((n) => [n, passthrough(n)])) },
  })
  await flushPromises()
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:committee|button|common)\.[a-zA-Z_.]+/)
  if (locale !== 'ja') expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
  return wrapper
}

describe.each(locales)('委員会の詳細画面の文言（%s）', (locale) => {
  const [leave, count, invitees, members] = EXPECTED[locale]
  beforeEach(() => {
    Object.values(m).forEach((f) => f.mockReset())
    m.listInvitations.mockResolvedValue({ data: [] })
    m.listMembers.mockResolvedValue({ data: [
      { userId: 10, displayName: 'Alice', avatarUrl: null, role: 'CHAIR' },
      { userId: 11, displayName: 'Bob', avatarUrl: null, role: 'MEMBER' },
    ] })
  })

  it('離脱の前に、確認文を1文で出す。取り消したら離脱しない', async () => {
    const confirm = vi.fn(() => false)
    vi.stubGlobal('confirm', confirm)
    try {
      const wrapper = await render(locale, 'MEMBER')
      const button = wrapper.findAll('[data-stub="Button"]').find((b) => b.text() === (messages[locale] as never as { committee: { detail: { leave: string } } }).committee.detail.leave)
      await button!.trigger('click')
      expect(confirm.mock.calls).toEqual([[leave]])
      expect(m.leaveCommittee).not.toHaveBeenCalled()

      confirm.mockReturnValue(true)
      await button!.trigger('click')
      expect(m.leaveCommittee).toHaveBeenCalledTimes(1)
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('メンバー数と、招集ダイアログの入力欄名を出す', async () => {
    const wrapper = await render(locale, 'CHAIR')
    expect(wrapper.findAll('h3').map((x) => x.text())).toContain(count)
    expect(wrapper.findAll('label').map((x) => x.text())).toContain(invitees)
  })

  it('メンバーを取得できないときは、人数を出さない', async () => {
    m.listMembers.mockRejectedValue(new Error('x'))
    const wrapper = await render(locale, 'CHAIR')
    expect(wrapper.findAll('h3').map((x) => x.text())).toContain(members)
  })
})
