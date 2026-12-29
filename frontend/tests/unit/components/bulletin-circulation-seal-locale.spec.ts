// @vitest-environment nuxt
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, type Component } from 'vue'
import { createI18n } from 'vue-i18n'
import BulletinThreadDetail from '~/components/bulletin/BulletinThreadDetail.vue'
import BulletinThreadForm from '~/components/bulletin/BulletinThreadForm.vue'
import CirculationList from '~/components/circulation/CirculationList.vue'
import SealPreview from '~/components/seal/SealPreview.vue'
import StampLog from '~/components/seal/StampLog.vue'

/**
 * CMP-260905-2214: 掲示板・回覧・電子印鑑の部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・案内の出し分け・値の埋め込みを見る。
 */
const m = vi.hoisted(() => ({
  getThread: vi.fn(), getReplies: vi.fn(), listThreadAttachments: vi.fn(), markRead: vi.fn(),
  createReply: vi.fn(), togglePin: vi.fn(), toggleLock: vi.fn(), deleteThread: vi.fn(),
  getCategories: vi.fn(), createThread: vi.fn(), createAnnouncement: vi.fn(),
  listScopedCirculations: vi.fn(), getStampLogs: vi.fn(),
  ok: vi.fn(), ng: vi.fn(), confirm: vi.fn(),
}))
mockNuxtImport('useBulletinApi', () => () => m)
mockNuxtImport('useAnnouncementFeed', () => () => m)
mockNuxtImport('useCirculationApi', () => () => m)
mockNuxtImport('useSealApi', () => () => m)
mockNuxtImport('useConfirm', () => () => ({ require: m.confirm }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '-' }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (d: string) => d }))
mockNuxtImport('useNotification', () => () => ({ showSuccess: m.ok, showError: m.ng, success: m.ok, error: m.ng }))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = (typeof locales)[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(
  locales.map((l) => [l, Object.assign({}, ...['common', 'bulletin', 'circulation', 'settings'].map((f) => read(l, f)))]),
) as Record<Locale, Tree>

/** 辞書の原文を引き、単数・複数を選んで {名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}, count?: number): string {
  const found = path.split('.').reduce<string | Tree | undefined>(
    (node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  const forms = found.split(' | ')
  return Object.entries(values).reduce((s, [k, v]) => s.replaceAll(`{${k}}`, String(v)), forms[count === 1 ? 0 : forms.length - 1]!)
}

const passthrough = (name: string) =>
  defineComponent({
    name,
    inheritAttrs: false,
    emits: ['update:modelValue'],
    setup: (_, { attrs, slots, emit }) => () =>
      h(name === 'InputText' || name === 'Textarea' ? 'input' : 'div', {
        ...Object.fromEntries(['label', 'header', 'value'].filter((k) => typeof attrs[k] === 'string').map((k) => [`data-${k}`, attrs[k]])),
        'data-options': Array.isArray(attrs.options) ? attrs.options.map((o: { label?: string }) => o.label).join('/') : undefined,
        placeholder: attrs.placeholder,
        'data-stub': name,
        onClick: attrs.onClick,
        onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value),
      }, [slots.default?.(), slots.footer?.()]),
  })
const NAMES = ['Button', 'Badge', 'Dialog', 'Avatar', 'InputText', 'Textarea', 'Select', 'SectionCard', 'LoadingBounce', 'AnnouncementToggle']
/** 列見出しと、行ごとの中身を描く DataTable / Column の代わり。 */
const DataTable = defineComponent({
  props: { value: { type: Array, default: () => [] }, dataKey: { type: String, required: true } },
  setup: (p, { slots }) => () => h('div', p.value.map((row) =>
    (slots.default?.() ?? []).map((col) => h('div', { 'data-header': col.props?.header }, (col.children as { body: (x: unknown) => never }).body({ data: row }))))),
})

async function render(component: Component, locale: Locale, props: Record<string, unknown>) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, {
    props,
    global: { plugins: [i18n], stubs: { ...Object.fromEntries(NAMES.map((n) => [n, passthrough(n)])), DataTable } },
  })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']
/** 未解決のキーが残らず、日本語以外では仮名（中国語以外は漢字も）が出ないこと。 */
function assertClean(wrapper: Wrapper, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:bulletin|circulation|settings|common|button)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(locale === 'zh' ? /[ぁ-んァ-ヶ]/ : /[ぁ-んァ-ヶ一-龠]/)
}
const attrs = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map((e) => e.attributes(`data-${name}`))
const click = async (w: Wrapper, label: string) => {
  await w.find(`[data-stub="Button"][data-label="${label}"]`).trigger('click')
  await flushPromises()
}

