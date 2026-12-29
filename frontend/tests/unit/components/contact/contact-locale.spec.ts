// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { defineComponent, h, nextTick, reactive, ref, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { createI18n } from 'vue-i18n'
import ContactList from '~/components/contact/ContactList.vue'
import ContactListItem from '~/components/contact/ContactListItem.vue'
import ContactRequestBlockList from '~/components/contact/ContactRequestBlockList.vue'
import ContactRequestItem from '~/components/contact/ContactRequestItem.vue'
import ContactRequestList from '~/components/contact/ContactRequestList.vue'
import ContactSearchDialog from '~/components/contact/ContactSearchDialog.vue'
import ContactTeamSearchDialog from '~/components/contact/ContactTeamSearchDialog.vue'
import UserHandleInput from '~/components/contact/UserHandleInput.vue'
import ContactInvitePage from '~/pages/contact-invite/[token].vue'
import { formatInstantLongDate } from '~/utils/localDate'
import RequestBlocksPage from '~/pages/settings/contact-request-blocks.vue'

/**
 * CMP-260905-2214: 連絡先の部品と、招待リンク・申請事前拒否リストの画面を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・案内の出し分け・値の埋め込みを見る。
 */
const api = vi.hoisted(
  () =>
    new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
      get: (target, name: string) => (target[name] ??= vi.fn()),
    }),
)
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
const auth = reactive({ isAuthenticated: true })
const zone = ref('Asia/Tokyo')
const activeLocale = ref('ja')
const API = vi.hoisted(() => [
  'listContacts',
  'deleteContact',
  'listRequestBlocks',
  'removeRequestBlock',
  'listReceivedRequests',
  'listSentRequests',
  'acceptRequest',
  'rejectRequest',
  'cancelRequest',
  'searchByHandle',
  'sendRequest',
  'getTeamContactableMembers',
  'checkHandleAvailability',
  'getInvitePreview',
  'acceptInvite',
])

mockNuxtImport('useRoute', () => () => ({
  params: { token: 'tok' },
  fullPath: '/contact-invite/tok',
}))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useAuthStore', () => () => auth)
mockNuxtImport('useDatetime', () => () => ({
  formatDate: (d: string) => `<${d}>`,
  formatLongDate: (d: string) => formatInstantLongDate(new Date(d), activeLocale.value, zone.value),
}))
mockNuxtImport(
  'useContactApi',
  () => () => Object.fromEntries(API.map((n) => [n, (...a: unknown[]) => api[n]!(...a)])),
)

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = (typeof locales)[number]
const FILES = ['common', 'contact', 'settings', 'team_business', 'help']
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(
    readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(
      /^\uFEFF/,
      '',
    ),
  ) as Tree
const messages = Object.fromEntries(
  locales.map((l) => [l, Object.assign({}, ...FILES.map((f) => read(l, f)))]),
) as Record<Locale, Tree>

