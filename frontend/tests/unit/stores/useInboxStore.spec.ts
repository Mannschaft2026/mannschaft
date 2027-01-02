import { describe, it, expect, beforeEach, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { setActivePinia, createPinia } from 'pinia'
import { useInboxStore } from '~/stores/useInboxStore'
import type {
  InboxBulkPayload, InboxItem, InboxItemRef, InboxLabel, InboxListResponse, InboxState, InboxTriageResponse, SuggestedLabel,
} from '~/types/inbox'

/**
 * F04.11 useInboxStore のユニットテスト。
 *
 * - 楽観更新＋ロールバック（snooze / archive 成功で state 反映、API 失敗でロールバック）
 * - fetchInbox / fetchMore のページング
 * - _handleError で error 設定
 */

// === Mock: useInboxApi ===
const apiMock = {
  getInbox: vi.fn(),
  getSummary: vi.fn(),
  snooze: vi.fn(),
  unsnooze: vi.fn(),
  archive: vi.fn(),
  unarchive: vi.fn(),
  // Phase 2
  getLabels: vi.fn(),
  createLabel: vi.fn(),
  updateLabel: vi.fn(),
  deleteLabel: vi.fn(),
  assignLabel: vi.fn(),
  unassignLabel: vi.fn(),
  bulkAction: vi.fn(),
  // Phase 3 (wave3b)
  suggestApply: vi.fn(),
}

vi.mock('~/composables/useInboxApi', () => ({
  useInboxApi: () => apiMock,
  priorityI18nKey: (p: string) => `inbox.priority.${p.toLowerCase()}`,
  prioritySeverity: (p: string) => p === 'URGENT' ? 'danger' : 'warn',
  sourceTypeI18nKey: (s: string) => `inbox.source.${s.toLowerCase()}`,
  sourceTypeIcon: (s: string) => `pi pi-${s.toLowerCase()}`,
  suggestionKeyI18nKey: (k: string) => `inbox.suggestion.${k.replace(/_([a-z])/gi, (_, c: string) => c.toUpperCase()).toLowerCase()}`,
}))

// useAuthStore 最小モック（computeSnoozeUntil が呼ぶ）
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ user: { id: 1, timezone: 'Asia/Tokyo' } }),
}))


function makeItem(overrides: Partial<InboxItem> = {}): InboxItem {
  return {
    id: 'NOTIFICATION:1',
    sourceType: 'NOTIFICATION',
    sourceId: 1,
    title: 'テスト通知',
    excerpt: null,
    priority: 'NORMAL',
    scope: null,
    actionUrl: null,
    occurredAt: '2026-05-31T09:00:00Z',
    state: 'UNREAD',
    snoozedUntil: null,
    labels: [],
    ...overrides,
  }
}

/** Phase 3: groupCount > 1 のグループカードを生成するヘルパー。 */
function makeGroupItem(overrides: Partial<InboxItem> = {}): InboxItem {
  const groupMembers: InboxItemRef[] = [
    { sourceType: 'NOTIFICATION', sourceId: 10 },
    { sourceType: 'ANNOUNCEMENT', sourceId: 20 },
  ]
  return makeItem({
    id: 'NOTIFICATION:10',
    sourceType: 'NOTIFICATION',
    sourceId: 10,
    groupCount: 2,
    groupMembers,
    canonicalRef: 'BLOG_POST:5',
    ...overrides,
  })
}

function makeLabel(overrides: Partial<InboxLabel> = {}): InboxLabel {
  return {
    id: 'label-1',
    name: 'テストラベル',
    color: '#6366f1',
    icon: null,
    sortOrder: 0,
    ...overrides,
  }
}

function makeListResponse(items: InboxItem[], hasMore = false): InboxListResponse {
  return {
    data: {
      items,
      page: 0,
      size: 20,
      totalEstimated: items.length,
      hasMore,
      truncated: false,
    },
  }
}

/** BE の byState の形。キーはカードの状態（UNREAD / READ / SNOOZED / ARCHIVED）だけで、0 件のキーは無い。 */
type ByState = Partial<Record<InboxState, number>>
type CountedTab = 'INBOX' | 'SNOOZED' | 'ARCHIVED'

/** タブの件数が n になる byState（受信箱タブの件数は未読数）。 */
const byStateOf = (tab: CountedTab, n: number): ByState => ({ [tab === 'INBOX' ? 'UNREAD' : tab]: n })

/** タブに出る件数。 */
const countOf = (store: ReturnType<typeof useInboxStore>, tab: CountedTab): number =>
  ({ INBOX: store.inboxCount, SNOOZED: store.snoozedCount, ARCHIVED: store.archivedCount })[tab]

function makeSummaryResponse(byState: ByState) {
  return { data: { byState, byPriority: {}, bySourceType: {}, truncated: false } }
}

/** BE の triage 応答（状態だけの軽量 DTO。題名などは入らない）。 */
function makeLightResponse(item: Pick<InboxItem, 'id' | 'sourceType' | 'sourceId' | 'state' | 'snoozedUntil'>) {
  return {
    data: {
      ...item, title: null, excerpt: null, priority: null, scope: null, actionUrl: null, occurredAt: null, labels: [],
    },
  } as unknown as InboxTriageResponse
}

function makeTriageResponse(item: InboxItem): InboxTriageResponse {
  return { data: item }
}