const thread = (over: Record<string, unknown> = {}) => ({
  id: 1, scopeType: 'TEAM', scopeId: '1', author: { id: 1, displayName: 'A', avatarUrl: null }, title: 'T', body: 'B',
  priority: 'INFO', readTrackingMode: 'COUNT_ONLY', isPinned: false, isLocked: false, replyCount: 1, readCount: 3, createdAt: '2026-01-01', ...over,
})
const circulation = (id: number, status: string) => ({
  id, scopeId: 1, title: `C${id}`, status, createdByName: 'A', createdAt: '2026-01-01', dueDate: null, stampedCount: 1, totalRecipientCount: 2,
})
const log = (id: number, over: Record<string, unknown> = {}) => ({
  id, variant: 'LAST_NAME', targetType: 'CIRCULATION', targetId: 7, stampedAt: 'D', isRevoked: false, ...over,
})

beforeEach(() => {
  vi.resetAllMocks()
  localStorage.clear()
  m.getThread.mockImplementation(async () => ({ data: thread() }))
  m.getReplies.mockResolvedValue({ data: [] })
  m.listThreadAttachments.mockResolvedValue([])
  m.getCategories.mockResolvedValue({ data: [] })
  m.createThread.mockResolvedValue({ thread: { id: 1 }, uploadErrors: [] })
})