/** 辞書の原文を引き、単数・複数を選んで {名前} を値で埋める。無いキーはテストを落とす。 */
function text(
  locale: Locale,
  path: string,
  values: Record<string, string | number> = {},
  count?: number,
): string {
  const found = path
    .split('.')
    .reduce<
      string | Tree | undefined
    >((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  const forms = found.split(' | ')
  const form = forms[count === 1 ? 0 : forms.length - 1]!.replaceAll("{'@'}", '@')
  return Object.entries(values).reduce(
    (s, [name, value]) => s.replaceAll(`{${name}}`, String(value)),
    form,
  )
}

const passthrough = (name: string) =>
  defineComponent({
    name,
    inheritAttrs: false,
    emits: ['update:modelValue'],
    setup:
      (_, { attrs, slots, emit }) =>
      () =>
        h(
          name === 'InputText' || name === 'Textarea' ? 'input' : 'div',
          {
            ...Object.fromEntries(
              ['label', 'header', 'message', 'value', 'title']
                .filter((k) => typeof attrs[k] === 'string')
                .map((k) => [`data-${k}`, attrs[k]]),
            ),
            placeholder: attrs.placeholder,
            'aria-label': attrs['aria-label'],
            'data-stub': name,
            onClick: attrs.onClick,
            onInput: (e: Event) => {
              emit('update:modelValue', (e.target as HTMLInputElement).value)
              ;(attrs.onInput as ((e: Event) => void) | undefined)?.(e)
            },
          },
          slots.default?.(),
        ),
  })
const NAMES = [
  'Button',
  'Badge',
  'Dialog',
  'Avatar',
  'Tag',
  'IconField',
  'InputIcon',
  'InputText',
  'Textarea',
  'PageLoading',
  'PageHeader',
  'DashboardEmptyState',
  'ContactRequestBlockGuideModal',
]

async function render(component: Component, locale: Locale, props: Record<string, unknown> = {}) {
  activeLocale.value = locale
  const i18n = createI18n({
    legacy: false,
    locale,
    fallbackLocale: false,
    missingWarn: false,
    messages: messages as never,
  })
  const wrapper = mount(component, {
    props,
    global: {
      plugins: [i18n],
      directives: { tooltip: {} },
      stubs: {
        ...Object.fromEntries(NAMES.map((n) => [n, passthrough(n)])),
        ContactListItem,
        ContactRequestItem,
        ContactRequestBlockList,
      },
    },
  })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']
/** 未解決のキーが残らず、日本語以外では仮名（中国語以外は漢字も）が出ないこと。 */
function assertClean(wrapper: Wrapper, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(
    /\b(?:contact_pages|contact_handle_search|settings|teamBusiness|event|common|button)\.[a-zA-Z_]+/,
  )
  if (locale !== 'ja')
    expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
}
const labels = (w: Wrapper, name = 'label') =>
  w.findAll(`[data-${name}]`).map((e) => e.attributes(`data-${name}`))
const click = async (w: Wrapper, label: string) => {
  await w.find(`[data-stub="Button"][data-label="${label}"]`).trigger('click')
  await flushPromises()
}
const type = async (w: Wrapper, value: string) => {
  await w.find('input').setValue(value)
  await vi.advanceTimersByTimeAsync(600)
  await flushPromises()
}

const person = (fullName: string) => ({
  id: 1,
  fullName,
  avatarUrl: 'http://localhost/a.png',
  contactHandle: null,
})
const request = (id: number) => ({
  id,
  requester: person('R'),
  target: person('T'),
  message: null,
  createdAt: '2026-01-01',
})
const found = (over: Record<string, unknown> = {}) => ({
  data: {
    found: true,
    userId: 5,
    fullName: 'F',
    contactHandle: 'f',
    avatarUrl: 'http://localhost/a.png',
    isContact: false,
    hasPendingRequest: false,
    contactApprovalRequired: true,
    ...over,
  },
})
const member = (userId: number, over: Record<string, unknown> = {}) => ({
  userId,
  fullName: `M${userId}`,
  contactHandle: null,
  avatarUrl: 'http://localhost/a.png',
  isContact: false,
  hasPendingRequest: false,
  ...over,
})
const preview = (over: Record<string, unknown> = {}) => ({
  data: {
    isValid: true,
    issuer: { fullName: 'Issuer', contactHandle: 'iss' },
    expiresAt: null,
    ...over,
  },
})

beforeEach(() => {
  vi.clearAllMocks()
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
  vi.setSystemTime(new Date('2026-12-28T00:00:00Z'))
  auth.isAuthenticated = true
  zone.value = 'Asia/Tokyo'
  for (const n of API) api[n]!.mockReset().mockResolvedValue({})
})
afterEach(() => {
  vi.useRealTimers()
})

describe.each(locales)('連絡先（%s）', (locale) => {
  const s = (key: string, values: Record<string, string | number> = {}, count?: number) =>
    text(locale, `contact_pages.${key}`, values, count)

  it('連絡先の一覧: 人数・検索・0件の案内', async () => {
    api.listContacts!.mockResolvedValue({
      data: [{ folderItemId: 1, user: person('C'), customName: null, isPinned: false }],
    })
    const { wrapper } = await render(ContactList, locale)
    expect(wrapper.find('input').attributes('placeholder')).toBe(s('list.search_placeholder'))
    expect(wrapper.text()).toContain(s('list.total', { count: 1 }, 1))
    expect(wrapper.find('[aria-label]').attributes('aria-label')).toBe(s('list.open_dm'))
    api.deleteContact!.mockRejectedValueOnce(new Error('x'))
    for (let i = 0; i < 2; i++) {
      wrapper.findComponent(ContactListItem).vm.$emit('remove', 1)
      await flushPromises()
    }
    expect([...notify.error.mock.calls.flat(), ...notify.success.mock.calls.flat()]).toEqual([
      s('list.delete_failed'),
      s('list.deleted'),
    ])
    api.listContacts!.mockResolvedValue({ data: [] })
    await type(wrapper, 'zz')
    expect(wrapper.text()).toContain(s('list.no_match', { query: 'zz' }))
    expect(wrapper.text()).toContain(s('list.total', { count: 0 }))
    await type(wrapper, '')
    expect(wrapper.text()).toContain(s('list.empty'))
  })

  it.each([false, true])('申請の一覧: 承認・拒否・取り消しの通知（失敗=%s）', async (fails) => {
    api.listReceivedRequests!.mockResolvedValue({ data: [request(1), request(2)] })
    api.listSentRequests!.mockResolvedValue({ data: [request(3)] })
    if (fails)
      for (const n of ['acceptRequest', 'rejectRequest', 'cancelRequest'])
        api[n]!.mockRejectedValue(new Error('x'))
    const { wrapper } = await render(ContactRequestList, locale)
    expect(wrapper.findAll('button').map((b) => b.text())).toEqual([
      s('requests.received'),
      s('requests.sent'),
    ])
    await click(wrapper, s('requests.accept'))
    await click(wrapper, s('requests.reject'))
    if (!fails) expect(wrapper.text()).toContain(s('requests.received_empty'))
    await wrapper.findAll('button')[1]!.trigger('click')
    await click(wrapper, s('requests.cancel'))
    if (!fails) expect(wrapper.text()).toContain(s('requests.sent_empty'))
    expect(notify.success.mock.calls.flat()).toEqual(
      fails ? [] : [s('requests.added'), s('requests.canceled')],
    )
    expect(notify.error.mock.calls.flat()).toEqual(
      fails
        ? [s('requests.accept_failed'), s('requests.reject_failed'), s('requests.cancel_failed')]
        : [],
    )
  })

  it('申請事前拒否リスト: 説明・設定日・解除と0件の案内', async () => {
    api.listRequestBlocks!.mockResolvedValue({
      data: [{ id: 1, blockedUser: person('B'), createdAt: '2026-01-02' }],
    })
    api.removeRequestBlock!.mockRejectedValueOnce(new Error('x'))
    const { wrapper } = await render(RequestBlocksPage, locale)
    expect(labels(wrapper, 'title')).toEqual([
      text(locale, 'settings.hub.contactRequestBlocks.label'),
    ])
    for (const part of [
      s('blocks.page_description'),
      s('blocks.description'),
      s('blocks.set_on', { date: '<2026-01-02>' }),
    ])
      expect(wrapper.text()).toContain(part)
    await click(wrapper, s('blocks.remove'))
    await click(wrapper, s('blocks.remove'))
    expect([...notify.error.mock.calls.flat(), ...notify.success.mock.calls.flat()]).toEqual([
      s('blocks.remove_failed'),
      s('blocks.removed'),
    ])
    expect(labels(wrapper, 'message')).toEqual([s('blocks.empty')])
  })

  it('ハンドル検索: 見出し・状態の札・申請の送信', async () => {
    api.searchByHandle!.mockResolvedValue(found())
    const { wrapper } = await render(ContactSearchDialog, locale, { visible: true })
    expect(labels(wrapper, 'header')).toEqual([s('search.title')])
    await type(wrapper, 'fff')
    expect(wrapper.findAll('label').map((l) => l.text())).toEqual([
      s('search.label'),
      s('search.message_label'),
    ])
    expect(wrapper.findAll('input')[1]!.attributes('placeholder')).toBe(
      s('search.message_placeholder'),
    )
    expect(wrapper.text()).toContain(s('search.approval_note'))
    api.sendRequest!.mockRejectedValueOnce(new Error('x'))
    await click(wrapper, s('search.add'))
    await click(wrapper, s('search.add'))
    expect([...notify.error.mock.calls.flat(), ...notify.success.mock.calls.flat()]).toEqual([
      s('requests.send_failed'),
      s('requests.send_success'),
    ])
    for (const [over, tag] of [
      [{ isContact: true }, 'search.contact_tag'],
      [{ hasPendingRequest: true }, 'requests.pending'],
    ] as const) {
      api.searchByHandle!.mockResolvedValue(found(over))
      await type(wrapper, `h_${tag.length}`)
      expect(wrapper.find('[data-stub="Tag"]').attributes('data-value')).toBe(s(tag))
    }
  })

  it('メンバーへの申請: 状態と0件の案内', async () => {
    api.getTeamContactableMembers!.mockResolvedValue({
      data: [member(1, { isContact: true }), member(2, { hasPendingRequest: true }), member(3)],
    })
    const { wrapper } = await render(ContactTeamSearchDialog, locale, {
      visible: false,
      teamId: 't',
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(labels(wrapper, 'header')).toEqual([s('search.member_title')])
    expect(wrapper.find('input').attributes('placeholder')).toBe(s('search.name_placeholder'))
    expect(wrapper.findAll('span').map((e) => e.text())).toEqual([
      s('search.already_contact'),
      s('requests.pending'),
    ])
    await click(wrapper, text(locale, 'teamBusiness.common.add'))
    expect(notify.success.mock.calls.flat()).toEqual([s('requests.send_success')])
    api.getTeamContactableMembers!.mockResolvedValue({ data: [] })
    await type(wrapper, 'zz')
    expect(wrapper.text()).toContain(s('search.member_empty'))
  })

  it('ハンドルの入力: 案内・誤り・空きの表示が、言語の切替にも追従する', async () => {
    const { wrapper, i18n } = await render(UserHandleInput, locale, { modelValue: '' })
    const hint = () => wrapper.find('small').text()
    expect(hint()).toBe(s('handle.hint'))
    await type(wrapper, 'a')
    expect(hint()).toBe(s('handle.invalid'))
    const other = locale === 'en' ? 'de' : 'en'
    ;(i18n.global.locale as unknown as { value: string }).value = other
    await nextTick()
    expect(hint()).toBe(text(other, 'contact_pages.handle.invalid'))
    ;(i18n.global.locale as unknown as { value: string }).value = locale
    await type(wrapper, 'admin')
    expect(hint()).toBe(s('handle.reserved'))
    for (const [available, key] of [
      [true, 'handle.available'],
      [false, 'handle.taken'],
    ] as const) {
      api.checkHandleAvailability!.mockResolvedValue({ data: { available } })
      await type(wrapper, `free_${available}`)
      expect(hint()).toBe(s(key))
    }
  })

  it('招待リンク: 期限・追加・完了と、使えないときの理由', async () => {
    api.getInvitePreview!.mockResolvedValue(preview({ expiresAt: '2027-01-15T05:00:00+09:00' }))
    api.acceptInvite!.mockRejectedValueOnce(new Error('x'))
    const { wrapper } = await render(ContactInvitePage, locale)
    for (const part of [
      s('invite.heading'),
      s('invite.expires', { date: DAY[locale] }),
      s('invite.note', { name: 'Issuer' }),
    ])
      expect(wrapper.text()).toContain(part)
    await click(wrapper, s('invite.accept'))
    await click(wrapper, s('invite.accept'))
    expect([...notify.error.mock.calls.flat(), ...notify.success.mock.calls.flat()]).toEqual([
      s('invite.add_failed'),
      s('requests.added'),
    ])
    expect(wrapper.text()).toContain(s('invite.added_detail', { name: 'Issuer' }))
    expect(labels(wrapper)).toEqual([text(locale, 'event.chatOpen')])
    auth.isAuthenticated = false
    api.getInvitePreview!.mockResolvedValue(preview())
    const guest = (await render(ContactInvitePage, locale)).wrapper
    expect(labels(guest)).toEqual([s('invite.login_accept')])
    expect(guest.text()).toContain(s('invite.no_expiry'))
    for (const [over, key] of [
      [{ isValid: false }, 'invite.unusable'],
      [{ expiresAt: '2026-12-27T00:00:00Z' }, 'invite.expired'],
    ] as const) {
      api.getInvitePreview!.mockResolvedValue(preview(over))
      const invalid = (await render(ContactInvitePage, locale)).wrapper
      expect(invalid.find('h2').text()).toBe(s('invite.invalid_title'))
      expect(invalid.find('p').text()).toBe(s(key))
    }
  })
})

const DAY: Record<Locale, string> = {
  ja: '2027年1月15日',
  en: 'January 15, 2027',
  zh: '2027年1月15日',
  ko: '2027년 1월 15일',
  es: '15 de enero de 2027',
  de: '15. Januar 2027',
}

it('招待リンクの期限は、利用者のタイムゾーンの日付で出る', async () => {
  zone.value = 'America/New_York'
  api.getInvitePreview!.mockResolvedValue(preview({ expiresAt: '2027-01-15T12:00:00+09:00' }))
  expect((await render(ContactInvitePage, 'ja')).wrapper.text()).toContain(
    '有効期限: 2027年1月14日',
  )
})

it('日本語の文言が、画面に直書きされていたものから変わっていない', () => {
  expect((read('ja', 'contact') as { contact_pages: Tree }).contact_pages).toEqual({
    list: {
      search_placeholder: '連絡先を検索...',
      total: '{count}人',
      no_match: '「{query}」に一致する連絡先がありません',
      empty: '連絡先がありません',
      deleted: '連絡先を削除しました',
      delete_failed: '削除に失敗しました',
      open_dm: 'DMを開く',
    },
    requests: {
      title: '連絡先申請',
      received: '受信',
      sent: '送信済み',
      received_empty: '受信中の申請はありません',
      sent_empty: '送信済みの申請はありません',
      accept: '承認',
      reject: '拒否',
      cancel: '申請を取り消す',
      accept_failed: '承認に失敗しました',
      reject_failed: '操作に失敗しました',
      canceled: '申請を取り消しました',
      cancel_failed: '取り消しに失敗しました',
      send_success: '申請を送信しました',
      send_failed: '申請に失敗しました',
      pending: '申請中',
      added: '連絡先に追加しました',
    },
    blocks: {
      description:
        '申請事前拒否リストに登録したユーザーからの連絡先追加申請は、自動的に無視されます。相手には通知されません。',
      page_description: 'リストに登録したユーザーからの連絡先追加申請を自動的に無視します。',
      empty: '申請を事前拒否しているユーザーはいません',
      set_on: '{date}に設定',
      remove: '解除',
      removed: '拒否設定を解除しました',
      remove_failed: '解除に失敗しました',
    },
    search: {
      title: "{'@'}ハンドルで連絡先を追加",
      label: "{'@'}ハンドルで検索",
      message_label: '一言メッセージ（任意）',
      message_placeholder: 'よろしくお願いします',
      approval_note: '承認制のため、相手が承認すると連絡先に追加されます',
      add: '連絡先に追加',
      member_title: 'メンバーに連絡先を申請',
      name_placeholder: '名前で検索...',
      member_empty: '該当するメンバーが見つかりません',
      already_contact: '連絡先済み',
      contact_tag: '連絡先',
    },
    handle: {
      invalid: '3〜30文字の英小文字・数字・_・- のみ使用できます',
      reserved: 'この名前は使用できません',
      available: '使用できます',
      taken: 'このハンドルは既に使用されています',
      hint: '3〜30文字の英小文字・数字・_・- が使用できます',
    },
    invite: {
      invalid_title: 'この招待URLは無効です',
      expired: '有効期限が切れています。',
      unusable: '利用回数を超えているか、取り消された可能性があります。',
      added_detail: '{name} さんとの連絡先が追加されました',
      add_failed: '追加に失敗しました',
      heading: '連絡先追加の招待',
      expires: '有効期限: {date}',
      no_expiry: '有効期限: 無期限',
      accept: '連絡先に追加する',
      login_accept: 'ログインして追加する',
      note: '追加すると{name}さんとDMができるようになります',
    },
  })
})

it('ハンドルの空き確認: 入力が変わったら結果を取り消し、遅れて届いた古い応答は使わない', async () => {
  const { wrapper } = await render(UserHandleInput, 'ja', { modelValue: '' })
  let slow!: (v: unknown) => void
  api
    .checkHandleAvailability!.mockReturnValueOnce(
      new Promise((r) => {
        slow = r
      }),
    )
    .mockResolvedValueOnce({ data: { available: false } })
  await type(wrapper, 'first')
  await type(wrapper, 'second')
  slow({ data: { available: true } })
  await flushPromises()
  expect(wrapper.find('small').text()).toBe(text('ja', 'contact_pages.handle.taken'))
  await wrapper.find('input').setValue('third')
  expect(wrapper.emitted('availability-change')!.at(-1)).toEqual([null])
  expect(wrapper.emitted('availability-change')).not.toContainEqual([true])
})
