import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import AccountRestorePage from '~/pages/account-restore.vue'
import PerformancePage from '~/pages/my/performance.vue'
import ServiceRecordsPage from '~/pages/my/service-records.vue'
import MentionsPage from '~/pages/mentions/index.vue'
import FavoriteQuickEditDialog from '~/components/favorites/FavoriteQuickEditDialog.vue'
import DashboardConfigDialog from '~/components/DashboardConfigDialog.vue'
import ErrorReportDialog from '~/components/ErrorReportDialog.vue'
import TimelinePollForm from '~/components/timeline/TimelinePollForm.vue'
import AttendancePanel from '~/components/schedule/AttendancePanel.vue'

/**
 * 個人向けの画面と部品の文言（CMP-260905-2214）。
 * 実機で起こしにくい失敗の通知と、登録内容の種類ごとの表示を、API をモックして確かめる。
 * 6言語の表示は実機 spec（cmp-260905-2214-personal-i18n.real.spec.ts）で確かめる。
 */
const { notice, api, records, performance } = vi.hoisted(() => ({
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn(), showError: vi.fn() },
  api: vi.fn(), records: vi.fn(), performance: vi.fn(),
}))
const fetchMock = vi.hoisted(() => vi.fn())
mockNuxtImport('$fetch', () => fetchMock)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('usePerformanceApi', () => () => ({ getMyPerformance: performance }))
mockNuxtImport('useServiceRecordApi', () => () => ({ getMyHistory: records }))
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))
vi.mock('~/composables/schedule/useAttendanceResponder', () => ({
  useAttendanceResponder: () => ({ responding: ref(false), respond: vi.fn() }),
}))

const stubs = {
  Dialog: { props: ['header', 'visible'], template: '<div v-if="visible">{{ header }}<slot /><slot name="footer" /></div>' },
}
let wrapper: VueWrapper | undefined
async function mount(component: Parameters<typeof mountSuspended>[0], props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, { props, global: { stubs } })
  await flushPromises()
  return wrapper
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const placeholders = () => wrapper!.findAll('input, textarea').map((e) => e.attributes('placeholder'))
const fail = () => Promise.reject(new Error('x'))
const setLocale = (code: string) => useNuxtApp().$i18n.setLocale(code as 'ja')

beforeEach(async () => {
  vi.resetAllMocks()
  fetchMock.mockResolvedValue({})
  await setLocale('ja')
})
afterEach(() => wrapper?.unmount())

// 言語の切替はロケール一式を読み込むため、混んだ CI では既定の5秒を超える
const SLOW = 60_000

describe('個人向けの画面', () => {
  it('退会の取消: 案内の全文', async () => {
    await mount(AccountRestorePage)
    for (const line of [
      '退会が取り消されました',
      '退会処理中のアカウントでログインしたため、退会を自動的に取り消しました。',
      '引き続きご利用いただけます。', 'ホームへ', 'アカウント設定',
      '再度退会を希望する場合は、アカウント設定から手続きを行ってください。',
    ]) expect(text()).toContain(line)
  }, SLOW)

  it('マイパフォーマンス・マイサービス履歴: 見出し・空・取得の失敗', async () => {
    performance.mockResolvedValueOnce({ data: [] })
    await mount(PerformancePage)
    expect(text()).toContain('マイパフォーマンス')
    expect(text()).toContain('パフォーマンスデータがありません')
    wrapper!.unmount()
    performance.mockImplementationOnce(fail)
    await mount(PerformancePage)
    expect(performance).toHaveBeenCalledTimes(2)
    expect(text()).not.toContain('パフォーマンスデータがありません')
    expect(wrapper!.find('[data-testid="load-error-state-retry"]').exists()).toBe(true)
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', 'パフォーマンスデータの取得に失敗しました')
    wrapper!.unmount()
    records.mockResolvedValueOnce({ data: [], meta: { total: 0, page: 0, size: 20, totalPages: 0 } })
    await mount(ServiceRecordsPage)
    expect(text()).toContain('マイサービス履歴')
    expect(text()).toContain('サービス履歴がありません')
    wrapper!.unmount()
    records.mockImplementationOnce(fail)
    await mount(ServiceRecordsPage)
    expect(records).toHaveBeenCalledTimes(2)
    expect(text()).not.toContain('サービス履歴がありません')
    expect(wrapper!.find('[data-testid="load-error-state-retry"]').exists()).toBe(true)
    expect(notice.error).toHaveBeenLastCalledWith('エラーが発生しました', 'サービス履歴の取得に失敗しました')
  }, SLOW)

  it('メンション: 種別を出して表示言語の切替に追従し、空と取得の失敗を知らせる', async () => {
    const types = ['POST', 'MESSAGE', 'THREAD', 'COMMENT', 'OTHER']
    api.mockResolvedValueOnce({
      data: types.map((contentType, i) => ({
        id: i + 1, mentionedBy: { id: 1, displayName: 'N', avatarUrl: null }, contentType, contentId: 1, contentTitle: null,
        contentSnippet: 's', url: '/', isRead: false, createdAt: '2026-12-01T00:00:00Z',
      })),
    })
    await mount(MentionsPage)
    const badges = () => wrapper!.findAll('.p-badge').map((b) => b.text())
    expect(wrapper!.get('h1').text()).toBe('メンション')
    expect(badges()).toEqual(['投稿', 'メッセージ', 'スレッド', 'コメント', 'OTHER'])
    await setLocale('en')
    await flushPromises()
    expect(badges()).toEqual(['Post', 'Message', 'Thread', 'Comment', 'OTHER'])
    await setLocale('ja')
    wrapper!.unmount()
    api.mockImplementationOnce(fail)
    await mount(MentionsPage)
    expect(text()).toContain('メンションはありません')
    expect(notice.error).toHaveBeenLastCalledWith('メンション一覧の取得に失敗しました')
  }, SLOW)
})