describe.each(locales)('掲示板・回覧・電子印鑑の部品（%s）', (l) => {
  const T = (k: string, v?: Record<string, string | number>, n?: number) => text(l, k, v, n)
  const detail = (props = {}) => render(BulletinThreadDetail, l, { threadId: 1, canManage: true, ...props })

  it('スレッド詳細: ボタン・既読数・返信数・添付の見出しを出す', async () => {
    m.listThreadAttachments.mockResolvedValue([{ id: 1, originalFilename: 'f', fileSize: 1, createdBy: 1 }])
    const { wrapper } = await detail()
    expect(attrs(wrapper, 'label')).toEqual([
      T('bulletin.detail.back'), T('bulletin.detail.pin'), T('bulletin.detail.lock'), T('bulletin.thread.deleteAccept'), 'A',
      T('bulletin.attachment.download'), T('bulletin.attachment.delete'), T('bulletin.detail.reply'),
    ])
    expect(wrapper.text()).toContain(T('bulletin.detail.read_count', { count: 3 }))
    expect(wrapper.findAll('h3').map((e) => e.text())).toEqual([T('bulletin.detail.attachments'), T('bulletin.detail.replies', { count: 1 }, 1)])
    expect(wrapper.find('input').attributes('placeholder')).toBe(T('bulletin.detail.reply_placeholder'))
  })

  it('スレッド詳細: ピン留め・ロックの操作と、ロック中の案内', async () => {
    const { wrapper } = await detail()
    await click(wrapper, T('bulletin.detail.pin'))
    await click(wrapper, T('bulletin.detail.unpin'))
    await click(wrapper, T('bulletin.detail.lock'))
    expect(wrapper.text()).toContain(T('bulletin.detail.locked_notice'))
    await click(wrapper, T('bulletin.detail.unlock'))
    expect(m.ok.mock.calls.flat()).toEqual(['pinned', 'unpinned', 'locked', 'unlocked'].map((k) => T(`bulletin.detail.${k}`)))
    m.togglePin.mockRejectedValue(new Error('x'))
    m.toggleLock.mockRejectedValue(new Error('x'))
    await click(wrapper, T('bulletin.detail.pin'))
    await click(wrapper, T('bulletin.detail.lock'))
    expect(m.ng.mock.calls.flat()).toEqual([T('bulletin.detail.operation_failed'), T('bulletin.detail.operation_failed')])
  })

  it('スレッド詳細: 返信・削除・取得の成否を知らせる', async () => {
    const { wrapper } = await detail()
    const reply = async () => {
      await wrapper.find('input').setValue('R')
      await click(wrapper, T('bulletin.detail.reply'))
    }
    m.createReply.mockResolvedValueOnce({ data: { id: 1, author: { displayName: 'A' }, body: 'R', depth: 0, children: [] } })
    await reply()
    expect(wrapper.text()).toContain(T('bulletin.detail.replies', { count: 2 }, 2))
    m.createReply.mockRejectedValueOnce(new Error('x'))
    await reply()
    m.confirm.mockImplementation((o: { accept: () => void }) => o.accept())
    m.deleteThread.mockRejectedValueOnce(new Error('x'))
    await click(wrapper, T('bulletin.thread.deleteAccept'))
    await click(wrapper, T('bulletin.thread.deleteAccept'))
    m.getThread.mockRejectedValue(new Error('x'))
    await wrapper.setProps({ threadId: 2 })
    await flushPromises()
    expect(m.ok.mock.calls.flat()).toEqual([T('bulletin.detail.replied'), T('bulletin.detail.deleted')])
    expect(m.ng.mock.calls.flat()).toEqual(['reply_failed', 'delete_failed', 'load_failed'].map((k) => T(`bulletin.detail.${k}`)))
  })

  it('スレッド作成: 見出し・入力欄・重要度・下書きの案内と、作成の成否', async () => {
    const { wrapper } = await render(BulletinThreadForm, l, { visible: true, scopeType: 'TEAM', scopeId: 1 })
    expect(attrs(wrapper, 'header')).toEqual([T('bulletin.list.newThread')])
    expect(wrapper.findAll('label').map((e) => e.text())).toEqual([
      T('bulletin.form.title'), T('bulletin.list.category'), T('bulletin.form.priority'), T('bulletin.form.body'), T('bulletin.attachment.label'),
    ])
    expect(wrapper.findAll('[placeholder]').map((e) => e.attributes('placeholder'))).toEqual(
      ['title_placeholder', 'uncategorized', 'body_placeholder'].map((k) => T(`bulletin.form.${k}`)))
    const priorities = ['CRITICAL', 'IMPORTANT', 'WARNING', 'INFO', 'LOW'].map((k) => T(`bulletin.archive.priority.${k}`)).join('/')
    expect(attrs(wrapper, 'options')).toContain(priorities)
    expect(attrs(wrapper, 'label').slice(-2)).toEqual([T('button.cancel'), T('bulletin.form.submit')])

    const fill = async () => {
      for (const input of wrapper.findAll('input[data-stub]')) await input.setValue('X')
    }
    await fill()
    expect(wrapper.text()).toContain(T('bulletin.form.draft_saving'))
    m.createThread.mockRejectedValueOnce(new Error('x'))
    await click(wrapper, T('bulletin.form.submit'))
    wrapper.findComponent({ name: 'AnnouncementToggle' }).vm.$emit('update:modelValue', true)
    m.createAnnouncement.mockRejectedValue(new Error('x'))
    await click(wrapper, T('bulletin.form.submit'))
    expect(m.ng.mock.calls.flat()).toEqual([T('bulletin.form.create_failed'), T('bulletin.form.announce_failed')])
    expect(m.ok.mock.calls.flat()).toEqual([T('bulletin.form.created')])
  })

  it('回覧一覧: 絞り込み・状態・押印数・空の案内。知らない状態はコードのまま', async () => {
    const statuses = ['DRAFT', 'ACTIVE', 'COMPLETED', 'CANCELLED']
    m.listScopedCirculations.mockResolvedValue({ data: [...statuses, 'NEW'].map((s, i) => circulation(i, s)) })
    const { wrapper } = await render(CirculationList, l, { scopeType: 'TEAM', scopeId: 's', canManage: true })
    const names = statuses.map((s) => T(`circulation.status.${s}`))
    expect(attrs(wrapper, 'options')).toEqual([[T('circulation.list.all'), ...names].join('/')])
    expect(wrapper.find('[placeholder]').attributes('placeholder')).toBe(T('circulation.list.status'))
    expect(attrs(wrapper, 'label')[0]).toBe(T('circulation.list.create'))
    expect(wrapper.findAll('button span.shrink-0').map((e) => e.text())).toEqual([...names, 'NEW'])
    expect(wrapper.find('[data-testid="circulation-stamp"]').text()).toBe(`1/2${T('circulation.detail.progress')}`)
    m.listScopedCirculations.mockResolvedValue({ data: [] })
    const empty = await render(CirculationList, l, { scopeType: 'TEAM', scopeId: 's' })
    expect(empty.wrapper.text()).toBe(T('circulation.list.empty'))
  })

  it('印鑑と押印履歴: 種類・列見出し・対象・状態・失敗の案内', async () => {
    const variants = ['LAST_NAME', 'FULL_NAME', 'FIRST_NAME', 'NEW']
    const names = [...['last', 'full', 'first'].map((k) => T(`settings.seal.scope_defaults.variant_${k}_name`)), 'NEW']
    const seals = variants.map((variant, sealId) => ({ sealId, variant, displayText: 'X', svgData: '' }))
    const preview = await render(SealPreview, l, { seals })
    expect(attrs(preview.wrapper, 'value')).toEqual(names)

    m.getStampLogs.mockResolvedValueOnce({
      data: [log(1), log(2, { variant: 'FULL_NAME', targetType: 'WORKFLOW', isRevoked: true }), log(3, { variant: 'FIRST_NAME', targetType: 'CHART' }), log(4, { variant: null, targetType: 'NEW' }), log(5, { targetTitle: 'Q' })],
      meta: { nextCursor: 'n' },
    })
    const { wrapper } = await render(StampLog, l, { userId: 1 })
    const H = (k: string) => T(`settings.seal.history.${k}`)
    expect(attrs(wrapper, 'header').slice(0, 4)).toEqual([H('stamped_at'), H('variant'), H('target'), H('status')])
    expect(attrs(wrapper, 'value')).toEqual([names[0], H('valid'), names[1], H('revoked'), names[2], H('valid'), H('valid'), names[0], H('valid')])
    expect(wrapper.findAll(`[data-header="${H('variant')}"]`)[3]!.text()).toBe('—')
    expect(wrapper.findAll(`[data-header="${H('target')}"]`).map((e) => e.text())).toEqual([
      `${H('target_types.CIRCULATION')} #7`, `${H('target_types.WORKFLOW')} #7`, `${H('target_types.CHART')} #7`, 'NEW #7', 'Q',
    ])
    const table = wrapper.findComponent(DataTable).props()
    expect((table.value as Record<string, unknown>[]).map((row) => row[table.dataKey])).toEqual([1, 2, 3, 4, 5])
    m.getStampLogs.mockRejectedValue(new Error('x'))
    await click(wrapper, T('button.see_more'))
    const failed = await render(StampLog, l, { userId: 1 })
    expect(failed.wrapper.text()).toBe(H('empty'))
    expect(m.ng.mock.calls.flat()).toEqual([H('load_more_failed'), H('load_failed')])
  })
})

