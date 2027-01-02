import dayjs from 'dayjs'
import { defineStore } from 'pinia'
import type {
  CreateLabelPayload,
  InboxBulkAction,
  InboxBulkItem,
  InboxItem,
  InboxLabel,
  InboxListParams,
  InboxPriority,
  InboxSourceType,
  InboxState,
  InboxStateFilter,
  InboxSummaryByState,
  SuggestedLabel,
  UpdateLabelPayload,
} from '~/types/inbox'

/**
 * F04.11 統合通知インボックス — Pinia ストア。
 *
 * 楽観更新＋失敗ロールバックパターン（useActionMemoStore の createMemo / deleteMemo を手本）。
 * snooze / archive は即 state を書換え → API 失敗で previous にロールバック。
 * TZ 補助は useAuthStore の timezone を借り dayjs().tz(timezone) でプリセット日時計算。
 *
 * 設計書: docs/features/F04.11_notification_inbox/02_api_design.md §3.3 / 04_security_operations.md
 */

/** 一覧の 1 ページの件数。 */
const PAGE_SIZE = 20

/** 一括操作 1 回で送れる件数（BE の BulkInboxRequest の上限と同じ）。 */
const BULK_MAX_ITEMS = 50

/** まとまりのスヌーズ解除で同時に送る件数。 */
const UNSNOOZE_CONCURRENCY = 5

/** 分けて送った一括操作が途中で失敗した（先に送った分は BE に反映済み）。 */
class PartialBulkError extends Error {
  constructor(readonly reason: unknown) {
    super('inbox bulk action failed after some chunks were applied')
  }
}

/**
 * カードごとのメンバーを、一括操作 1 回分ずつに分ける（同じ項目は 1 回だけ入れる）。
 *
 * repeatHead を指定すると、カードが次の回へまたがるとき、その先頭のメンバーを次の回の先頭にも入れる。
 */
function chunkMembers(cards: InboxBulkItem[][], repeatHead: boolean): InboxBulkItem[][] {
  const chunks: InboxBulkItem[][] = []
  const seen = new Set<string>()
  let current: InboxBulkItem[] = []
  for (const members of cards) {
    let head: InboxBulkItem | null = null
    for (const member of members) {
      const key = `${member.sourceType}:${member.sourceId}`
      if (seen.has(key)) continue
      seen.add(key)
      if (current.length === BULK_MAX_ITEMS) {
        chunks.push(current)
        current = repeatHead && head ? [head] : []
      }
      current.push(member)
      head ??= member
    }
  }
  if (current.length > 0) chunks.push(current)
  return chunks
}

export type InboxSnoozePreset = 'in3h' | 'tonight' | 'tomorrowMorning' | 'nextWeek'

interface InboxStoreState {
  /** 一覧（現在タブに対応したアイテム配列）。 */
  items: InboxItem[]
  /** 状態別件数サマリ（0 件の状態はキーが無い）。 */
  summaryByState: InboxSummaryByState
  /** 緊急度別件数サマリ。 */
  summaryByPriority: Record<string, number>
  /** 種類別件数サマリ。 */
  summaryBySourceType: Record<string, number>
  /** 現在表示しているタブ。 */
  currentTab: InboxStateFilter
  /** 緊急度フィルタ（複数選択可）。 */
  priorityFilter: InboxPriority[]
  /** 種類フィルタ（複数選択可）。 */
  sourceTypeFilter: InboxSourceType[]
  /** ラベル絞り込み（単一）。 */
  labelFilter: string | null
  /** 現在のページ番号（0始まり）。 */
  page: number
  /** 次ページがあるか。 */
  hasMore: boolean
  /** 件数が上限を超え、BE が全件を読めていないか（画面に案内を出す）。 */
  truncated: boolean
  /** 概算総件数。 */
  totalEstimated: number
  /** 一覧取得中フラグ。 */
  loading: boolean
  /** 一覧を先頭から取り直した世代。古い世代の応答やロールバックを、新しい一覧へ混ぜないために使う。 */
  listGeneration: number
  /** いまの一覧から操作で取り除いたカードの ID。行き違いで届いた古い応答で復活させない。 */
  removedIds: string[]
  /** 直近のサマリ取得の番号（遅れて届いた古い応答を捨てる）。 */
  summaryRequestId: number
  /** サマリ取得中フラグ。 */
  summaryLoading: boolean
  /** ログアウトで破棄した回数。前の利用者の操作の結果を、次の利用者の状態へ書き戻さないために使う。 */
  sessionGeneration: number
  /** 直近のエラー（表示用 i18n キー or メッセージ）。 */
  error: string | null
  // ─── Phase 2 追加 ───────────────────────────
  /** ユーザーのラベル一覧。 */
  labels: InboxLabel[]
  /** ラベル取得中フラグ。 */
  labelsLoading: boolean
  // bulk 選択モード
  /** bulk 選択モード ON/OFF。 */
  selectionMode: boolean
  /** 選択中のアイテムキー集合（"sourceType:sourceId" 形式）。 */
  selectedKeys: Set<string>
}