describe('useInboxStore', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    for (const fn of Object.values(apiMock)) {
      fn.mockReset()
    }
    apiMock.getSummary.mockResolvedValue(makeSummaryResponse({}))
  })

  // ──────────────────────────────────────────────
  // fetchInbox
  // ──────────────────────────────────────────────

  describe('fetchInbox', () => {
    it('正常系: items / hasMore / page が反映される', async () => {
      const items = [makeItem(), makeItem({ id: 'NOTIFICATION:2', sourceId: 2, title: '通知2' })]
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse(items, true))
      const store = useInboxStore()

      await store.fetchInbox()

      expect(store.items).toHaveLength(2)
      expect(store.hasMore).toBe(true)
      expect(store.loading).toBe(false)
      expect(store.error).toBeNull()
    })

    it('異常系: API 失敗で error が設定される', async () => {
      apiMock.getInbox.mockRejectedValueOnce({ status: 500 })
      const store = useInboxStore()

      await store.fetchInbox()

      expect(store.items).toHaveLength(0)
      expect(store.error).toBe('error.unknown')
      expect(store.loading).toBe(false)
    })

    it('401 エラーで unauthorized キーが設定される', async () => {
      apiMock.getInbox.mockRejectedValueOnce({ status: 401 })
      const store = useInboxStore()

      await store.fetchInbox()

      expect(store.error).toBe('error.unauthorized')
    })

    it('404 エラーで notFound キーが設定される', async () => {
      apiMock.getInbox.mockRejectedValueOnce({ response: { status: 404 } })
      const store = useInboxStore()

      await store.fetchInbox()

      expect(store.error).toBe('error.notFound')
    })
  })

  // ──────────────────────────────────────────────
  // fetchMore (ページング)
  // ──────────────────────────────────────────────

  describe('fetchMore', () => {
    it('正常系: 次ページのアイテムが items に追加される', async () => {
      const page0Items = [makeItem()]
      const page1Items = [makeItem({ id: 'NOTIFICATION:2', sourceId: 2, title: '2ページ目' })]
      apiMock.getInbox.mockResolvedValueOnce({
        data: { items: page0Items, page: 0, size: 20, totalEstimated: 2, hasMore: true, truncated: true },
      })
      const store = useInboxStore()
      await store.fetchInbox()
      expect(store.truncated).toBe(true)

      apiMock.getInbox.mockResolvedValueOnce({
        data: { items: page1Items, page: 1, size: 20, totalEstimated: 2, hasMore: false, truncated: false },
      })
      await store.fetchMore()

      expect(store.items).toHaveLength(2)
      expect(store.page).toBe(1)
      expect(store.hasMore).toBe(false)
      expect(store.truncated).toBe(false)
    })

    it('hasMore = false のとき fetchMore は何もしない', async () => {
      const store = useInboxStore()
      store.hasMore = false
      await store.fetchMore()
      expect(apiMock.getInbox).not.toHaveBeenCalled()
    })

    it('loading = true のとき fetchMore は何もしない', async () => {
      const store = useInboxStore()
      store.hasMore = true
      store.loading = true
      await store.fetchMore()
      expect(apiMock.getInbox).not.toHaveBeenCalled()
    })
  })

  // ──────────────────────────────────────────────
  // snooze: 楽観更新 + ロールバック
  // ──────────────────────────────────────────────

  describe('snooze', () => {
    it('正常系: 受信箱タブからカードが消える', async () => {
      const original = makeItem({ state: 'UNREAD' })
      const snoozed = makeItem({ state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([original]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.snooze.mockResolvedValueOnce(makeTriageResponse(snoozed))
      const ok = await store.snooze('NOTIFICATION', 1, '2026-06-01T12:00:00Z')

      expect(ok).toBe(true)
      expect(store.items).toEqual([])
    })

    it('異常系: API 失敗で previous にロールバックされる', async () => {
      const original = makeItem({ state: 'UNREAD' })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([original]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.snooze.mockRejectedValueOnce(new Error('API error'))
      const ok = await store.snooze('NOTIFICATION', 1, '2026-06-01T12:00:00Z')

      expect(ok).toBe(false)
      // ロールバックで元の UNREAD に戻る
      expect(store.items[0]?.state).toBe('UNREAD')
      expect(store.error).toBe('error.unknown')
    })
  })

  // ──────────────────────────────────────────────
  // archive: 楽観更新 + ロールバック
  // ──────────────────────────────────────────────

  describe('archive', () => {
    it('正常系: 受信箱タブからカードが消える', async () => {
      const original = makeItem({ state: 'UNREAD' })
      const archived = makeItem({ state: 'ARCHIVED' })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([original]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.archive.mockResolvedValueOnce(makeTriageResponse(archived))
      const ok = await store.archive('NOTIFICATION', 1)

      expect(ok).toBe(true)
      expect(store.items).toEqual([])
    })

    it('異常系: API 失敗で previous にロールバックされる', async () => {
      const original = makeItem({ state: 'UNREAD' })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([original]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.archive.mockRejectedValueOnce(new Error('API error'))
      const ok = await store.archive('NOTIFICATION', 1)

      expect(ok).toBe(false)
      expect(store.items[0]?.state).toBe('UNREAD')
    })
  })

  // ──────────────────────────────────────────────
  // unsnooze: 楽観更新 + ロールバック
  // ──────────────────────────────────────────────

  describe('unsnooze', () => {
    it('正常系: スヌーズ中タブからカードが消える', async () => {
      const original = makeItem({ state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' })
      const unsnoozed = makeItem({ state: 'UNREAD', snoozedUntil: null })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([original]))
      const store = useInboxStore()
      store.currentTab = 'SNOOZED'
      await store.fetchInbox()

      apiMock.unsnooze.mockResolvedValueOnce(makeTriageResponse(unsnoozed))
      const ok = await store.unsnooze('NOTIFICATION', 1)

      expect(ok).toBe(true)
      expect(store.items).toEqual([])
    })

    it('異常系: API 失敗で previous にロールバックされる', async () => {
      const original = makeItem({ state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([original]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.unsnooze.mockRejectedValueOnce(new Error('API error'))
      const ok = await store.unsnooze('NOTIFICATION', 1)

      expect(ok).toBe(false)
      expect(store.items[0]?.state).toBe('SNOOZED')
    })
  })

  // ──────────────────────────────────────────────
  // getters
  // ──────────────────────────────────────────────

  describe('getters', () => {
    it('inboxCount / snoozedCount / archivedCount がサマリを返す', async () => {
      apiMock.getSummary.mockResolvedValueOnce(
        makeSummaryResponse({ UNREAD: 5, READ: 7, SNOOZED: 2, ARCHIVED: 10 }),
      )
      const store = useInboxStore()
      await store.fetchSummary()

      expect(store.inboxCount).toBe(5)
      expect(store.snoozedCount).toBe(2)
      expect(store.archivedCount).toBe(10)
    })

    it.each<[string, ByState]>([
      ['既読だけ', { READ: 7, SNOOZED: 2, ARCHIVED: 10 }],
      ['1 件も無い', {}],
    ])('UNREAD のキーが無い応答（%s）では inboxCount は 0', async (_label, byState) => {
      apiMock.getSummary.mockResolvedValueOnce(makeSummaryResponse(byState))
      const store = useInboxStore()
      await store.fetchSummary()

      expect(store.inboxCount).toBe(0)
      expect(store.error).toBeNull()
    })

    it.each([
      ['data が空オブジェクト', { data: {} }],
      ['byState が欠落', { data: { byPriority: {}, bySourceType: {}, truncated: false } }],
      ['data が null', { data: null }],
      ['byState が配列', { data: { byState: [], byPriority: {}, bySourceType: {}, truncated: false } }],
    ])('契約違反のサマリ応答（%s）でもゲッターが TypeError にならず、エラーとして記録される', async (_label, body) => {
      apiMock.getSummary.mockResolvedValueOnce(body)
      const store = useInboxStore()
      await store.fetchSummary()

      expect(store.error).toBe('error.unknown')
      expect(store.summaryLoading).toBe(false)
      expect(() => store.inboxCount).not.toThrow()
      expect(store.inboxCount).toBe(0)
      expect(store.snoozedCount).toBe(0)
      expect(store.archivedCount).toBe(0)
    })

    it('不正なサマリ応答は取得済みの件数を壊さない', async () => {
      apiMock.getSummary.mockResolvedValueOnce(makeSummaryResponse({ UNREAD: 3 }))
      const store = useInboxStore()
      await store.fetchSummary()
      apiMock.getSummary.mockResolvedValueOnce({ data: {} })
      await store.fetchSummary()

      expect(store.inboxCount).toBe(3)
      expect(store.error).toBe('error.unknown')
    })

    it('サマリ未取得時は 0 を返す', () => {
      const store = useInboxStore()
      expect(store.inboxCount).toBe(0)
      expect(store.snoozedCount).toBe(0)
      expect(store.archivedCount).toBe(0)
    })
  })

  // ──────────────────────────────────────────────
  // switchTab
  // ──────────────────────────────────────────────

  describe('switchTab', () => {
    it('タブが切り替わり fetchInbox が呼ばれる', async () => {
      apiMock.getInbox.mockResolvedValue(makeListResponse([]))
      const store = useInboxStore()

      await store.switchTab('SNOOZED')

      expect(store.currentTab).toBe('SNOOZED')
      expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
    })

    it('同じタブへの切替は何もしない', async () => {
      const store = useInboxStore()
      store.currentTab = 'INBOX'
      await store.switchTab('INBOX')
      expect(apiMock.getInbox).not.toHaveBeenCalled()
    })
  })

  // ──────────────────────────────────────────────
  // Phase 2: setLabelFilter
  // ──────────────────────────────────────────────

  describe('setLabelFilter', () => {
    it('ラベルフィルタをセットして fetchInbox が呼ばれる', async () => {
      apiMock.getInbox.mockResolvedValue(makeListResponse([]))
      const store = useInboxStore()

      await store.setLabelFilter('label-1')

      expect(store.labelFilter).toBe('label-1')
      expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
    })

    it('null に設定するとフィルタが解除される', async () => {
      apiMock.getInbox.mockResolvedValue(makeListResponse([]))
      const store = useInboxStore()
      store.labelFilter = 'label-1'

      await store.setLabelFilter(null)

      expect(store.labelFilter).toBeNull()
    })
  })

  // ──────────────────────────────────────────────
  // Phase 2: ラベル CRUD
  // ──────────────────────────────────────────────

  describe('fetchLabels', () => {
    it('正常系: ラベル一覧がストアに格納される', async () => {
      const labels = [makeLabel(), makeLabel({ id: 'label-2', name: 'ラベル2' })]
      apiMock.getLabels.mockResolvedValueOnce({ data: labels })
      const store = useInboxStore()

      await store.fetchLabels()

      expect(store.labels).toHaveLength(2)
      expect(store.labelsLoading).toBe(false)
    })

    it('異常系: API 失敗で error が設定される', async () => {
      apiMock.getLabels.mockRejectedValueOnce({ status: 500 })
      const store = useInboxStore()

      await store.fetchLabels()

      expect(store.labels).toHaveLength(0)
      expect(store.error).toBe('error.unknown')
    })
  })

  describe('createLabel', () => {
    it('正常系: ラベルが labels に追加される', async () => {
      const label = makeLabel()
      apiMock.createLabel.mockResolvedValueOnce({ data: label })
      const store = useInboxStore()

      const result = await store.createLabel({ name: 'テストラベル', color: '#6366f1' })

      expect(result).toEqual(label)
      expect(store.labels).toHaveLength(1)
      expect(store.labels[0]).toEqual(label)
    })

    it('異常系: API 失敗でエラーが throw される', async () => {
      const err = { status: 422 }
      apiMock.createLabel.mockRejectedValueOnce(err)
      const store = useInboxStore()

      await expect(store.createLabel({ name: 'テスト' })).rejects.toMatchObject({ status: 422 })
      // エラー時はラベルリストに追加されない
      expect(store.labels).toHaveLength(0)
    })
  })

  describe('deleteLabel', () => {
    it('正常系: 楽観削除後 API 成功で labels から除去される', async () => {
      const label = makeLabel()
      apiMock.deleteLabel.mockResolvedValueOnce(undefined)
      const store = useInboxStore()
      store.labels = [label]

      await store.deleteLabel(label.id)

      expect(store.labels).toHaveLength(0)
    })

    it('異常系: API 失敗でエラーが throw され labels がロールバックされる', async () => {
      const label = makeLabel()
      apiMock.deleteLabel.mockRejectedValueOnce({ status: 500 })
      const store = useInboxStore()
      store.labels = [label]

      await expect(store.deleteLabel(label.id)).rejects.toMatchObject({ status: 500 })
      // ロールバックで元に戻る
      expect(store.labels).toHaveLength(1)
      expect(store.labels[0]?.id).toBe(label.id)
    })
  })

  // ──────────────────────────────────────────────
  // Phase 2: ラベル付与/解除（楽観更新）
  // ──────────────────────────────────────────────

  describe('assignLabel', () => {
    it('正常系: item.labels に楽観追加される', async () => {
      const item = makeItem()
      const label = makeLabel()
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      apiMock.assignLabel.mockResolvedValueOnce(label)
      const store = useInboxStore()
      await store.fetchInbox()
      store.labels = [label]

      const ok = await store.assignLabel('NOTIFICATION', 1, label.id)

      expect(ok).toBe(true)
      expect(store.items[0]?.labels).toHaveLength(1)
      expect(store.items[0]?.labels[0]?.id).toBe(label.id)
    })

    it('異常系: API 失敗で item.labels がロールバックされる', async () => {
      const item = makeItem()
      const label = makeLabel()
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      apiMock.assignLabel.mockRejectedValueOnce({ status: 422 })
      const store = useInboxStore()
      await store.fetchInbox()
      store.labels = [label]

      const ok = await store.assignLabel('NOTIFICATION', 1, label.id)

      expect(ok).toBe(false)
      // ロールバックで空に戻る
      expect(store.items[0]?.labels).toHaveLength(0)
    })
  })

  describe('unassignLabel', () => {
    it('正常系: item.labels からラベルが楽観削除される', async () => {
      const label = makeLabel()
      const item = makeItem({ labels: [label] })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      apiMock.unassignLabel.mockResolvedValueOnce(undefined)
      const store = useInboxStore()
      await store.fetchInbox()

      const ok = await store.unassignLabel('NOTIFICATION', 1, label.id)

      expect(ok).toBe(true)
      expect(store.items[0]?.labels).toHaveLength(0)
    })

    it('異常系: API 失敗で item.labels がロールバックされる', async () => {
      const label = makeLabel()
      const item = makeItem({ labels: [label] })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      apiMock.unassignLabel.mockRejectedValueOnce({ status: 404 })
      const store = useInboxStore()
      await store.fetchInbox()

      const ok = await store.unassignLabel('NOTIFICATION', 1, label.id)

      expect(ok).toBe(false)
      // ロールバックでラベルが元に戻る
      expect(store.items[0]?.labels).toHaveLength(1)
    })
  })

  // ──────────────────────────────────────────────
  // Phase 2: bulk 選択モード
  // ──────────────────────────────────────────────

  describe('toggleSelectionMode', () => {
    it('ON/OFF が切り替わる', () => {
      const store = useInboxStore()
      expect(store.selectionMode).toBe(false)

      store.toggleSelectionMode()
      expect(store.selectionMode).toBe(true)

      store.toggleSelectionMode()
      expect(store.selectionMode).toBe(false)
    })

    it('モード終了時に selectedKeys がクリアされる', () => {
      const store = useInboxStore()
      store.selectionMode = true
      store.selectedKeys = new Set(['NOTIFICATION:1'])

      store.toggleSelectionMode()

      expect(store.selectedKeys.size).toBe(0)
    })
  })

  describe('toggleSelect', () => {
    it('未選択キーを追加できる', () => {
      const store = useInboxStore()
      store.toggleSelect('NOTIFICATION:1')
      expect(store.selectedKeys.has('NOTIFICATION:1')).toBe(true)
    })

    it('選択済みキーを削除できる', () => {
      const store = useInboxStore()
      store.selectedKeys = new Set(['NOTIFICATION:1'])
      store.toggleSelect('NOTIFICATION:1')
      expect(store.selectedKeys.has('NOTIFICATION:1')).toBe(false)
    })
  })

  describe('runBulk', () => {
    it('正常系: bulk API を呼び結果を返す', async () => {
      apiMock.getInbox.mockResolvedValue(makeListResponse([]))
      apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })
      const store = useInboxStore()
      store.selectedKeys = new Set(['NOTIFICATION:1', 'NOTIFICATION:2'])

      const result = await store.runBulk('ARCHIVE')

      expect(result).toEqual({ processed: 2, skipped: 0 })
      expect(store.selectedKeys.size).toBe(0)
      expect(apiMock.bulkAction).toHaveBeenCalledTimes(1)
    })

    it('選択なしのとき null を返し API を呼ばない', async () => {
      const store = useInboxStore()

      const result = await store.runBulk('ARCHIVE')

      expect(result).toBeNull()
      expect(apiMock.bulkAction).not.toHaveBeenCalled()
    })

    it('異常系: API 失敗で null を返す', async () => {
      apiMock.bulkAction.mockRejectedValueOnce({ status: 500 })
      const store = useInboxStore()
      store.selectedKeys = new Set(['NOTIFICATION:1'])

      const result = await store.runBulk('ARCHIVE')

      expect(result).toBeNull()
      expect(store.error).toBe('error.unknown')
    })
  })

  // ──────────────────────────────────────────────
  // Phase 3: グループカード triage（名寄せ bulk 伝播）
  // ──────────────────────────────────────────────

  describe('Phase 3: groupCount > 1 の triage — bulk 伝播', () => {
    describe('INBOX-STORE-GRP-001: groupCount > 1 の snooze が bulkAction(SNOOZE) を呼ぶ', () => {
      it('bulkAction に action=SNOOZE と groupMembers が渡る', async () => {
        const groupItem = makeGroupItem()
        const store = useInboxStore()
        store.items = [groupItem]

        apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })

        const ok = await store.snooze('NOTIFICATION', 10, '2026-06-01T12:00:00Z')

        expect(ok).toBe(true)
        expect(apiMock.bulkAction).toHaveBeenCalledWith({
          action: 'SNOOZE',
          items: [
            { sourceType: 'NOTIFICATION', sourceId: 10 },
            { sourceType: 'ANNOUNCEMENT', sourceId: 20 },
          ],
          snoozedUntil: '2026-06-01T12:00:00Z',
        })
        // 単一 triage API は呼ばれない
        expect(apiMock.snooze).not.toHaveBeenCalled()
      })
    })

    describe('INBOX-STORE-GRP-002: groupCount > 1 の archive が bulkAction(ARCHIVE) を呼ぶ', () => {
      it('bulkAction に action=ARCHIVE と groupMembers が渡る', async () => {
        const groupItem = makeGroupItem()
        const store = useInboxStore()
        store.items = [groupItem]

        apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })

        const ok = await store.archive('NOTIFICATION', 10)

        expect(ok).toBe(true)
        expect(apiMock.bulkAction).toHaveBeenCalledWith({
          action: 'ARCHIVE',
          items: [
            { sourceType: 'NOTIFICATION', sourceId: 10 },
            { sourceType: 'ANNOUNCEMENT', sourceId: 20 },
          ],
        })
        expect(apiMock.archive).not.toHaveBeenCalled()
      })
    })

    describe('INBOX-STORE-GRP-003: groupCount > 1 の unarchive が bulkAction(UNARCHIVE) を呼ぶ', () => {
      it('bulkAction に action=UNARCHIVE と groupMembers が渡る', async () => {
        const groupItem = makeGroupItem({ state: 'ARCHIVED' })
        const store = useInboxStore()
        store.items = [groupItem]

        apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })

        const ok = await store.unarchive('NOTIFICATION', 10)

        expect(ok).toBe(true)
        expect(apiMock.bulkAction).toHaveBeenCalledWith({
          action: 'UNARCHIVE',
          items: [
            { sourceType: 'NOTIFICATION', sourceId: 10 },
            { sourceType: 'ANNOUNCEMENT', sourceId: 20 },
          ],
        })
        expect(apiMock.unarchive).not.toHaveBeenCalled()
      })
    })

    describe('INBOX-STORE-GRP-004: グループカード楽観除去', () => {
      it('archive 成功後に代表カードが items から消える', async () => {
        const groupItem = makeGroupItem()
        const otherItem = makeItem({ id: 'MENTION:99', sourceType: 'MENTION', sourceId: 99 })
        const store = useInboxStore()
        store.items = [groupItem, otherItem]

        apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })

        await store.archive('NOTIFICATION', 10)

        expect(store.items.find((i) => i.id === 'NOTIFICATION:10')).toBeUndefined()
        expect(store.items.find((i) => i.id === 'MENTION:99')).toBeDefined()
      })

      it('snooze 成功後に代表カードが items から消える', async () => {
        const groupItem = makeGroupItem()
        const store = useInboxStore()
        store.items = [groupItem]

        apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })

        await store.snooze('NOTIFICATION', 10, '2026-06-01T12:00:00Z')

        expect(store.items.find((i) => i.id === 'NOTIFICATION:10')).toBeUndefined()
      })
    })

    describe('INBOX-STORE-GRP-005: API 失敗時ロールバック', () => {
      it('archive bulkAction 失敗時に items が元に戻る', async () => {
        const groupItem = makeGroupItem()
        const store = useInboxStore()
        store.items = [groupItem]

        apiMock.bulkAction.mockRejectedValueOnce(new Error('Network Error'))

        const ok = await store.archive('NOTIFICATION', 10)

        expect(ok).toBe(false)
        expect(store.items.find((i) => i.id === 'NOTIFICATION:10')).toBeDefined()
      })

      it('snooze bulkAction 失敗時に items が元に戻る', async () => {
        const groupItem = makeGroupItem()
        const store = useInboxStore()
        store.items = [groupItem]

        apiMock.bulkAction.mockRejectedValueOnce(new Error('Network Error'))

        const ok = await store.snooze('NOTIFICATION', 10, '2026-06-01T12:00:00Z')

        expect(ok).toBe(false)
        expect(store.items.find((i) => i.id === 'NOTIFICATION:10')).toBeDefined()
      })
    })

    // ──────────────────────────────────────────────
    // Phase 3: グループ unsnooze の挙動（GRP-008）
    // ──────────────────────────────────────────────

    describe('INBOX-STORE-GRP-008: groupCount > 1 の unsnooze', () => {
      it('正常系: groupMembers 件数分 api.unsnooze が呼ばれ、その後 fetchInbox で確定する', async () => {
        const groupItem = makeGroupItem({ state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' })
        const store = useInboxStore()
        store.items = [groupItem]

        // 全メンバーの unsnooze が成功
        apiMock.unsnooze.mockResolvedValue({ data: makeItem({ state: 'UNREAD' }) })
        // fetchInbox（確定用）
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([]))

        const ok = await store.unsnooze('NOTIFICATION', 10)

        expect(ok).toBe(true)
        // groupMembers の件数（2件）分 api.unsnooze が呼ばれる
        expect(apiMock.unsnooze).toHaveBeenCalledTimes(2)
        expect(apiMock.unsnooze).toHaveBeenCalledWith('NOTIFICATION', 10)
        expect(apiMock.unsnooze).toHaveBeenCalledWith('ANNOUNCEMENT', 20)
        // その後 getInbox（fetchInbox）が走る
        expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
      })

      it('失敗系（全件失敗）: previous にロールバックし fetchInbox で再同期される', async () => {
        const groupItem = makeGroupItem({ state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' })
        const otherItem = makeItem({ id: 'MENTION:99', sourceType: 'MENTION', sourceId: 99 })
        const store = useInboxStore()
        store.items = [groupItem, otherItem]

        // 全メンバーの unsnooze が失敗
        apiMock.unsnooze.mockRejectedValue(new Error('Network Error'))
        // fetchInbox（再同期用）— 実サーバ側の状態（snoozed のまま）を返す想定
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([groupItem, otherItem]))

        const ok = await store.unsnooze('NOTIFICATION', 10)

        expect(ok).toBe(false)
        // ロールバック後に fetchInbox が走る（誤表示防止・再同期）
        expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
        // fetchInbox 後の items がサーバ返却値で上書きされている
        expect(store.items).toHaveLength(2)
      })

      it('部分失敗系: 一部成功・一部失敗でも fetchInbox で再同期される', async () => {
        const groupItem = makeGroupItem({ state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' })
        const store = useInboxStore()
        store.items = [groupItem]

        // 1件目成功、2件目失敗（部分失敗）
        apiMock.unsnooze
          .mockResolvedValueOnce({ data: makeItem({ state: 'UNREAD' }) })
          .mockRejectedValueOnce(new Error('Network Error'))
        // fetchInbox（再同期用）
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([groupItem]))

        const ok = await store.unsnooze('NOTIFICATION', 10)

        // 部分成功は成功扱い（allFailed = false）
        expect(ok).toBe(true)
        // 必ず fetchInbox で再同期される
        expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
      })
    })

    describe('CMP-270101-0901: 1 回の上限（50件）を超える束', () => {
      const UNTIL = '2099-06-01T12:00:00Z'
      const memberRefs = (count: number, from = 1): InboxItemRef[] =>
        Array.from({ length: count }, (_, i) => ({ sourceType: 'NOTIFICATION' as const, sourceId: from + i }))
      const bundle = (count: number, from = 1, overrides: Partial<InboxItem> = {}) =>
        makeItem({
          id: `NOTIFICATION:${from}`, sourceId: from, groupCount: count, groupMembers: memberRefs(count, from), ...overrides,
        })
      const sent = () => apiMock.bulkAction.mock.calls.map(([payload]) => payload as InboxBulkPayload)
      const sentIds = () => sent().map((payload) => payload.items.map((item) => item.sourceId))
      const range = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, i) => from + i)

      beforeEach(() => {
        apiMock.getSummary.mockResolvedValue(makeSummaryResponse({}))
        // BE と同じく、0 件と 50 件超は 400
        apiMock.bulkAction.mockImplementation(async (payload: InboxBulkPayload) => {
          if (payload.items.length < 1 || payload.items.length > 50) throw { status: 400 }
          return { data: { processed: payload.items.length, skipped: 0 } }
        })
      })

      it.each([
        ['archive', 'INBOX', 'ARCHIVE'],
        ['unarchive', 'ARCHIVED', 'UNARCHIVE'],
      ] as const)('%s: 50件ずつ順に全員へ送り、カードを取り除く', async (op, tab, action) => {
        const store = useInboxStore()
        store.currentTab = tab
        store.items = [bundle(120)]

        expect(await store[op]('NOTIFICATION', 1)).toBe(true)

        expect(sentIds()).toEqual([range(1, 50), range(51, 100), range(101, 120)])
        expect(sent().every((payload) => payload.action === action)).toBe(true)
        expect(store.items).toEqual([])
      })

      it('ちょうど 50 件は 1 回、51 件は 2 回に分ける', async () => {
        const store = useInboxStore()
        store.items = [bundle(50), bundle(51, 101)]

        await store.archive('NOTIFICATION', 1)
        await store.archive('NOTIFICATION', 101)

        expect(sentIds()).toEqual([range(1, 50), range(101, 150), [151]])
      })

      it('前の塊の応答を待ってから次を送る', async () => {
        let active = 0
        let most = 0
        apiMock.bulkAction.mockImplementation(async () => {
          most = Math.max(most, ++active)
          await flushPromises()
          active--
          return { data: { processed: 50, skipped: 0 } }
        })
        const store = useInboxStore()
        store.items = [bundle(120)]

        await store.archive('NOTIFICATION', 1)

        expect(sent()).toHaveLength(3)
        expect(most).toBe(1)
      })

      it.each([51, 120])('snooze（%i件）: どの塊も先頭のメンバーから始め、知らせ役を 1 回の送信と同じにする', async (count) => {
        const store = useInboxStore()
        store.items = [bundle(count)]

        expect(await store.snooze('NOTIFICATION', 1, UNTIL)).toBe(true)

        expect(sentIds().every((ids) => ids[0] === 1 && ids.length <= 50)).toBe(true)
        expect([...new Set(sentIds().flat())]).toEqual(range(1, count))
        expect(sent().every((payload) => payload.action === 'SNOOZE' && payload.snoozedUntil === UNTIL)).toBe(true)
        expect(store.items).toEqual([])
      })

      it('塊の応答に項目ごとの失敗があっても、1 回の送信と同じく成功とする', async () => {
        apiMock.bulkAction.mockResolvedValue({ data: { processed: 49, skipped: 1 } })
        const store = useInboxStore()
        store.items = [bundle(51)]

        expect(await store.archive('NOTIFICATION', 1)).toBe(true)
        expect(sent()).toHaveLength(2)
      })

      it.each([
        ['archive', 'INBOX'], ['snooze', 'INBOX'], ['unarchive', 'ARCHIVED'],
      ] as const)('%s の 2 塊目が失敗: 残りを送らず、一覧と件数を取り直して、エラーを残す', async (op, tab) => {
        const remaining = bundle(70, 51)
        apiMock.bulkAction
          .mockResolvedValueOnce({ data: { processed: 50, skipped: 0 } })
          .mockRejectedValueOnce({ status: 500 })
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([remaining]))
        apiMock.getSummary.mockResolvedValue(makeSummaryResponse(byStateOf(tab, 1)))
        const store = useInboxStore()
        store.currentTab = tab
        store.items = [bundle(120)]

        const ok = op === 'snooze' ? await store.snooze('NOTIFICATION', 1, UNTIL) : await store[op]('NOTIFICATION', 1)

        expect(ok).toBe(false)
        expect(sent()).toHaveLength(2)
        expect(store.items).toEqual([remaining])
        expect(countOf(store, tab)).toBe(1)
        expect(store.error).toBe('error.unknown')
      })

      it('2 塊目が失敗し、取り直しにも失敗したら、カードを元の位置へ戻したままにする', async () => {
        apiMock.bulkAction
          .mockResolvedValueOnce({ data: { processed: 50, skipped: 0 } })
          .mockRejectedValueOnce({ status: 500 })
        apiMock.getInbox.mockRejectedValueOnce({ status: 500 })
        const store = useInboxStore()
        store.items = [bundle(120)]

        expect(await store.archive('NOTIFICATION', 1)).toBe(false)

        expect(store.items).toEqual([bundle(120)])
        expect(store.error).toBe('error.unknown')
      })

      it('unsnooze: 全メンバーを解除し、同時に送るのは 5 件まで', async () => {
        let active = 0
        let most = 0
        apiMock.unsnooze.mockImplementation(async () => {
          most = Math.max(most, ++active)
          await flushPromises()
          active--
          return { data: makeItem() }
        })
        apiMock.getInbox.mockResolvedValue(makeListResponse([]))
        const store = useInboxStore()
        store.currentTab = 'SNOOZED'
        store.items = [bundle(51)]

        expect(await store.unsnooze('NOTIFICATION', 1)).toBe(true)

        expect(apiMock.unsnooze.mock.calls.map(([, id]) => id)).toEqual(range(1, 51))
        expect(most).toBe(5)
        expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
      })

      describe('選択モード', () => {
        const select = (...cards: InboxItem[]) => {
          apiMock.getInbox.mockResolvedValue(makeListResponse([]))
          const store = useInboxStore()
          store.items = cards
          store.selectedKeys = new Set(cards.map((card) => card.id))
          return store
        }

        it.each(['ARCHIVE', 'UNARCHIVE', 'SNOOZE'] as const)(
          '%s: 束は全員へ送り、件数は選んだカードの枚数で返す', async (action) => {
            const store = select(makeItem({ id: 'NOTIFICATION:900', sourceId: 900 }), bundle(3))

            const result = await store.runBulk(action, { snoozedUntil: UNTIL })

            expect(sentIds()).toEqual([[900, 1, 2, 3]])
            expect(result).toEqual({ processed: 2, skipped: 0 })
            expect(store.selectedKeys.size).toBe(0)
          })

        it('束をまたいで 50 件を超えたら分けて送り、同じ項目は 1 回だけ送る', async () => {
          const store = select(bundle(30), bundle(40, 21))

          expect(await store.runBulk('ARCHIVE')).toEqual({ processed: 2, skipped: 0 })

          expect(sentIds()).toEqual([range(1, 50), range(51, 60)])
        })

        it('SNOOZE: 塊をまたいだ束は、続きの塊でも自分の先頭のメンバーから始める', async () => {
          const store = select(bundle(30), bundle(40, 101))

          await store.runBulk('SNOOZE', { snoozedUntil: UNTIL })

          expect(sentIds()).toEqual([[...range(1, 30), ...range(101, 120)], [101, ...range(121, 140)]])
        })

        it('スキップが含まれるとき、合計は選んだ枚数を超えない', async () => {
          apiMock.bulkAction.mockResolvedValue({ data: { processed: 0, skipped: 3 } })
          const store = select(bundle(3), makeItem({ id: 'NOTIFICATION:900', sourceId: 900 }))

          expect(await store.runBulk('ARCHIVE')).toEqual({ processed: 0, skipped: 2 })
        })

        it('LABEL_ADD: 代表にだけ付ける（1 枚ずつの付与・解除と同じ対象。全員に付けるとカードから外せなくなる）', async () => {
          const store = select(bundle(3))

          expect(await store.runBulk('LABEL_ADD', { labelId: 'label-1' })).toEqual({ processed: 1, skipped: 0 })

          expect(sentIds()).toEqual([[1]])
        })

        it('2 塊目が失敗: null を返し、一覧と件数を取り直し、残っているカードだけを選択したままにする', async () => {
          const done = bundle(50)
          const left = bundle(10, 101)
          const store = select(done, left)
          apiMock.bulkAction
            .mockResolvedValueOnce({ data: { processed: 50, skipped: 0 } })
            .mockRejectedValueOnce({ status: 500 })
          apiMock.getInbox.mockResolvedValue(makeListResponse([left]))
          apiMock.getSummary.mockResolvedValue(makeSummaryResponse({ UNREAD: 1 }))

          expect(await store.runBulk('ARCHIVE')).toBeNull()

          expect(store.items).toEqual([left])
          expect([...store.selectedKeys]).toEqual([left.id])
          expect(store.inboxCount).toBe(1)
          expect(store.error).toBe('error.unknown')
        })
      })
    })

    describe('INBOX-STORE-GRP-006: groupCount <= 1 は単一 triage（回帰）', () => {
      it('snooze: groupCount=1 のとき単一 triage API を呼ぶ', async () => {
        const singleItem = makeItem({ groupCount: 1 })
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([singleItem]))
        const store = useInboxStore()
        await store.fetchInbox()

        apiMock.snooze.mockResolvedValueOnce(
          makeTriageResponse({ ...singleItem, state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' }),
        )

        await store.snooze('NOTIFICATION', 1, '2026-06-01T12:00:00Z')

        expect(apiMock.snooze).toHaveBeenCalledWith('NOTIFICATION', 1, '2026-06-01T12:00:00Z')
        expect(apiMock.bulkAction).not.toHaveBeenCalled()
      })

      it('archive: groupCount=1 のとき単一 triage API を呼ぶ', async () => {
        const singleItem = makeItem({ groupCount: 1 })
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([singleItem]))
        const store = useInboxStore()
        await store.fetchInbox()

        apiMock.archive.mockResolvedValueOnce(makeTriageResponse({ ...singleItem, state: 'ARCHIVED' }))

        await store.archive('NOTIFICATION', 1)

        expect(apiMock.archive).toHaveBeenCalledWith('NOTIFICATION', 1)
        expect(apiMock.bulkAction).not.toHaveBeenCalled()
      })
    })

    describe('INBOX-STORE-GRP-007: groupCount 未定義（旧BE互換）は単一 triage（回帰）', () => {
      it('snooze: groupCount フィールドなし → 単一 triage API を呼ぶ', async () => {
        // groupCount フィールドなし（旧 BE）
        const legacyItem = makeItem()
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([legacyItem]))
        const store = useInboxStore()
        await store.fetchInbox()

        apiMock.snooze.mockResolvedValueOnce(
          makeTriageResponse({ ...legacyItem, state: 'SNOOZED', snoozedUntil: '2026-06-01T12:00:00Z' }),
        )

        await store.snooze('NOTIFICATION', 1, '2026-06-01T12:00:00Z')

        expect(apiMock.snooze).toHaveBeenCalledTimes(1)
        expect(apiMock.bulkAction).not.toHaveBeenCalled()
      })

      it('archive: groupCount フィールドなし → 単一 triage API を呼ぶ', async () => {
        const legacyItem = makeItem()
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([legacyItem]))
        const store = useInboxStore()
        await store.fetchInbox()

        apiMock.archive.mockResolvedValueOnce(makeTriageResponse({ ...legacyItem, state: 'ARCHIVED' }))

        await store.archive('NOTIFICATION', 1)

        expect(apiMock.archive).toHaveBeenCalledTimes(1)
        expect(apiMock.bulkAction).not.toHaveBeenCalled()
      })
    })
  })

  // ──────────────────────────────────────────────
  // CMP-261231-2120: 操作後の一覧・件数の整合
  // ──────────────────────────────────────────────

  describe('CMP-261231-2120: 単独カードの操作後の一覧', () => {
    const FUTURE = '2099-06-01T12:00:00Z'
    const rows = (...ids: number[]) => ids.map((n) => makeItem({ id: `NOTIFICATION:${n}`, sourceId: n, title: `通知${n}` }))
    const ids = (items: InboxItem[]) => items.map((i) => i.sourceId)
    type Op = 'snooze' | 'unsnooze' | 'archive' | 'unarchive'
    const run = (store: ReturnType<typeof useInboxStore>, op: Op, id = 2) =>
      op === 'snooze' ? store.snooze('NOTIFICATION', id, FUTURE) : store[op]('NOTIFICATION', id)

    it.each([
      ['INBOX', 'snooze'], ['INBOX', 'archive'],
      ['SNOOZED', 'unsnooze'], ['SNOOZED', 'archive'],
      ['ARCHIVED', 'unarchive'],
    ] as const)('%s タブの %s: カードが消え、空の行を残さず、件数を取り直す', async (tab, op) => {
      const store = useInboxStore()
      store.currentTab = tab
      store.items = rows(1, 2, 3)
      store.summaryByState = byStateOf(tab, 3)
      apiMock[op].mockResolvedValueOnce(
        makeLightResponse({ id: 'NOTIFICATION:2', sourceType: 'NOTIFICATION', sourceId: 2, state: 'UNREAD', snoozedUntil: null }),
      )
      apiMock.getSummary.mockResolvedValue(makeSummaryResponse(byStateOf(tab, 2)))

      expect(await run(store, op)).toBe(true)
      await flushPromises()

      expect(ids(store.items)).toEqual([1, 3])
      expect(countOf(store, tab)).toBe(2)
    })

    it.each(['snooze', 'unsnooze', 'archive', 'unarchive'] as const)(
      '%s の失敗: 元の位置へ戻し、エラーを残し、件数は取り直さない',
      async (op) => {
        const store = useInboxStore()
        store.currentTab = op === 'unsnooze' ? 'SNOOZED' : op === 'unarchive' ? 'ARCHIVED' : 'INBOX'
        store.items = rows(1, 2, 3)
        apiMock[op].mockRejectedValueOnce({ status: 500 })

        const pending = run(store, op)
        expect(ids(store.items)).toEqual([1, 3])
        expect(await pending).toBe(false)
        await flushPromises()

        expect(ids(store.items)).toEqual([1, 2, 3])
        expect(store.items[1]?.title).toBe('通知2')
        expect(store.error).toBe('error.unknown')
        expect(apiMock.getSummary).not.toHaveBeenCalled()
      },
    )

    it('スヌーズ中タブでの再スヌーズ: カードは残り、題名を保ったまま時刻だけ変わる', async () => {
      const store = useInboxStore()
      store.currentTab = 'SNOOZED'
      store.items = [makeItem({ state: 'SNOOZED', snoozedUntil: '2099-01-01T00:00:00Z' })]
      apiMock.snooze.mockResolvedValueOnce(
        makeLightResponse({ id: 'NOTIFICATION:1', sourceType: 'NOTIFICATION', sourceId: 1, state: 'SNOOZED', snoozedUntil: FUTURE }),
      )

      expect(await store.snooze('NOTIFICATION', 1, FUTURE)).toBe(true)

      expect(store.items).toEqual([makeItem({ state: 'SNOOZED', snoozedUntil: FUTURE })])
    })

    it('件数の取り直しに失敗しても、操作は成功のまま', async () => {
      const store = useInboxStore()
      store.items = rows(1)
      apiMock.archive.mockResolvedValueOnce(makeTriageResponse(rows(1)[0]!))
      apiMock.getSummary.mockRejectedValue({ status: 500 })

      expect(await store.archive('NOTIFICATION', 1)).toBe(true)
      await flushPromises()

      expect(store.items).toEqual([])
    })

    it('同時に操作した 2 枚の片方だけ失敗しても、成功した方は戻らない', async () => {
      const store = useInboxStore()
      store.items = rows(1, 2, 3)
      let fail!: (reason: unknown) => void
      apiMock.archive.mockReturnValueOnce(new Promise((_, reject) => { fail = reject }))
        .mockResolvedValueOnce(makeTriageResponse(rows(1)[0]!))

      const failing = store.archive('NOTIFICATION', 2)
      await store.archive('NOTIFICATION', 1)
      fail({ status: 500 })
      await failing

      expect(ids(store.items)).toEqual([2, 3])
    })

    it('操作中にタブを切り替えたあとで失敗しても、前のタブの一覧を持ち込まない', async () => {
      const store = useInboxStore()
      store.items = rows(1, 2)
      let fail!: (reason: unknown) => void
      apiMock.archive.mockReturnValueOnce(new Promise((_, reject) => { fail = reject }))
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse(rows(9)))

      const failing = store.archive('NOTIFICATION', 2)
      await store.switchTab('SNOOZED')
      fail({ status: 500 })
      await failing

      expect(ids(store.items)).toEqual([9])
    })

    it('続きがあるとき: 消した分を補い、次のページで取りこぼしも重複も出さない', async () => {
      let server = rows(...Array.from({ length: 45 }, (_, i) => i + 1))
      apiMock.getInbox.mockImplementation(async ({ page, size }: { page: number; size: number }) => ({
        data: {
          items: server.slice(page * size, (page + 1) * size), page, size,
          totalEstimated: server.length, hasMore: server.length > (page + 1) * size, truncated: false,
        },
      }))
      apiMock.archive.mockImplementation(async (_: string, id: number) => {
        server = server.filter((i) => i.sourceId !== id)
        return makeTriageResponse(rows(id)[0]!)
      })
      const store = useInboxStore()
      await store.fetchInbox()

      for (let id = 1; id <= 20; id++) {
        await store.archive('NOTIFICATION', id)
        await flushPromises()
      }
      expect(ids(store.items)).toEqual(ids(server.slice(0, 20)))

      while (store.hasMore) await store.fetchMore()
      expect(ids(store.items)).toEqual(ids(server))
    })

    it('補充に失敗して一覧が空になっても、「もっと読む」で続きを読める', async () => {
      const store = useInboxStore()
      store.items = rows(1)
      store.hasMore = true
      apiMock.archive.mockResolvedValueOnce(makeTriageResponse(rows(1)[0]!))
      apiMock.getInbox.mockRejectedValueOnce({ status: 500 }).mockResolvedValueOnce(makeListResponse(rows(2)))

      expect(await store.archive('NOTIFICATION', 1)).toBe(true)
      await flushPromises()
      expect(store.hasMore).toBe(true)

      await store.fetchMore()
      expect(ids(store.items)).toEqual([2])
    })

    it('グループカードでも件数を取り直す', async () => {
      const store = useInboxStore()
      store.items = [makeGroupItem()]
      apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 2, skipped: 0 } })

      await store.snooze('NOTIFICATION', 10, FUTURE)
      await flushPromises()

      expect(apiMock.getSummary).toHaveBeenCalledTimes(1)
    })

    it.each([['SNOOZE', 1], ['ARCHIVE', 1], ['LABEL_ADD', 0]] as const)(
      '一括 %s: 件数の取り直しは %i 回',
      async (action, times) => {
        const store = useInboxStore()
        store.selectedKeys = new Set(['NOTIFICATION:1'])
        apiMock.bulkAction.mockResolvedValueOnce({ data: { processed: 1, skipped: 0 } })
        apiMock.getInbox.mockResolvedValue(makeListResponse([]))

        await store.runBulk(action)
        await flushPromises()

        expect(apiMock.getSummary).toHaveBeenCalledTimes(times)
      },
    )
  })

  // ──────────────────────────────────────────────
  // CMP-261231-2120: 応答待ちのあいだに一覧が変わったとき
  // ──────────────────────────────────────────────

  describe('CMP-261231-2120: 応答待ちのあいだの一覧の変化', () => {
    const rows = (...ids: number[]) => ids.map((n) => makeItem({ id: `NOTIFICATION:${n}`, sourceId: n, title: `通知${n}` }))
    const ids = (items: InboxItem[]) => items.map((i) => i.sourceId)
    const label = { id: 'label-1', name: '要返信', color: '#ef4444', icon: null, sortOrder: 0 }

    function deferred<T>() {
      let resolve!: (value: T) => void
      let reject!: (reason: unknown) => void
      const promise = new Promise<T>((done, fail) => { resolve = done; reject = fail })
      return { promise, resolve, reject }
    }

    /** 件数 total のサーバー。gate に入れた約束が済むまで一覧の応答を止める（中身は応答する時点のもの）。 */
    function serve(total: number) {
      const server = { items: rows(...Array.from({ length: total }, (_, i) => i + 1)), gates: [] as Promise<unknown>[] }
      apiMock.getInbox.mockImplementation(async ({ page, size }: { page: number; size: number }) => {
        await server.gates.shift()
        return {
          data: {
            items: server.items.slice(page * size, (page + 1) * size), page, size,
            totalEstimated: server.items.length, hasMore: server.items.length > (page + 1) * size, truncated: false,
          },
        }
      })
      return server
    }

    async function loaded(pages: number) {
      const store = useInboxStore()
      await store.fetchInbox()
      for (let i = 1; i < pages; i++) await store.fetchMore()
      apiMock.getInbox.mockClear()
      return store
    }

    async function expectNoGap(store: ReturnType<typeof useInboxStore>, server: { items: InboxItem[] }) {
      expect(ids(store.items)).toEqual(ids(server.items.slice(0, store.items.length)))
      while (store.hasMore) await store.fetchMore()
      expect(ids(store.items)).toEqual(ids(server.items))
    }

    it.each(['一覧の取得中', '一覧の取得後'])('保管の応答前にフィルタを変え、%sに応答が来ても、途中のページが抜けない', async (when) => {
      const server = serve(100)
      const store = await loaded(3)
      const archive = deferred<unknown>()
      const list = deferred<undefined>()
      apiMock.archive.mockReturnValueOnce(archive.promise)

      const archiving = store.archive('NOTIFICATION', 1)
      server.gates.push(list.promise)
      const filtering = store.setPriorityFilter(['NORMAL'])
      if (when === '一覧の取得後') {
        list.resolve(undefined)
        await filtering
      }
      server.items = server.items.filter((i) => i.sourceId !== 1)
      archive.resolve({})
      await archiving
      list.resolve(undefined)
      await filtering
      await flushPromises()

      expect(apiMock.getInbox).toHaveBeenCalledTimes(1)
      await expectNoGap(store, server)
    })

    it('補充の応答前にフィルタを変えたら、補充の応答を捨てる', async () => {
      const server = serve(100)
      const store = await loaded(3)
      const refill = deferred<undefined>()
      server.gates.push(refill.promise)
      apiMock.archive.mockImplementationOnce(async () => {
        server.items = server.items.filter((i) => i.sourceId !== 1)
      })

      await store.archive('NOTIFICATION', 1)
      await store.setPriorityFilter(['NORMAL'])
      refill.resolve(undefined)
      await flushPromises()

      expect(store.items).toHaveLength(20)
      await expectNoGap(store, server)
    })

    it('「もっと読む」の取得中に保管しても、ページの境目が抜けない', async () => {
      const server = serve(60)
      const store = await loaded(1)
      const more = deferred<undefined>()
      const next = deferred<undefined>()
      server.gates.push(more.promise, next.promise)
      apiMock.archive.mockImplementationOnce(async () => {
        server.items = server.items.filter((i) => i.sourceId !== 1)
      })

      const loadingMore = store.fetchMore()
      await store.archive('NOTIFICATION', 1)
      more.resolve(undefined)
      await flushPromises()
      next.resolve(undefined)
      await loadingMore
      await flushPromises()

      expect(store.loading).toBe(false)
      await expectNoGap(store, server)
    })

    it('提案ラベルの応答前に別のカードを保管しても、保管したカードは戻らず、ラベルは正しいカードに付く', async () => {
      const store = useInboxStore()
      store.items = rows(1, 2, 3)
      const suggest = deferred<unknown>()
      apiMock.suggestApply.mockReturnValueOnce(suggest.promise)
      apiMock.archive.mockResolvedValueOnce({})

      const applying = store.suggestApply('NOTIFICATION', 3, { suggestionKey: 'NEEDS_REPLY', color: '#ef4444' } as never, '要返信')
      await store.archive('NOTIFICATION', 1)
      suggest.resolve(label)

      expect(await applying).toBe(true)
      expect(ids(store.items)).toEqual([2, 3])
      expect(store.items.map((i) => i.labels)).toEqual([[], [label]])
      expect(store.error).toBeNull()
    })

    it('提案ラベルの応答前にそのカード自身を保管しても、成功のまま', async () => {
      const store = useInboxStore()
      store.items = rows(1)
      const suggest = deferred<unknown>()
      apiMock.suggestApply.mockReturnValueOnce(suggest.promise)
      apiMock.archive.mockResolvedValueOnce({})

      const applying = store.suggestApply('NOTIFICATION', 1, { suggestionKey: 'NEEDS_REPLY', color: '#ef4444' } as never, '要返信')
      await store.archive('NOTIFICATION', 1)
      suggest.resolve(label)

      expect(await applying).toBe(true)
      expect(store.items).toEqual([])
      expect(store.labels).toEqual([label])
    })

    it.each(['suggestApply', 'assignLabel', 'unassignLabel'] as const)(
      '%s の失敗: 待っているあいだに保管したカードは戻さず、対象のカードだけを戻す',
      async (op) => {
        const suggestion = { suggestionKey: 'NEEDS_REPLY', color: '#ef4444' } as never
        const store = useInboxStore()
        store.labels = [label]
        const target = { ...rows(2)[0]!, labels: op === 'unassignLabel' ? [label] : [], suggestedLabels: [suggestion] }
        store.items = [rows(1)[0]!, target, rows(3)[0]!]
        const response = deferred<unknown>()
        apiMock[op].mockReturnValueOnce(response.promise)
        apiMock.archive.mockResolvedValueOnce({})

        const applying = op === 'suggestApply'
          ? store.suggestApply('NOTIFICATION', 2, suggestion, '要返信')
          : store[op]('NOTIFICATION', 2, label.id)
        await store.archive('NOTIFICATION', 1)
        response.reject({ status: 500 })

        expect(await applying).toBe(false)
        expect(store.items).toEqual([target, rows(3)[0]])
      },
    )
  })

  // ──────────────────────────────────────────────
  // suggestApply (wave3b): 自動ラベリング提案付与 楽観更新 + ロールバック
  // ──────────────────────────────────────────────

  describe('suggestApply', () => {
    /** 提案付きアイテムを生成するヘルパー。 */
    function makeItemWithSuggestion(suggestion: SuggestedLabel): InboxItem {
      return makeItem({ suggestedLabels: [suggestion] })
    }

    const suggestion: SuggestedLabel = {
      suggestionKey: 'REPLY_NEEDED',
      color: '#ef4444',
      existingLabelId: null,
    }

    it('正常系: 楽観的に仮ラベルが追加され、API 成功で id が確定する', async () => {
      const item = makeItemWithSuggestion(suggestion)
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      const store = useInboxStore()
      await store.fetchInbox()

      const returnedLabel: InboxLabel = {
        id: 'label-returned',
        name: '要返信',
        color: '#ef4444',
        icon: null,
        sortOrder: 0,
      }
      apiMock.suggestApply.mockResolvedValueOnce(returnedLabel)

      const ok = await store.suggestApply('NOTIFICATION', 1, suggestion, '要返信')

      expect(ok).toBe(true)
      // ラベルが付与されている
      expect(store.items[0]?.labels).toHaveLength(1)
      expect(store.items[0]?.labels[0]?.id).toBe('label-returned')
      expect(store.items[0]?.labels[0]?.name).toBe('要返信')
      // 提案は除去されている
      expect(store.items[0]?.suggestedLabels).toHaveLength(0)
    })

    it('正常系: API に正しい引数が渡される', async () => {
      const item = makeItemWithSuggestion(suggestion)
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      const store = useInboxStore()
      await store.fetchInbox()

      const returnedLabel: InboxLabel = {
        id: 'label-ok',
        name: '要返信',
        color: '#ef4444',
        icon: null,
        sortOrder: 0,
      }
      apiMock.suggestApply.mockResolvedValueOnce(returnedLabel)

      await store.suggestApply('NOTIFICATION', 1, suggestion, '要返信')

      expect(apiMock.suggestApply).toHaveBeenCalledWith('NOTIFICATION', 1, '要返信', '#ef4444')
    })

    it('正常系: ストアの labels マスターに返却ラベルが追加される（重複なし）', async () => {
      const item = makeItemWithSuggestion(suggestion)
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      const store = useInboxStore()
      await store.fetchInbox()

      const returnedLabel: InboxLabel = {
        id: 'new-label',
        name: '要返信',
        color: '#ef4444',
        icon: null,
        sortOrder: 0,
      }
      apiMock.suggestApply.mockResolvedValueOnce(returnedLabel)

      await store.suggestApply('NOTIFICATION', 1, suggestion, '要返信')

      expect(store.labels.some((l) => l.id === 'new-label')).toBe(true)
    })

    it('正常系: ラベルが既にストアにある場合は重複追加しない', async () => {
      const item = makeItemWithSuggestion(suggestion)
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      const store = useInboxStore()
      await store.fetchInbox()

      const existingLabel: InboxLabel = {
        id: 'existing-label',
        name: '要返信',
        color: '#ef4444',
        icon: null,
        sortOrder: 0,
      }
      // 事前にストアに追加しておく
      store.labels.push(existingLabel)
      apiMock.suggestApply.mockResolvedValueOnce(existingLabel)

      await store.suggestApply('NOTIFICATION', 1, suggestion, '要返信')

      // 重複は追加されない
      expect(store.labels.filter((l) => l.id === 'existing-label')).toHaveLength(1)
    })

    it('異常系: API 失敗でロールバック・error がセットされる', async () => {
      const item = makeItemWithSuggestion(suggestion)
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.suggestApply.mockRejectedValueOnce({ status: 500 })

      const ok = await store.suggestApply('NOTIFICATION', 1, suggestion, '要返信')

      expect(ok).toBe(false)
      // ロールバック: 元の状態（ラベルなし・提案あり）に戻る
      expect(store.items[0]?.labels).toHaveLength(0)
      expect(store.items[0]?.suggestedLabels).toHaveLength(1)
      expect(store.items[0]?.suggestedLabels?.[0]?.suggestionKey).toBe('REPLY_NEEDED')
      expect(store.error).toBe('error.unknown')
    })

    it('異常系: 上限超過（4xx）でもロールバックされる', async () => {
      const item = makeItemWithSuggestion(suggestion)
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([item]))
      const store = useInboxStore()
      await store.fetchInbox()

      apiMock.suggestApply.mockRejectedValueOnce({ status: 422 })

      const ok = await store.suggestApply('NOTIFICATION', 1, suggestion, '要返信')

      expect(ok).toBe(false)
      // ロールバックで提案は元に戻る
      expect(store.items[0]?.suggestedLabels).toHaveLength(1)
    })
  })

  // ──────────────────────────────────────────────
  // CMP-270101-0902: ログアウトでの破棄・サマリの追い越し
  // ──────────────────────────────────────────────

  describe('CMP-270101-0902: clear（ログアウト時の破棄）', () => {
    function deferred<T>() {
      let resolve!: (value: T) => void
      const promise = new Promise<T>((r) => { resolve = r })
      return { promise, resolve }
    }
    const LABEL: InboxLabel = { id: 'L1', name: 'A のラベル', color: null, icon: null, sortOrder: 0 }

    it('一覧・件数・ラベル・絞り込み・選択をすべて初期状態へ戻す', () => {
      const store = useInboxStore()
      const snapshot = () => {
        const { listGeneration, summaryRequestId, sessionGeneration, ...rest } = JSON.parse(JSON.stringify(store.$state))
        void [listGeneration, summaryRequestId, sessionGeneration]
        return rest
      }
      const initial = snapshot()
      store.items = [makeItem()]
      store.summaryByState = { UNREAD: 5 }
      store.summaryByPriority = { HIGH: 1 }
      store.summaryBySourceType = { NOTIFICATION: 1 }
      store.labels = [LABEL]
      store.labelFilter = 'L1'
      store.currentTab = 'ARCHIVED'
      store.hasMore = true
      store.toggleSelectionMode()
      store.toggleSelect('NOTIFICATION:1')

      store.clear()

      expect(snapshot()).toEqual(initial)
      expect(store.selectedKeys.size).toBe(0)
    })

    // 最初の要求（番号 1）が残っている場合も含め、番号が戻って一致しないことを確かめる
    it.each([1, 3])('%i 回目の一覧・件数・ラベルの応答がログアウト後に届いても空のまま', async (times) => {
      const store = useInboxStore()
      for (let i = 1; i < times; i++) {
        apiMock.getInbox.mockResolvedValueOnce(makeListResponse([]))
        await Promise.all([store.fetchInbox(), store.fetchSummary()])
      }
      const list = deferred<InboxListResponse>()
      const summary = deferred<ReturnType<typeof makeSummaryResponse>>()
      const labels = deferred<{ data: InboxLabel[] }>()
      apiMock.getInbox.mockReturnValueOnce(list.promise)
      apiMock.getSummary.mockReturnValueOnce(summary.promise)
      apiMock.getLabels.mockReturnValueOnce(labels.promise)
      const pending = Promise.all([store.fetchInbox(), store.fetchSummary(), store.fetchLabels()])

      store.clear()
      list.resolve(makeListResponse([makeItem()], true))
      summary.resolve(makeSummaryResponse({ UNREAD: 5 }))
      labels.resolve({ data: [LABEL] })
      await pending

      expect(store.items).toEqual([])
      expect(store.hasMore).toBe(false)
      expect(store.inboxCount).toBe(0)
      expect(store.labels).toEqual([])
      expect([store.loading, store.summaryLoading, store.labelsLoading]).toEqual([false, false, false])
    })

    it('前の利用者の応答が、次の利用者の取得中・取得後に届いても上書きしない', async () => {
      const store = useInboxStore()
      const oldList = deferred<InboxListResponse>()
      const oldSummary = deferred<ReturnType<typeof makeSummaryResponse>>()
      apiMock.getInbox.mockReturnValueOnce(oldList.promise)
      apiMock.getSummary.mockReturnValueOnce(oldSummary.promise)
      const pending = Promise.all([store.fetchInbox(), store.fetchSummary()])
      store.clear()

      const mine = makeItem({ id: 'NOTIFICATION:9', sourceId: 9 })
      apiMock.getInbox.mockResolvedValueOnce(makeListResponse([mine]))
      apiMock.getSummary.mockResolvedValueOnce(makeSummaryResponse({ UNREAD: 1 }))
      await Promise.all([store.fetchInbox(), store.fetchSummary()])
      oldList.resolve(makeListResponse([makeItem()]))
      oldSummary.resolve(makeSummaryResponse({ UNREAD: 5 }))
      await pending

      expect(store.items).toEqual([mine])
      expect(store.inboxCount).toBe(1)
    })

    it('ログアウト前に始めた保管が後から成功しても、次の利用者の一覧に触らず、件数も取りに行かない', async () => {
      const store = useInboxStore()
      const shared = makeItem({ id: 'ANNOUNCEMENT:1', sourceType: 'ANNOUNCEMENT', sourceId: 1 })
      store.items = [shared]
      const archive = deferred<InboxTriageResponse>()
      apiMock.archive.mockReturnValueOnce(archive.promise)
      const pending = store.archive('ANNOUNCEMENT', 1)
      store.clear()
      store.items = [shared]

      archive.resolve(makeTriageResponse(shared))
      await pending

      expect(store.items).toEqual([shared])
      expect(apiMock.getSummary).not.toHaveBeenCalled()
    })

    it.each(['create', 'update', 'suggest'] as const)('ログアウト前に始めたラベルの %s が後から成功しても、ラベルを足さない', async (op) => {
      const store = useInboxStore()
      store.labels = [LABEL]
      const label = deferred<unknown>()
      const api = { create: apiMock.createLabel, update: apiMock.updateLabel, suggest: apiMock.suggestApply }[op]
      api.mockReturnValueOnce(label.promise)
      const pending = {
        create: () => store.createLabel({ name: 'A' }),
        update: () => store.updateLabel('L1', { name: 'A' }),
        suggest: () =>
          store.suggestApply('NOTIFICATION', 1, { suggestionKey: 'URGENT', color: '#f00', existingLabelId: null }, 'A'),
      }[op]()
      store.clear()
      label.resolve(op === 'suggest' ? LABEL : { data: LABEL })
      await pending

      expect(store.labels).toEqual([])
    })
  })

  describe('CMP-270101-0902: 続けて件数を取り直したとき', () => {
    it('先に出した要求の応答が後から届いても、新しい件数を上書きしない', async () => {
      const store = useInboxStore()
      let resolveOld!: (value: ReturnType<typeof makeSummaryResponse>) => void
      apiMock.getSummary
        .mockReturnValueOnce(new Promise((resolve) => { resolveOld = resolve }))
        .mockResolvedValueOnce(makeSummaryResponse({ UNREAD: 1 }))
      const old = store.fetchSummary()
      await store.fetchSummary()
      resolveOld(makeSummaryResponse({ UNREAD: 2 }))
      await old

      expect(store.inboxCount).toBe(1)
    })

    it('失敗しても呼び出し元へ例外を出さず、件数を保つ', async () => {
      const store = useInboxStore()
      store.summaryByState = { UNREAD: 3 }
      apiMock.getSummary.mockRejectedValueOnce({ status: 500 })

      await expect(store.fetchSummary()).resolves.toBeUndefined()
      expect(store.inboxCount).toBe(3)
    })
  })
})
