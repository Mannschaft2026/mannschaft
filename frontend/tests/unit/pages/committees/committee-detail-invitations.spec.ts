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
 * 委員会の詳細画面「招集中」の一覧。
 *
 * 応答は GET /api/v1/committees/{id}/invitations が実際に返す JSON の項目名（invitationStatus・inviteeDisplayName）の
 * まま置く。FE の型に合わせて書くと、型と API のずれ（旧: status を読んでいて状態も取り下げボタンも出ない）を検出できない。
 */
const m = vi.hoisted(() => ({
  getCommittee: vi.fn(),
  listMembers: vi.fn(),
  listInvitations: vi.fn(),
  cancelInvitation: vi.fn(),
  handleApiError: vi.fn(),
}))
mockNuxtImport('useRoute', () => () => ({ params: { id: '1' }, query: {}, path: '/', fullPath: '/' }))
mockNuxtImport('useCommitteeApi', () => () => m)
mockNuxtImport('useCommitteeInvitationApi', () => () => m)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: m.handleApiError }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: { value: 'Asia/Tokyo' } }))

const STATUSES = ['PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'CANCELLED'] as const
type Status = (typeof STATUSES)[number]

/** 言語ごとの期待値: 状態の文言（STATUSES の順）と、名前を出せない宛先（ID: 30）の代わりの文言。 */
const EXPECTED = {
  ja: { statuses: ['承諾待ち', '参加済み', '辞退', '期限切れ', '取り下げ済み'], unavailable: '名前を表示できません（ID: 30）' },
  en: { statuses: ['Pending', 'Accepted', 'Declined', 'Expired', 'Canceled'], unavailable: 'Name unavailable (ID: 30)' },
  zh: { statuses: ['等待回复', '已加入', '已拒绝', '已过期', '已取消'], unavailable: '无法显示姓名（ID：30）' },
  ko: { statuses: ['응답 대기', '참여 완료', '거절됨', '만료됨', '취소됨'], unavailable: '이름을 표시할 수 없습니다 (ID: 30)' },
  es: { statuses: ['Pendiente', 'Aceptada', 'Rechazada', 'Caducada', 'Cancelada'], unavailable: 'Nombre no disponible (ID: 30)' },
  de: { statuses: ['Ausstehend', 'Angenommen', 'Abgelehnt', 'Abgelaufen', 'Storniert'], unavailable: 'Name nicht verfügbar (ID: 30)' },
} as const
type Locale = keyof typeof EXPECTED
const locales = Object.keys(EXPECTED) as Locale[]
const messages = Object.fromEntries(locales.map((l) => [l, Object.assign({}, ...['common', 'committee'].map((f) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${l}/${f}.json`), 'utf8').replace(/^\uFEFF/, ''))))]))

/** API の 1 行（BE CommitteeInvitationResponse の JSON）。 */
function apiRow(id: number, invitationStatus: Status, inviteeDisplayName: string | null, inviteeUserId = 20) {
  return {
    id,
    committeeId: 1,
    inviteeUserId,
    inviteeDisplayName,
    proposedRole: 'MEMBER',
    expiresAt: '2027-01-08T00:00:00',
    resolvedAt: null,
    resolution: null,
    invitationStatus,
    createdAt: '2027-01-01T00:00:00',
  }
}

const passthrough = (name: string) => defineComponent({
  name,
  inheritAttrs: false,
  props: ['label', 'title', 'value'],
  emits: ['click'],
  setup: (props, { slots, emit, attrs }) => () => h(
    'div',
    { 'data-stub': name, 'data-testid': attrs['data-testid'], onClick: () => emit('click') },
    [props.label, props.title, props.value, slots.header?.(), slots.default?.(), slots.footer?.()],
  ),
})
const NAMES = ['PageLoading', 'DashboardErrorState', 'PageHeader', 'SectionCard', 'Tag', 'Button', 'Avatar', 'NuxtLink', 'Dialog',
  'InputText', 'Textarea', 'Select', 'CommitteeDiscloseFields']

async function render(locale: Locale, myRole: string, rows: unknown[]) {
  m.getCommittee.mockResolvedValue({ data: {
    id: 1, name: 'C', viewLevel: 'FULL', status: 'ACTIVE', description: null, purposeTag: null, startDate: null, endDate: null, myRole,
  } })
  m.listInvitations.mockResolvedValue({ data: rows })
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(CommitteeDetailPage, {
    global: { plugins: [i18n], stubs: Object.fromEntries(NAMES.map((n) => [n, passthrough(n)])) },
  })
  await flushPromises()
  return wrapper
}
type Wrapper = Awaited<ReturnType<typeof render>>
const texts = (wrapper: Wrapper, part: string) =>
  wrapper.findAll(`[data-testid="committee-invitation-${part}"]`).map((x) => x.text())

beforeEach(() => {
  Object.values(m).forEach((f) => f.mockReset())
  m.listMembers.mockResolvedValue({ data: [] })
  m.cancelInvitation.mockResolvedValue(undefined)
})

describe.each(locales)('招集中の一覧の文言（%s）', (locale) => {
  it('招集された人の名前と、表示言語の状態を出す', async () => {
    const wrapper = await render(locale, 'CHAIR', STATUSES.map((s, i) => apiRow(100 + i, s, `Invitee ${i}`)))
    expect(texts(wrapper, 'name')).toEqual(STATUSES.map((_, i) => `Invitee ${i}`))
    expect(texts(wrapper, 'status')).toEqual(EXPECTED[locale].statuses)
  })

  it('名前が null の宛先は、ID を添えた代わりの文言を出す', async () => {
    const wrapper = await render(locale, 'CHAIR', [apiRow(100, 'PENDING', null, 30)])
    expect(texts(wrapper, 'name')).toEqual([EXPECTED[locale].unavailable])
  })
})

describe('招集の取り下げ', () => {
  it('委員長は承諾待ちの招集を取り下げられ、一覧を取り直す', async () => {
    const wrapper = await render('ja', 'CHAIR', [apiRow(100, 'PENDING', '在籍 花子'), apiRow(101, 'EXPIRED', '応援 次郎')])
    const cancels = wrapper.findAll('[data-testid="committee-invitation-cancel"]')
    expect(cancels.map((b) => b.text())).toEqual(['招集を取り下げる'])

    m.listInvitations.mockResolvedValue({ data: [apiRow(101, 'EXPIRED', '応援 次郎')] })
    await cancels[0]!.trigger('click')
    await flushPromises()

    expect(m.cancelInvitation.mock.calls).toEqual([[100]])
    expect(m.listInvitations).toHaveBeenCalledTimes(2)
    expect(texts(wrapper, 'name')).toEqual(['応援 次郎'])
    expect(m.handleApiError).not.toHaveBeenCalled()
  })

  it('期限切れの招集には取り下げボタンを出さない', async () => {
    const wrapper = await render('ja', 'CHAIR', [apiRow(101, 'EXPIRED', '応援 次郎')])
    expect(texts(wrapper, 'row')).toHaveLength(1)
    expect(texts(wrapper, 'cancel')).toEqual([])
  })

  it('副委員長には一覧を見せるが、取り下げボタンは出さない（他人の招集の取り下げは API が 403 にする）', async () => {
    const wrapper = await render('ja', 'VICE_CHAIR', [apiRow(100, 'PENDING', '在籍 花子')])
    expect(texts(wrapper, 'name')).toEqual(['在籍 花子'])
    expect(texts(wrapper, 'status')).toEqual(['承諾待ち'])
    expect(texts(wrapper, 'cancel')).toEqual([])
  })
})