/** 件数マップ（`{ KEY: 件数 }`）の形か。配列・null・undefined は不可。 */
function isCountMap(value: unknown): value is Record<string, number> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

export const useInboxStore = defineStore('inbox', {
  state: (): InboxStoreState => ({
    items: [],
    summaryByState: {},
    summaryByPriority: {},
    summaryBySourceType: {},
    currentTab: 'INBOX',
    priorityFilter: [],
    sourceTypeFilter: [],
    labelFilter: null,
    page: 0,
    hasMore: false,
    truncated: false,
    totalEstimated: 0,
    loading: false,
    listGeneration: 0,
    removedIds: [],
    summaryRequestId: 0,
    summaryLoading: false,
    sessionGeneration: 0,
    error: null,
    // Phase 2
    labels: [],
    labelsLoading: false,
    selectionMode: false,
    selectedKeys: new Set<string>(),
  }),

  getters: {
    /** 受信箱の未読件数（受信箱タブ・ヘッダー・サイドバーのバッジ用。既読は数えない）。 */
    inboxCount: (state): number => state.summaryByState.UNREAD ?? 0,
    /** スヌーズ中の件数。 */
    snoozedCount: (state): number => state.summaryByState.SNOOZED ?? 0,
    /** 保管庫の件数。 */
    archivedCount: (state): number => state.summaryByState.ARCHIVED ?? 0,
  },

  actions: {
    /**
     * 利用者固有の状態をすべて捨てる（ログアウト時に useAuthStore から呼ぶ）。
     *
     * 通信中の応答が後から届いても書き戻されないよう、世代と番号は 0 へ戻さずに進める。
     */
    clear(): void {
      const listGeneration = this.listGeneration + 1
      const summaryRequestId = this.summaryRequestId + 1
      const sessionGeneration = this.sessionGeneration + 1
      this.$reset()
      this.listGeneration = listGeneration
      this.summaryRequestId = summaryRequestId
      this.sessionGeneration = sessionGeneration
    },

    // ─────────────────────────────────────────────
    // フェッチ系
    // ─────────────────────────────────────────────

    /**
     * 一覧を取得する（初回 or タブ切替時）。
     * page=0 でリセット。
     */
    async fetchInbox(params?: Partial<InboxListParams>): Promise<void> {
      const generation = ++this.listGeneration
      this.removedIds = []
      this.loading = true
      this.error = null
      this.page = 0
      try {
        const api = useInboxApi()
        const res = await api.getInbox({ ...this._listParams(0), ...params })
        if (generation !== this.listGeneration) return
        this.items = res.data.items.filter((item) => !this.removedIds.includes(item.id))
        this.page = res.data.page
        this.hasMore = res.data.hasMore
        this.truncated = res.data.truncated
        this.totalEstimated = res.data.totalEstimated
      } catch (error) {
        if (generation === this.listGeneration) this._handleError(error)
      } finally {
        if (generation === this.listGeneration) this.loading = false
      }
    },

    /**
     * 次ページを追記（「もっと読む」ボタン用）。
     */
    async fetchMore(): Promise<void> {
      if (!this.hasMore || this.loading) return
      const generation = this.listGeneration
      this.loading = true
      this.error = null
      try {
        await this._appendNext()
      } catch (error) {
        if (generation === this.listGeneration) this._handleError(error)
      } finally {
        if (generation === this.listGeneration) this.loading = false
      }
    },

    /** 現在のタブ・フィルタでの一覧取得パラメータ。 */
    _listParams(page: number): InboxListParams {
      return {
        state: this.currentTab,
        priority: this.priorityFilter.length > 0 ? this.priorityFilter : undefined,
        sourceType: this.sourceTypeFilter.length > 0 ? this.sourceTypeFilter : undefined,
        labelId: this.labelFilter ?? undefined,
        page,
        size: PAGE_SIZE,
      }
    },

    /**
     * 手元の続きを取得して末尾へ足す。
     *
     * 操作でカードが減ると BE 側のページの境目もその分ずれるので、「前回のページ + 1」ではなく手元の件数から
     * ページを決め、重なった分は捨てる（取りこぼしも重複も出さない）。取得中にカードが減ったときも境目がずれるので、
     * その応答は使わず、減ったあとの件数から取り直す。
     */
    async _appendNext(): Promise<void> {
      const generation = this.listGeneration
      const api = useInboxApi()
      let page = Math.floor(this.items.length / PAGE_SIZE)
      for (;;) {
        const removedBefore = new Set(this.removedIds)
        const res = await api.getInbox(this._listParams(page))
        if (generation !== this.listGeneration) return
        if (this.removedIds.some((id) => !removedBefore.has(id))) {
          page = Math.floor(this.items.length / PAGE_SIZE)
          continue
        }
        const known = new Set([...this.items.map((item) => item.id), ...this.removedIds])
        const next = res.data.items.filter((item) => !known.has(item.id))
        this.items.push(...next)
        this.page = res.data.page
        this.hasMore = res.data.hasMore
        this.truncated = res.data.truncated
        this.totalEstimated = res.data.totalEstimated
        if (next.length > 0 || !this.hasMore) return
        page += 1
      }
    },

    /**
     * 件数サマリを取得する（タブバッジ用）。
     */
    async fetchSummary(): Promise<void> {
      const requestId = ++this.summaryRequestId
      this.summaryLoading = true
      try {
        const api = useInboxApi()
        const res = await api.getSummary()
        // 契約: BE の InboxSummaryResponse は 3 つの件数マップを常に返す（空でも `{}`）。
        // 契約違反の応答を代入するとゲッターが undefined を添字参照して TypeError になるため、
        // 境界で形を検証し、違反は握りつぶさずエラーとして記録する（取得済みの件数は壊さない）。
        const data = res?.data
        if (requestId !== this.summaryRequestId) return
        if (!data || !isCountMap(data.byState) || !isCountMap(data.byPriority) || !isCountMap(data.bySourceType)) {
          throw new Error('inbox summary response violates contract: byState/byPriority/bySourceType must be objects')
        }
        this.summaryByState = data.byState
        this.summaryByPriority = data.byPriority
        this.summaryBySourceType = data.bySourceType
      } catch (error) {
        if (requestId === this.summaryRequestId) this._handleError(error)
      } finally {
        if (requestId === this.summaryRequestId) this.summaryLoading = false
      }
    },

    // ─────────────────────────────────────────────
    // triage 操作（楽観更新＋ロールバック）
    // ─────────────────────────────────────────────

    /** スヌーズ。グループカードは全メンバーへまとめて適用する。 */
    async snooze(
      sourceType: InboxSourceType,
      sourceId: number,
      snoozedUntil: string,
    ): Promise<boolean> {
      const api = useInboxApi()
      const members = this._groupMembers(sourceType, sourceId)
      return this._triage(sourceType, sourceId, { state: 'SNOOZED', snoozedUntil }, () =>
        members
          ? this._sendBulk('SNOOZE', [members], { snoozedUntil })
          : api.snooze(sourceType, sourceId, snoozedUntil),
      )
    },

    /**
     * スヌーズ解除。
     * グループカードは bulk に UNSNOOZE action が無いため、全メンバーへ個別に少数ずつ適用する。全結果が揃った後に必ず
     * fetchInbox で実サーバ状態へ再同期し、一部だけ失敗したときの誤表示を防ぐ。
     */
    async unsnooze(sourceType: InboxSourceType, sourceId: number): Promise<boolean> {
      const api = useInboxApi()
      const members = this._groupMembers(sourceType, sourceId)
      const next = { state: 'UNREAD' as const, snoozedUntil: null }
      if (!members) {
        return this._triage(sourceType, sourceId, next, () => api.unsnooze(sourceType, sourceId))
      }

      const ok = await this._triage(
        sourceType,
        sourceId,
        next,
        async () => {
          const results: PromiseSettledResult<unknown>[] = []
          for (let from = 0; from < members.length; from += UNSNOOZE_CONCURRENCY) {
            results.push(...await Promise.allSettled(
              members.slice(from, from + UNSNOOZE_CONCURRENCY).map((m) => api.unsnooze(m.sourceType, m.sourceId)),
            ))
          }
          const failed = results.filter((r) => r.status === 'rejected')
          // 一部でも通れば成功扱い。全件失敗のときだけ失敗にする
          if (failed.length === results.length) throw failed[0]?.reason
        },
        { refill: false },
      )
      await this.fetchInbox()
      return ok
    },

    /** アーカイブ。グループカードは全メンバーへまとめて適用する。 */
    async archive(sourceType: InboxSourceType, sourceId: number): Promise<boolean> {
      const api = useInboxApi()
      const members = this._groupMembers(sourceType, sourceId)
      return this._triage(sourceType, sourceId, { state: 'ARCHIVED', snoozedUntil: null }, () =>
        members
          ? this._sendBulk('ARCHIVE', [members])
          : api.archive(sourceType, sourceId),
      )
    },

    /** アーカイブ解除。グループカードは全メンバーへまとめて適用する。 */
    async unarchive(sourceType: InboxSourceType, sourceId: number): Promise<boolean> {
      const api = useInboxApi()
      const members = this._groupMembers(sourceType, sourceId)
      return this._triage(sourceType, sourceId, { state: 'UNREAD', snoozedUntil: null }, () =>
        members
          ? this._sendBulk('UNARCHIVE', [members])
          : api.unarchive(sourceType, sourceId),
      )
    },

    /**
     * triage 操作の共通処理（楽観更新 → API → 確定 / 失敗時は元の位置へ戻す）。
     *
     * 操作後の状態が現在のタブに属さないカードは取り除き、属するカードは状態と時刻だけを書き換える。
     * BE の応答は状態だけの軽量 DTO（題名などは null）なので、カードごと置き換えてはならない。
     */
    async _triage(
      sourceType: InboxSourceType,
      sourceId: number,
      next: Pick<InboxItem, 'state' | 'snoozedUntil'>,
      request: () => Promise<unknown>,
      options: { refill: boolean } = { refill: true },
    ): Promise<boolean> {
      const id = `${sourceType}:${sourceId}`
      const session = this.sessionGeneration
      const generation = this.listGeneration
      const previous = this.items.slice()
      this._applyTriage(id, next)
      try {
        await request()
      } catch (error) {
        // 待っている間に一覧を取り直していたら、そちらが正しいので触らない
        if (generation === this.listGeneration) this._restoreItem(id, previous)
        await this._handleBulkError(error)
        return false
      }
      if (session !== this.sessionGeneration) return true
      // 待っている間に取り直した一覧に、操作前のカードが載っていることがある
      this._applyTriage(id, next)
      this.selectedKeys.delete(id)
      void this.fetchSummary()
      if (options.refill && this.hasMore && this.removedIds.includes(id)) void this._refill(generation)
      return true
    },

    /**
     * カードのメンバーを、BE の上限ごとに分けて順に一括操作する。途中で失敗したら残りは送らない。
     *
     * スヌーズの BE は、送った中の先頭の項目を「時刻に知らせる項目」にし、残りのメンバーも一緒にスヌーズする。分けても
     * 知らせる項目が変わらず、続きのメンバーが既読から未読へ戻らないよう、どの回もカードの先頭のメンバーから始める。
     *
     * @returns BE が処理できなかった（スキップした）項目の数
     */
    async _sendBulk(
      action: InboxBulkAction,
      cards: InboxBulkItem[][],
      options: { snoozedUntil?: string; labelId?: string } = {},
    ): Promise<number> {
      const api = useInboxApi()
      let skipped = 0
      for (const [index, items] of chunkMembers(cards, action === 'SNOOZE').entries()) {
        try {
          const res = await api.bulkAction({ action, items, ...options })
          skipped += res.data.skipped
        } catch (error) {
          throw index > 0 ? new PartialBulkError(error) : error
        }
      }
      return skipped
    },

    /** 一括操作の失敗を記録する。一部が反映済みなら、先に一覧と件数を取り直して実際の状態に合わせる。 */
    async _handleBulkError(error: unknown): Promise<void> {
      if (!(error instanceof PartialBulkError)) {
        this._handleError(error)
        return
      }
      await Promise.all([this.fetchInbox(), this.fetchSummary()])
      this._handleError(error.reason)
    },

    /**
     * 取り除いた分を続きから補う。失敗しても操作の成功は変えない（「もっと読む」で読み直せる）。
     *
     * 操作を始めたあとに一覧を取り直していたら（または取得中なら）、件数の前提が違うので補わない。
     * その取得か、次の「もっと読む」が続きを正しく返す。
     */
    async _refill(generation: number): Promise<void> {
      if (generation !== this.listGeneration || this.loading) return
      try {
        await this._appendNext()
      } catch (error) {
        if (generation === this.listGeneration) this._handleError(error)
      }
    },

    // ─────────────────────────────────────────────
    // フィルタ・タブ切替
    // ─────────────────────────────────────────────

    /**
     * タブを切替えて一覧を再取得する。
     */
    async switchTab(tab: InboxStateFilter): Promise<void> {
      if (this.currentTab === tab) return
      this.currentTab = tab
      await this.fetchInbox()
    },

    /**
     * 緊急度フィルタを設定して一覧を再取得する。
     */
    async setPriorityFilter(priorities: InboxPriority[]): Promise<void> {
      this.priorityFilter = priorities
      await this.fetchInbox()
    },

    /**
     * 種類フィルタを設定して一覧を再取得する。
     */
    async setSourceTypeFilter(sourceTypes: InboxSourceType[]): Promise<void> {
      this.sourceTypeFilter = sourceTypes
      await this.fetchInbox()
    },

    /**
     * ラベル絞り込みを設定して一覧を再取得する。
     */
    async setLabelFilter(labelId: string | null): Promise<void> {
      this.labelFilter = labelId
      await this.fetchInbox()
    },

    // ─────────────────────────────────────────────
    // Phase 2: ラベル CRUD
    // ─────────────────────────────────────────────

    /**
     * ラベル一覧を取得する。
     */
    async fetchLabels(): Promise<void> {
      const session = this.sessionGeneration
      this.labelsLoading = true
      try {
        const api = useInboxApi()
        const res = await api.getLabels()
        if (session === this.sessionGeneration) this.labels = res.data
      } catch (error) {
        if (session === this.sessionGeneration) this._handleError(error)
      } finally {
        if (session === this.sessionGeneration) this.labelsLoading = false
      }
    },

    /**
     * ラベルを作成する。
     * エラーは握り潰さず呼び出し元へ再throwする（409=重複・422=上限超過を呼び出し元で処理するため）。
     */
    async createLabel(payload: CreateLabelPayload): Promise<InboxLabel> {
      const session = this.sessionGeneration
      const api = useInboxApi()
      const res = await api.createLabel(payload)
      if (session === this.sessionGeneration) this.labels.push(res.data)
      return res.data
    },

    /**
     * ラベルを更新する（楽観更新）。
     * エラーは握り潰さず呼び出し元へ再throwする（409=重複を呼び出し元で処理するため）。
     * 失敗時はロールバックしてから再throw。
     */
    async updateLabel(labelId: string, payload: UpdateLabelPayload): Promise<void> {
      const session = this.sessionGeneration
      const idx = this.labels.findIndex((l) => l.id === labelId)
      const previous = idx >= 0 ? { ...this.labels[idx]! } : null
      if (idx >= 0 && previous) {
        // 楽観更新
        this.labels.splice(idx, 1, {
          ...this.labels[idx]!,
          ...payload,
        })
      }
      try {
        const api = useInboxApi()
        const res = await api.updateLabel(labelId, payload)
        if (idx >= 0 && session === this.sessionGeneration) {
          this.labels.splice(idx, 1, res.data)
        }
      } catch (error) {
        // ロールバック後に再throw（呼び出し元で409/422を処理する）
        if (idx >= 0 && previous && session === this.sessionGeneration) {
          this.labels.splice(idx, 1, previous)
        }
        throw error
      }
    },

    /**
     * ラベルを削除する（楽観削除）。
     * エラーは握り潰さず呼び出し元へ再throwする（404等を呼び出し元で処理するため）。
     * 失敗時はロールバックしてから再throw。
     */
    async deleteLabel(labelId: string): Promise<void> {
      const session = this.sessionGeneration
      const idx = this.labels.findIndex((l) => l.id === labelId)
      const removed = idx >= 0 ? this.labels[idx] : null
      if (idx >= 0) {
        // 楽観削除
        this.labels.splice(idx, 1)
      }
      try {
        const api = useInboxApi()
        await api.deleteLabel(labelId)
      } catch (error) {
        // ロールバック後に再throw
        if (idx >= 0 && removed && session === this.sessionGeneration) {
          this.labels.splice(idx, 0, removed)
        }
        throw error
      }
    },

    // ─────────────────────────────────────────────
    // Phase 2: ラベル付与 / 解除（楽観更新）
    // ─────────────────────────────────────────────

    /**
     * アイテムにラベルを付与する（楽観更新＋ロールバック）。
     */
    async assignLabel(
      sourceType: InboxSourceType,
      sourceId: number,
      labelId: string,
    ): Promise<boolean> {
      const id = `${sourceType}:${sourceId}`
      const label = this.labels.find((l) => l.id === labelId)
      const item = this.items.find((row) => row.id === id)
      const added = !!label && !!item && !item.labels.some((l) => l.id === labelId)
      // 楽観追加
      if (added) this._patchItem(id, (row) => ({ labels: [...row.labels, label] }))

      try {
        const api = useInboxApi()
        await api.assignLabel(labelId, sourceType, sourceId)
        return true
      } catch (error) {
        // ロールバック（待っているあいだに一覧が変わり得るので、このカードのこのラベルだけを戻す）
        if (added) {
          this._patchItem(id, (row) => ({ labels: row.labels.filter((l) => l.id !== labelId) }))
        }
        this._handleError(error)
        return false
      }
    },

    /**
     * アイテムからラベルを解除する（楽観更新＋ロールバック）。
     */
    async unassignLabel(
      sourceType: InboxSourceType,
      sourceId: number,
      labelId: string,
    ): Promise<boolean> {
      const id = `${sourceType}:${sourceId}`
      const before = this.items.find((row) => row.id === id)?.labels ?? []
      const at = before.findIndex((l) => l.id === labelId)
      // 楽観削除
      this._patchItem(id, (row) => ({ labels: row.labels.filter((l) => l.id !== labelId) }))

      try {
        const api = useInboxApi()
        await api.unassignLabel(labelId, sourceType, sourceId)
        return true
      } catch (error) {
        // ロールバック（このカードのこのラベルだけを戻す）
        if (at >= 0) {
          this._patchItem(id, (row) =>
            row.labels.some((l) => l.id === labelId)
              ? {}
              : { labels: [...row.labels.slice(0, at), before[at]!, ...row.labels.slice(at)] },
          )
        }
        this._handleError(error)
        return false
      }
    },

    // ─────────────────────────────────────────────
    // Phase 3 (wave3b): 自動ラベリング提案付与
    // ─────────────────────────────────────────────

    /**
     * 提案チップをタップしてラベルを付与する（楽観更新＋ロールバック）。
     *
     * 楽観更新:
     *   1. `suggestedLabels` から該当提案を除去
     *   2. `labels` に仮ラベル（id='') を追加
     *   API 成功: BE 返却 LabelDto で id を確定上書き
     *   API 失敗: ロールバック → _handleError でトースト（呼び出し元が showError を呼ぶ）
     *
     * @param sourceType アイテムのソース種別
     * @param sourceId   アイテムのソース ID
     * @param suggestion 提案オブジェクト（color / suggestionKey）
     * @param labelName  i18n 解決済みの表示名（FE が送る）
     * @returns 成功時 true・失敗時 false
     */
    async suggestApply(
      sourceType: InboxSourceType,
      sourceId: number,
      suggestion: SuggestedLabel,
      labelName: string,
    ): Promise<boolean> {
      const id = `${sourceType}:${sourceId}`
      const session = this.sessionGeneration
      const isTemporary = (l: InboxLabel) => l.id === '' && l.name === labelName
      const isSuggestion = (row: SuggestedLabel) => row.suggestionKey === suggestion.suggestionKey
      const before = this.items.find((row) => row.id === id)?.suggestedLabels ?? []
      const at = before.findIndex(isSuggestion)
      const optimisticLabel: InboxLabel = {
        id: '', // API 成功後に確定
        name: labelName,
        color: suggestion.color,
        icon: null,
        sortOrder: 999,
      }
      // 楽観更新: 提案を除去・仮ラベルを追加
      this._patchItem(id, (row) => ({
        labels: [...row.labels, optimisticLabel],
        suggestedLabels: (row.suggestedLabels ?? []).filter((s) => !isSuggestion(s)),
      }))

      try {
        const api = useInboxApi()
        const returnedLabel = await api.suggestApply(sourceType, sourceId, labelName, suggestion.color)
        // API 成功: 仮ラベルを確定値で上書き（待っているあいだに一覧から消えていたら何もしない）
        this._patchItem(id, (row) => ({
          labels: row.labels.map((l) => (isTemporary(l) ? returnedLabel : l)),
        }))
        // ストアのラベルマスターにも追加（重複なしで）
        if (session === this.sessionGeneration && !this.labels.some((l) => l.id === returnedLabel.id)) {
          this.labels.push(returnedLabel)
        }
        return true
      } catch (error) {
        // ロールバック（このカードの仮ラベルと提案だけを戻す）
        this._patchItem(id, (row) => {
          const suggested = row.suggestedLabels ?? []
          return {
            labels: row.labels.filter((l) => !isTemporary(l)),
            suggestedLabels:
              at < 0 || suggested.some(isSuggestion)
                ? row.suggestedLabels
                : [...suggested.slice(0, at), before[at]!, ...suggested.slice(at)],
          }
        })
        this._handleError(error)
        return false
      }
    },

    // ─────────────────────────────────────────────
    // Phase 2: bulk 選択モード
    // ─────────────────────────────────────────────

    /**
     * bulk 選択モードのトグル。モード終了時は選択をクリア。
     */
    toggleSelectionMode(): void {
      this.selectionMode = !this.selectionMode
      if (!this.selectionMode) {
        this.selectedKeys = new Set<string>()
      }
    },

    /**
     * アイテムの選択状態をトグルする（"sourceType:sourceId" キー）。
     */
    toggleSelect(key: string): void {
      const next = new Set(this.selectedKeys)
      if (next.has(key)) {
        next.delete(key)
      } else {
        next.add(key)
      }
      this.selectedKeys = next
    },

    /**
     * 全選択をクリアする。
     */
    clearSelection(): void {
      this.selectedKeys = new Set<string>()
    },

    /**
     * 選択したカードに対して一括操作を実行する。畳んだカードは全メンバーへ適用する。
     *
     * ラベルの付与だけは代表に付ける。1 枚ずつの付与・解除も代表を対象にしており、全メンバーに付けるとカードから外せなくなる。
     *
     * 成功時: { processed, skipped } を返し選択をクリア・一覧再取得。件数は選んだカードの枚数で、合計は必ず選んだ枚数になる。
     *   BE はどの項目をスキップしたかを返さないので、スキップした項目の数を（選んだ枚数を上限に）スキップの枚数とする。
     * 失敗時: null を返す。途中まで反映されていたら一覧を取り直し、残っているカードだけを選択したままにする。
     */
    async runBulk(
      action: InboxBulkAction,
      options?: { snoozedUntil?: string; labelId?: string },
    ): Promise<{ processed: number; skipped: number } | null> {
      const cards: InboxBulkItem[][] = []
      for (const key of this.selectedKeys) {
        const colonIdx = key.indexOf(':')
        if (colonIdx <= 0) continue
        const sourceType = key.slice(0, colonIdx) as InboxSourceType
        const sourceId = Number(key.slice(colonIdx + 1))
        const members = action === 'LABEL_ADD' ? undefined : this._groupMembers(sourceType, sourceId)
        cards.push(members ?? [{ sourceType, sourceId }])
      }
      if (cards.length === 0) return null

      try {
        const skipped = Math.min(await this._sendBulk(action, cards, options), cards.length)
        this.clearSelection()
        // 操作後に一覧を再取得して状態を正規化
        await this.fetchInbox()
        if (action !== 'LABEL_ADD') void this.fetchSummary()
        return { processed: cards.length - skipped, skipped }
      } catch (error) {
        await this._handleBulkError(error)
        if (error instanceof PartialBulkError) {
          this.selectedKeys = new Set(
            this.items.map((item) => item.id).filter((id) => this.selectedKeys.has(id)),
          )
        }
        return null
      }
    },

    // ─────────────────────────────────────────────
    // スヌーズプリセット計算
    // ─────────────────────────────────────────────

    /**
     * スヌーズプリセットから ISO-8601 文字列（ユーザーTZ適用）を計算する。
     * useActionMemoStore.today() と同じパターンで authStore からタイムゾーンを取得する。
     */
    computeSnoozeUntil(preset: InboxSnoozePreset): string {
      const authStore = useAuthStore()
      const tz = authStore.user?.timezone ?? 'Asia/Tokyo'
      const now = dayjs().tz(tz)

      switch (preset) {
        case 'in3h':
          return now.add(3, 'hour').toISOString()
        case 'tonight': {
          const tonight = now.hour(21).minute(0).second(0).millisecond(0)
          // 21時を過ぎている場合は翌日21時
          return (now.hour() >= 21 ? tonight.add(1, 'day') : tonight).toISOString()
        }
        case 'tomorrowMorning':
          return now.add(1, 'day').hour(9).minute(0).second(0).millisecond(0).toISOString()
        case 'nextWeek': {
          // 翌月曜09:00
          const daysUntilMonday = (8 - now.day()) % 7 || 7
          return now
            .add(daysUntilMonday, 'day')
            .hour(9)
            .minute(0)
            .second(0)
            .millisecond(0)
            .toISOString()
        }
      }
    },

    // ─────────────────────────────────────────────
    // 内部ユーティリティ
    // ─────────────────────────────────────────────

    /** グループカード（groupCount > 1）の構成メンバー。単独カードは undefined。 */
    _groupMembers(sourceType: InboxSourceType, sourceId: number): InboxBulkItem[] | undefined {
      const item = this.items.find((row) => row.id === `${sourceType}:${sourceId}`)
      if ((item?.groupCount ?? 1) <= 1 || !item?.groupMembers?.length) return undefined
      return item.groupMembers as InboxBulkItem[]
    },

    /** 指定のカードだけを書き換える（一覧に無ければ何もしない）。 */
    _patchItem(id: string, patch: (item: InboxItem) => Partial<InboxItem>): void {
      this.items = this.items.map((item) => (item.id === id ? { ...item, ...patch(item) } : item))
    },

    /** その状態のカードが現在のタブに載るか。 */
    _belongsToCurrentTab(state: InboxState): boolean {
      if (this.currentTab === 'ALL') return true
      if (this.currentTab === 'INBOX') return state === 'UNREAD' || state === 'READ'
      return this.currentTab === state
    },

    /** 操作後の状態を一覧へ反映する（タブに属さなければ取り除き、属するなら状態と時刻だけ書き換える）。 */
    _applyTriage(id: string, next: Pick<InboxItem, 'state' | 'snoozedUntil'>): void {
      if (this._belongsToCurrentTab(next.state)) {
        this._patchItem(id, () => next)
        return
      }
      this.items = this.items.filter((item) => item.id !== id)
      if (!this.removedIds.includes(id)) this.removedIds.push(id)
    },

    /** 失敗した操作のカードだけを元の位置へ戻す（同時に行ったほかの操作の結果は保つ）。 */
    _restoreItem(id: string, previous: InboxItem[]): void {
      this.removedIds = this.removedIds.filter((removed) => removed !== id)
      const from = previous.findIndex((item) => item.id === id)
      if (from < 0) return
      const rest = this.items.filter((item) => item.id !== id)
      const followers = new Set(previous.slice(from + 1).map((item) => item.id))
      const at = rest.findIndex((item) => followers.has(item.id))
      rest.splice(at < 0 ? Math.min(from, rest.length) : at, 0, previous[from]!)
      this.items = rest
    },

    /**
     * fetch 系エラーを state.error に設定する。
     * エラーメッセージは汎用 i18n キーを使用。
     */
    _handleError(error: unknown): void {
      const err = error as {
        status?: number
        response?: { status?: number }
      }
      const status = err?.status ?? err?.response?.status
      if (status === 401 || status === 403) {
        this.error = 'error.unauthorized'
      } else if (status === 404) {
        this.error = 'error.notFound'
      } else {
        this.error = 'error.unknown'
      }
    },
  },
})

/** 型再エクスポート（呼び出し側の便宜のため） */
export type { InboxItem, InboxLabel, InboxBulkAction, InboxBulkItem, SuggestedLabel }