it('表示中に言語を切り替えると、選択肢と状態も切り替わる', async () => {
  m.listScopedCirculations.mockResolvedValue({ data: [circulation(1, 'ACTIVE')] })
  const { wrapper, i18n } = await render(CirculationList, 'ja', { scopeType: 'TEAM', scopeId: 's' })
  i18n.global.locale.value = 'de'
  await flushPromises()
  assertClean(wrapper, 'de')
  expect(wrapper.find('button span.shrink-0').text()).toBe(text('de', 'circulation.status.ACTIVE'))
  expect(attrs(wrapper, 'options')[0]).toContain(text('de', 'circulation.list.all'))
})

it('スレッド作成の重要度も、言語の切替に追従する', async () => {
  const { wrapper, i18n } = await render(BulletinThreadForm, 'ja', { visible: true, scopeType: 'TEAM', scopeId: 1 })
  i18n.global.locale.value = 'de'
  await flushPromises()
  assertClean(wrapper, 'de')
  expect(attrs(wrapper, 'options').join()).toContain(text('de', 'bulletin.archive.priority.CRITICAL'))
})

it('日本語の文言は従来のまま', () => {
  const ja = (p: string) => p.split('.').reduce<string | Tree>((n, k) => (n as Tree)[k]!, messages.ja)
  expect(ja('bulletin.detail')).toEqual({
    load_failed: 'スレッドの取得に失敗しました', back: '一覧へ戻る', pin: 'ピン留め', unpin: 'ピン解除', lock: 'ロック', unlock: 'ロック解除',
    pinned: 'ピン留めしました', unpinned: 'ピン解除しました', locked: 'ロックしました', unlocked: 'ロック解除しました', operation_failed: '操作に失敗しました',
    deleted: 'スレッドを削除しました', delete_failed: '削除に失敗しました', read_count: '{count}人既読', attachments: '添付ファイル', replies: '返信 {count}件',
    reply: '返信', reply_placeholder: '返信を入力...', replied: '返信しました', reply_failed: '返信に失敗しました', locked_notice: 'このスレッドはロックされています',
  })
  expect(ja('bulletin.form')).toEqual({
    title: 'タイトル', title_placeholder: 'スレッドのタイトル', uncategorized: '未分類', priority: '重要度', body: '本文', body_placeholder: '本文を入力...',
    draft_saving: '下書き自動保存中', submit: '投稿', created: 'スレッドを作成しました', create_failed: '作成に失敗しました',
    announce_failed: 'お知らせへの登録に失敗しました。後から手動で登録してください。',
  })
  expect(ja('settings.seal.history')).toEqual({
    load_failed: '押印履歴の取得に失敗しました', load_more_failed: '追加データの取得に失敗しました', empty: '押印履歴がありません', stamped_at: '押印日時',
    variant: 'バリアント', target: '対象', status: '状態', revoked: '取消済', valid: '有効', target_types: { CIRCULATION: '回覧', WORKFLOW: 'ワークフロー', CHART: '帳票' },
  })
  expect(['all', 'status', 'create', 'empty'].map((k) => ja(`circulation.list.${k}`))).toEqual(['すべて', 'ステータス', '回覧作成', '回覧がありません'])
})