describe('個人向けの部品', () => {
  it.each([
    ['TEAM', ['名前 *', '説明', 'アイコンURL']],
    ['ORGANIZATION', ['名前 *', '説明']],
    ['BLOG_AUTHOR', ['表示名 *', '自己紹介']],
    ['VILLAGE', ['村機能（F17.1）の実装が完了するまでお待ちください。']],
  ])('お気に入りの編集: %s の項目名', async (entityType, labels) => {
    api.mockResolvedValue({ data: {} })
    await mount(FavoriteQuickEditDialog, {
      modelValue: { favoriteId: 1, entityType, entityId: '1', entity: { name: 'N', description: 'D', iconUrl: null, pageUrl: null } },
    })
    const shown = entityType === 'VILLAGE' ? [wrapper!.get('p').text()] : wrapper!.findAll('label').map((l) => l.text().replace(/\s+/g, ' '))
    expect(shown).toEqual(labels)
  }, SLOW)

  it('ウィジェット設定: 並び替えの説明', async () => {
    await mount(DashboardConfigDialog, { visible: true, widgets: [], isVisible: () => true })
    expect(text()).toContain('ドラッグで並び替え、スイッチで表示・非表示を切り替えられます。')
  }, SLOW)

  it('ウィジェット設定: ロール別の公開設定（空のとき・既定値へ戻すボタン）', async () => {
    api.mockResolvedValue({ data: { widgets: [{ widget_key: 'TEAM_TODO', min_role: 'SUPPORTER' }] } })
    const todo = {
      key: 'todos', label: 'TODO', labelKey: 'dashboard.widget_labels.todo', icon: 'pi pi-check-square', description: '',
      descriptionKey: 'dashboard.widget_descriptions.todo', scope: ['team'],
    }
    const props = { visible: false, isVisible: () => true, scopeType: 'team', scopeId: 't', isAdminOrDeputy: true }
    await mount(DashboardConfigDialog, { ...props, widgets: [] })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.findAll('[role="tab"]')[1]!.trigger('click')
    expect(text()).toContain('このスコープでロール別管理対象のウィジェットがありません')
    await wrapper!.setProps({ widgets: [todo] })
    await flushPromises()
    const reset = wrapper!.get('button[aria-label="デフォルトに戻す"]')
    await reset.trigger('mouseenter')
    await vi.waitFor(() => expect(document.body.querySelector('.p-tooltip')?.textContent).toContain('デフォルト: MEMBER'))
  }, SLOW)

  it('エラー報告: 送信中・送信済み・追加情報・お礼', async () => {
    const state = useState<Record<string, unknown>>('errorReport')
    const base = {
      visible: true, expanded: true, submitting: true, submitted: false, commentSent: false, errorMessage: 'boom',
      stackTrace: '', pageUrl: '', userAgent: '', requestId: '', context: '',
    }
    try {
      await mount(ErrorReportDialog)
      state.value = base
      await flushPromises()
      const panel = () => document.body.querySelector('.w-80')!
      expect(panel().textContent).toContain('エラー報告')
      expect(panel().textContent).toContain('開発者に送信中...')
      state.value = { ...base, submitting: false, submitted: true }
      await flushPromises()
      expect(panel().textContent).toContain('開発者にエラーを報告しました')
      expect(panel().querySelector('textarea')!.placeholder).toBe('何をしていたか教えてください（任意）')
      const send = [...panel().querySelectorAll('button')].find((b) => b.textContent?.trim() === '追加情報を送る')
      send!.click()
      await flushPromises()
      expect(panel().textContent).toContain('ご協力ありがとうございます！')
    } finally {
      state.value = { ...base, visible: false }
    }
  }, SLOW)

  it('投票の作成: 題名・項目名・入力例', async () => {
    await mount(TimelinePollForm, { visible: true })
    for (const label of ['投票を作成', '質問', '選択肢（2〜4つ）', '選択肢を追加', '締切日時（任意）', 'キャンセル', '作成']) expect(text()).toContain(label)
    expect(placeholders()).toEqual(['投票の質問を入力', '選択肢 1', '選択肢 2', '締切なし'])
  }, SLOW)

  it('出欠回答: ボタンと人数を出し、表示言語の切替に追従する', async () => {
    await mount(AttendancePanel, {
      scopeType: 'team', scopeId: 't', scheduleId: 1, myAttendance: null, stats: { yes: 1, no: 2, maybe: 3, pending: 4, total: 10 },
    })
    const buttons = () => wrapper!.findAll('button').map((b) => b.text()).filter(Boolean)
    expect(text()).toContain('出欠回答')
    expect(buttons()).toEqual(['出席', '欠席', '未定'])
    expect(text()).toContain('/ 10名')
    await wrapper!.findAll('button')[3]!.trigger('click')
    expect(placeholders()).toEqual(['コメント（任意）'])
    await setLocale('en')
    await flushPromises()
    expect(buttons()).toEqual(['Attend', 'Absent', 'Maybe'])
    expect(text()).toContain('/ 10 total')
  }, SLOW)
})
