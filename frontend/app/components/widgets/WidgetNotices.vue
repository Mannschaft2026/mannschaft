<script setup lang="ts">
import type { ScopeType } from '~/types/scopeFolder'
import type {
  CirculationActionItem,
  SurveyActionItem,
  AttendanceActionItem,
  ScopeTabType,
} from '~/types/dashboard-scope'
import type { PersonalActionItem } from '~/composables/usePersonalActionRequired'
import { ACTION_REQUIRED_KIND_ICON, confirmationDetailPath, type ActionRequiredKind } from '~/utils/confirmableReceiver'

/**
 * F15.3 改修ポイント:
 *  - ウィジェット冒頭にフォルダ別タブ列を追加（「すべて」「未分類」「（各フォルダ）」）
 *  - 各タブ右上に未読件数バッジ（0 は非表示）
 *  - タブクリック時、TEAM/ORGANIZATION の通知集計を `useScopeFoldersStore`
 *    から取得し、フォルダ別の通知一覧は `/api/v1/notifications?folderId=` で取得
 *  - 既存「全て既読」「{{ t('dashboard.widgets.common.viewAll') }}」リンクの責務は維持
 *
 * 設計書 §7.5 に準拠。フォルダタブと種別タブの二軸混在は混乱招くため、
 * 本フェーズはフォルダタブのみとする（plan §⑤）。
 *
 * F15.3 第二陣追加:
 *  - 「要対応」タブ追加: GET /api/v1/dashboard/action-required で全スコープ横断アイテム表示
 *  - 各アイテムクリックでモーダルを開き押印・回答ができる（AC-19）
 *  - 確認通知（CONFIRMABLE）は受信者の確認画面 /confirmations/{id} へ移る（CMP-261002-1602）
 */

const { getNotices, markNoticeRead, markAllNoticesRead, getPlatformAnnouncements } = useDashboardApi()
const api = useApi()
const { captureQuiet } = useErrorReport()
const notification = useNotification()
const { t } = useI18n()
const foldersStore = useScopeFoldersStore()
const { fetchActionRequired } = usePersonalActionRequired()

interface Notice {
  id: number
  type: string
  title: string
  message: string | null
  isRead: boolean
  createdAt: string
  linkUrl: string | null
}

/** タブの選択状態。`'all'` は全件、`'action-required'` は要対応タブ、`'platform-announcements'` は運営お知らせ、それ以外は `{ scopeType, folderId }`。 */
type TabKey =
  | { kind: 'all' }
  | { kind: 'action-required' }
  | { kind: 'platform-announcements' }
  | { kind: 'folder', scopeType: ScopeType, folderId: number }

const notices = ref<Notice[]>([])
const currentTab = ref<TabKey>({ kind: 'all' })
const tabStates = ref(new Map<string, 'pending' | 'settled'>())
/** 選択中タブの本文が取得待ちか。本文側のスピナーにだけ使い、タブ列は消さない。 */
const loading = computed(() => tabStates.value.get(tabCacheKey(currentTab.value)) !== 'settled')
/**
 * 選択中タブの本文を一度でも表示したか。DashboardWidgetCard は loading 中にスロット全体
 * （タブ列を含む）を外すため、カードのスケルトンは初回表示までに限る。以降の取得待ちは
 * 本文だけをスピナーにし、取得済みタブへ戻れるようにする。
 */
const firstContentShown = ref(false)
const cardLoading = computed(() => !firstContentShown.value && loading.value)
let requestGeneration = 0
let disposed = false
let folderBootstrap: Promise<void> | null = null

function isCurrentRequest(generation: number): boolean {
  return !disposed && generation === requestGeneration
}

/**
 * `/api/v1/notifications` のレスポンス（PagedResponse 形）の最低限の形。
 * 設計書 §5.2.4 で folderId による絞り込みが Backend 側に実装済み。
 */
interface NotificationItem {
  id: number
  notificationType: string
  title: string
  body: string | null
  isRead: boolean
  actionUrl: string | null
  createdAt: string
}

interface PlatformAnnouncementItem {
  id: number
  title: string
  content: string
  severity: 'INFO' | 'WARNING' | 'URGENT'
  isPinned: boolean
  publishedAt: string
}

// === 運営お知らせタブ状態 ===
const platformAnnouncements = ref<PlatformAnnouncementItem[]>([])
const platformAnnouncementsLoading = ref(false)
const platformAnnouncementsLoaded = ref(false)

// === 要対応タブ状態 ===
const actionRequiredItems = ref<PersonalActionItem[]>([])
const actionRequiredLoading = ref(false)
const actionRequiredLoaded = ref(false)

// === 要対応モーダル状態 ===
const circulationModal = ref<{
  visible: boolean
  item: CirculationActionItem | null
  scopeType: ScopeTabType
  scopeId: string
}>({
  visible: false,
  item: null,
  scopeType: 'TEAM',
  scopeId: '',
})
const surveyModal = ref<{
  visible: boolean
  item: SurveyActionItem | null
  scopeType: ScopeTabType
  scopeId: string
}>({
  visible: false,
  item: null,
  scopeType: 'TEAM',
  scopeId: '',
})
const attendanceModal = ref<{
  visible: boolean
  item: AttendanceActionItem | null
  scopeType: ScopeTabType
  scopeId: string
}>({
  visible: false,
  item: null,
  scopeType: 'TEAM',
  scopeId: '',
})

/** タブキーを文字列化（キャッシュのキーとして使用）。 */
function tabCacheKey(tab: TabKey): string {
  if (tab.kind === 'all') return 'all'
  if (tab.kind === 'action-required') return 'action-required'
  if (tab.kind === 'platform-announcements') return 'platform-announcements'
  return `${tab.scopeType}-${tab.folderId}`
}

/** タブ別データキャッシュ。初回マウント時に全タブ分を一括取得して保持する。 */
const noticeCache = new Map<string, Notice[]>()

/**
 * 既読化に成功した通知 ID。取得の応答待ち中に既読化が成功すると、後から届いた応答は
 * 既読化前の状態（未読）を持ちうるため、キャッシュへ入れる前に適用する。
 * その ID が既読化済みであることは確実で、既読は未読へ戻らないため refresh をまたいでも保持する。
 */
const readIds = new Set<number>()

/**
 * 「全て既読」の成功回数。全件既読は BE で実行時点の通知だけを既読にするため、応答に推測で
 * 当てはめると既読化後の新着まで既読にしてしまう。取得中に成功した場合は応答を破棄して取り直す。
 */
let markAllReadCount = 0

/** 既読化に成功した ID を、後着の応答へ反映する。 */
function applyKnownReads(list: Notice[]): Notice[] {
  for (const n of list) {
    if (readIds.has(n.id)) n.isRead = true
  }
  return list
}

/** 指定タブのデータを API から取得して返す。 */
async function fetchForTab(tab: TabKey): Promise<Notice[]> {
  if (tab.kind === 'all') {
    const res = await getNotices({ limit: 5 })
    return res.data.items.map(n => ({
      id: n.id,
      type: n.type,
      title: n.title,
      message: n.body,
      isRead: n.is_read,
      createdAt: n.created_at,
      linkUrl: n.action_url,
    }))
  }
  if (tab.kind === 'action-required') {
    // 要対応タブは notices キャッシュに入れない（別ステートで管理）
    return []
  }
  if (tab.kind === 'platform-announcements') {
    // 運営お知らせタブは notices キャッシュに入れない（別ステートで管理）
    return []
  }
  const params = new URLSearchParams()
  params.set('folderId', String(tab.folderId))
  params.set('scopeType', tab.scopeType)
  params.set('size', '5')
  params.set('page', '0')
  const res = await api<{ data: NotificationItem[] }>(
    `/api/v1/notifications?${params.toString()}`,
  )
  return res.data.map(n => ({
    id: n.id,
    type: n.notificationType,
    title: n.title,
    message: n.body,
    isRead: n.isRead,
    createdAt: n.createdAt,
    linkUrl: n.actionUrl,
  }))
}

/** 要対応タブ: API からアイテム一覧を取得。 */
async function loadActionRequired(generation: number) {
  if (actionRequiredLoaded.value) return
  actionRequiredLoading.value = true
  try {
    const res = await fetchActionRequired({ shareInitial: generation === 1 })
    if (!isCurrentRequest(generation)) return
    actionRequiredItems.value = res.items
    actionRequiredLoaded.value = true
  }
  catch (error) {
    if (!isCurrentRequest(generation)) return
    captureQuiet(error, { context: 'WidgetNotices: 要対応取得' })
    actionRequiredItems.value = []
  }
  finally {
    if (isCurrentRequest(generation)) actionRequiredLoading.value = false
  }
}

/** 運営お知らせタブ: API からアイテム一覧を取得。 */
async function loadPlatformAnnouncements(generation: number) {
  if (platformAnnouncementsLoaded.value) return
  platformAnnouncementsLoading.value = true
  try {
    const res = await getPlatformAnnouncements()
    if (!isCurrentRequest(generation)) return
    platformAnnouncements.value = res.data
    platformAnnouncementsLoaded.value = true
  }
  catch {
    if (!isCurrentRequest(generation)) return
    platformAnnouncements.value = []
  }
  finally {
    if (isCurrentRequest(generation)) platformAnnouncementsLoading.value = false
  }
}

/** 非選択タブはキャッシュだけ更新し、現在タブの完了を独立して表示する。 */
async function loadTab(tab: TabKey, generation: number) {
  const key = tabCacheKey(tab)
  if (!isCurrentRequest(generation) || tabStates.value.has(key)) return
  tabStates.value.set(key, 'pending')
  try {
    if (tab.kind === 'action-required') await loadActionRequired(generation)
    else if (tab.kind === 'platform-announcements') await loadPlatformAnnouncements(generation)
    else {
      let result: Notice[]
      let markAllReadCountAtStart: number
      // 取得中に「全て既読」が成功した応答は、既読化前か既読化後の新着を含むか判別できないため破棄して取り直す。
      // 取り直しは取得中に全件既読が新たに成功した場合に限るので、利用者の操作なしに続くことはない。
      do {
        markAllReadCountAtStart = markAllReadCount
        result = await fetchForTab(tab)
        if (!isCurrentRequest(generation)) return
      } while (markAllReadCountAtStart !== markAllReadCount)
      noticeCache.set(key, applyKnownReads(result))
    }
  }
  catch (error) {
    if (!isCurrentRequest(generation)) return
    captureQuiet(error, { context: `WidgetNotices: ${key} 取得` })
    noticeCache.set(key, [])
  }
  finally {
    if (isCurrentRequest(generation)) {
      tabStates.value.set(key, 'settled')
      if (key === tabCacheKey(currentTab.value)) firstContentShown.value = true
      if (tab.kind !== 'action-required' && tab.kind !== 'platform-announcements' && key === tabCacheKey(currentTab.value)) {
        notices.value = noticeCache.get(key) ?? []
      }
    }
  }
}

/** 既知タブをすぐ開始し、一覧取得後に増えたフォルダも先読みする。 */
async function load() {
  if (disposed) return
  if (!tabs.value.some(({ tab }) => tabCacheKey(tab) === tabCacheKey(currentTab.value))) {
    currentTab.value = { kind: 'all' }
  }
  const generation = ++requestGeneration
  noticeCache.clear()
  tabStates.value = new Map()
  actionRequiredLoaded.value = false
  platformAnnouncementsLoaded.value = false
  await Promise.all([
    ...tabs.value.map(({ tab }) => loadTab(tab, generation)),
    ensureFoldersLoaded().then(async () => {
      if (!isCurrentRequest(generation)) return
      await Promise.all(tabs.value.map(({ tab }) => loadTab(tab, generation)))
    }),
  ])
}

async function onMarkRead(id: number) {
  const target = notices.value.find(n => n.id === id)
  // 既読の通知には POST しない（不要な往復を省く）。
  if (!target || target.isRead) return
  try {
    await markNoticeRead(id)
  }
  catch (error) {
    captureQuiet(error, { context: 'WidgetNotices: 既読化' })
    return
  }
  // 応答待ちのタブ取得が後から届いても未読へ戻らないよう、成功した ID を記録する。
  readIds.add(id)
  // 表示中のタブはリアクティブ経由で更新し（再描画のため先に行う）、
  // 応答待ちの間にタブが切り替わっても、押した通知を ID で全タブのキャッシュから既読にする。
  const current = notices.value.find(n => n.id === id)
  if (current) current.isRead = true
  for (const list of noticeCache.values()) {
    for (const n of list) {
      if (n.id === id) n.isRead = true
    }
  }
}

async function onMarkAllRead() {
  await markAllNoticesRead()
  // 応答待ちのタブ取得が後から届いても未読へ戻らないよう、成功を記録する。
  markAllReadCount++
  notices.value.forEach((n) => {
    n.isRead = true
  })
  // 取得済みの他タブは、取得が既読化の BE 実行より後だった場合に既読化後の新着を含みうるため、
  // 推測で既読にせず取り直す（表示中の一覧は押下前から表示していたので既読化の対象で確実）。
  // 取得中のタブは loadTab 側で応答を破棄して取り直す。
  const currentKey = tabCacheKey(currentTab.value)
  const staleKeys = [...noticeCache.keys()].filter(key => key !== currentKey)
  for (const key of staleKeys) {
    noticeCache.delete(key)
    tabStates.value.delete(key)
  }
  for (const { tab } of tabs.value) {
    if (staleKeys.includes(tabCacheKey(tab))) void loadTab(tab, requestGeneration)
  }
  notification.success(t('dashboard.widgets.notices.markedAllRead'))
}

const unreadCount = computed(() => notices.value.filter(n => !n.isRead).length)

/** 取得済みタブは表示し、未完了ならloadingを継続、未取得なら取得を開始する。 */
function switchTab(tab: TabKey) {
  currentTab.value = tab
  if (tab.kind !== 'action-required' && tab.kind !== 'platform-announcements') {
    notices.value = noticeCache.get(tabCacheKey(tab)) ?? []
  }
  if (tab.kind === 'platform-announcements') {
    // 失敗した運営タブは、従来どおり次の選択時に再試行する。
    const key = tabCacheKey(tab)
    if (!platformAnnouncementsLoaded.value && tabStates.value.get(key) === 'settled') {
      tabStates.value.delete(key)
    }
  }
  void loadTab(tab, requestGeneration)
}

/**
 * フォルダ別未読集計を TEAM/ORGANIZATION 両方分取得する。
 * 失敗時はサイレント（ウィジェットの本体機能は維持）。
 */
async function refreshSummaries() {
  try {
    await Promise.all([
      foldersStore.refreshNotificationSummary('TEAM'),
      foldersStore.refreshNotificationSummary('ORGANIZATION'),
    ])
  }
  catch (error) {
    captureQuiet(error, { context: 'WidgetNotices: フォルダ別未読集計取得' })
  }
}

/** フォルダ一覧をストアからロード（未取得の場合のみ）。 */
function ensureFoldersLoaded(): Promise<void> {
  // refreshが初期取得と重なっても、共有store.loadingを使う一覧取得を重複させない。
  folderBootstrap ??= (async () => {
    try {
      if (foldersStore.foldersFor('TEAM').length === 0) {
        await foldersStore.fetchAll('TEAM')
      }
      if (disposed) return
      if (foldersStore.foldersFor('ORGANIZATION').length === 0) {
        await foldersStore.fetchAll('ORGANIZATION')
      }
    }
    catch (error) {
      // フォルダ一覧取得失敗は致命的でないため、「すべて」タブだけで動作継続
      if (!disposed) captureQuiet(error, { context: 'WidgetNotices: フォルダ一覧取得' })
    }
  })()
  return folderBootstrap
}

interface FolderTabDef {
  key: string
  label: string
  tab: TabKey
  unreadBadge: number
}

/** タブ定義（表示順: すべて → 要対応 → TEAM 各フォルダ → ORG 各フォルダ）。 */
const tabs = computed<FolderTabDef[]>(() => {
  const result: FolderTabDef[] = [
    {
      key: 'all',
      label: t('scopeFolder.all'),
      tab: { kind: 'all' },
      unreadBadge: 0, // 「すべて」は集計 API が無いためバッジ非表示
    },
    {
      key: 'action-required',
      label: t('dashboard.notices.actionRequiredTab'),
      tab: { kind: 'action-required' },
      unreadBadge: actionRequiredItems.value.length,
    },
    {
      key: 'platform-announcements',
      label: t('dashboard.notices.widget_notices_tab_platform'),
      tab: { kind: 'platform-announcements' },
      unreadBadge: 0,
    },
  ]

  const appendFor = (scopeType: ScopeType) => {
    const list = foldersStore.foldersFor(scopeType)
    for (const folder of list) {
      result.push({
        key: `${scopeType}-${folder.id}`,
        label: folder.isDefault ? t('scopeFolder.untagged') : folder.name,
        tab: { kind: 'folder', scopeType, folderId: folder.id },
        unreadBadge: foldersStore.unreadCountOf(folder.id),
      })
    }
  }
  appendFor('TEAM')
  appendFor('ORGANIZATION')
  return result
})

function isActiveTab(tab: TabKey): boolean {
  const cur = currentTab.value
  if (cur.kind === 'all' && tab.kind === 'all') return true
  if (cur.kind === 'action-required' && tab.kind === 'action-required') return true
  if (cur.kind === 'platform-announcements' && tab.kind === 'platform-announcements') return true
  if (cur.kind === 'folder' && tab.kind === 'folder') {
    return cur.scopeType === tab.scopeType && cur.folderId === tab.folderId
  }
  return false
}

/** 「もっと見る」リンク先。タブによって folderId クエリを付与する。 */
const moreLink = computed<string>(() => {
  const cur = currentTab.value
  if (cur.kind === 'folder') {
    return `/notifications?folderId=${cur.folderId}&scopeType=${cur.scopeType}`
  }
  return '/notifications'
})

/** 要対応の区分アイコン（未知の区分はアイコンなし）。 */
function actionItemIcon(itemType: string): string {
  return ACTION_REQUIRED_KIND_ICON[itemType as ActionRequiredKind] ?? ''
}

// === 要対応アイテムクリック → モーダル表示（確認通知は確認画面へ遷移） ===
function onActionItemClick(item: PersonalActionItem) {
  if (item.itemType === 'CONFIRMABLE') {
    navigateTo(confirmationDetailPath(item.itemId))
  }
  else if (item.itemType === 'CIRCULATION') {
    circulationModal.value = {
      visible: true,
      item: {
        id: item.itemId,
        title: item.title,
        circulatedAt: item.circulatedAt ?? '',
        deadline: item.deadline,
      },
      scopeType: item.scopeType,
      scopeId: String(item.scopeId),
    }
  }
  else if (item.itemType === 'SURVEY') {
    surveyModal.value = {
      visible: true,
      item: {
        id: Number(item.itemId),
        title: item.title,
        deadline: item.deadline,
      },
      scopeType: item.scopeType,
      scopeId: String(item.scopeId),
    }
  }
  else if (item.itemType === 'ATTENDANCE') {
    attendanceModal.value = {
      visible: true,
      item: {
        scheduleId: Number(item.itemId),
        eventTitle: item.title,
        startsAt: item.startsAt ?? '',
      },
      scopeType: item.scopeType,
      scopeId: String(item.scopeId),
    }
  }
}

/** 完了後にアイテムをリストから除去 */
function removeActionItem(item: PersonalActionItem) {
  actionRequiredItems.value = actionRequiredItems.value.filter(
    i => !(i.itemType === item.itemType && i.itemId === item.itemId && i.scopeId === item.scopeId),
  )
}

function onCirculationConfirmed() {
  if (circulationModal.value.item) {
    const target = actionRequiredItems.value.find(
      i => i.itemType === 'CIRCULATION' && i.itemId === circulationModal.value.item!.id,
    )
    if (target) removeActionItem(target)
  }
}

function onSurveySubmitted() {
  if (surveyModal.value.item) {
    const target = actionRequiredItems.value.find(
      i => i.itemType === 'SURVEY' && Number(i.itemId) === surveyModal.value.item!.id,
    )
    if (target) removeActionItem(target)
  }
}

function onAttendanceSubmitted() {
  if (attendanceModal.value.item) {
    const target = actionRequiredItems.value.find(
      i => i.itemType === 'ATTENDANCE' && Number(i.itemId) === attendanceModal.value.item!.scheduleId,
    )
    if (target) removeActionItem(target)
  }
}

onMounted(() => {
  void load()
  void refreshSummaries()
})
onBeforeUnmount(() => {
  disposed = true
  requestGeneration++
})
</script>

<template>
  <DashboardWidgetCard
    :title="t('dashboard.widgets.notices.title')"
    icon="pi pi-bell"
    to="/notifications"
    :loading="cardLoading"
    refreshable
    @refresh="load"
  >
    <!-- フォルダタブ列（F15.3 追加） -->
    <div
      role="tablist"
      :aria-label="t('scopeFolder.notifications.byFolder')"
      class="mb-2 flex items-center gap-1 overflow-x-auto pb-1 scrollbar-thin-nav"
      data-testid="widget-notices-folder-tabs"
    >
      <button
        v-for="tabDef in tabs"
        :key="tabDef.key"
        type="button"
        role="tab"
        :aria-selected="isActiveTab(tabDef.tab) ? 'true' : 'false'"
        class="relative flex shrink-0 items-center gap-1 rounded-md px-2 py-1 text-xs font-medium whitespace-nowrap transition-colors"
        :class="
          isActiveTab(tabDef.tab)
            ? 'bg-primary/10 text-primary'
            : 'text-surface-600 hover:bg-surface-100'
        "
        :data-testid="`widget-notices-tab-${tabDef.key}`"
        @click="switchTab(tabDef.tab)"
      >
        <span>{{ tabDef.label }}</span>
        <Badge
          v-if="tabDef.unreadBadge > 0"
          :value="tabDef.unreadBadge"
          severity="danger"
          class="!min-w-[1.25rem] !text-[0.625rem]"
        />
      </button>
    </div>

    <!-- 選択中タブの取得待ち（タブ列は残し、本文だけをローディング表示にする） -->
    <div
      v-if="loading"
      class="flex justify-center py-4"
      aria-busy="true"
      data-testid="widget-notices-body-loading"
    >
      <i class="pi pi-spin pi-spinner text-xl text-surface-400" />
    </div>

    <!-- 通常タブ（すべて・フォルダ別） -->
    <template v-else-if="currentTab.kind !== 'action-required' && currentTab.kind !== 'platform-announcements'">
      <div v-if="notices.length > 0">
        <div class="mb-2 flex items-center justify-between">
          <Badge v-if="unreadCount > 0" :value="unreadCount" severity="danger" />
          <Button v-if="unreadCount > 0" :label="t('dashboard.widgets.notices.markAllRead')" text size="small" @click="onMarkAllRead" />
        </div>
        <div class="divide-y divide-surface-300 dark:divide-surface-600">
          <div
            v-for="notice in notices"
            :key="notice.id"
            class="flex items-start gap-3 py-2"
            :class="{ 'opacity-60': notice.isRead }"
          >
            <div
              class="mt-1 h-2 w-2 shrink-0 rounded-full"
              :class="notice.isRead ? 'bg-surface-300' : 'bg-primary'"
            />
            <div class="min-w-0 flex-1">
              <NuxtLink
                v-if="notice.linkUrl"
                :to="notice.linkUrl"
                class="text-sm font-medium hover:text-primary"
                @click="onMarkRead(notice.id)"
              >
                {{ notice.title }}
              </NuxtLink>
              <p v-else class="text-sm font-medium" @click="onMarkRead(notice.id)">
                {{ notice.title }}
              </p>
              <p v-if="notice.message" class="truncate text-xs text-surface-500">
                {{ notice.message }}
              </p>
            </div>
          </div>
        </div>
        <NuxtLink
          :to="moreLink"
          class="mt-2 block text-center text-xs text-primary hover:underline"
        >
          {{ t('dashboard.widgets.common.viewAll') }}
        </NuxtLink>
      </div>
      <DashboardEmptyState v-else icon="pi pi-bell-slash" :message="t('dashboard.widgets.notices.empty')" />
    </template>

    <!-- 運営お知らせタブ -->
    <template v-else-if="currentTab.kind === 'platform-announcements'">
      <div v-if="platformAnnouncementsLoading" class="flex justify-center py-4">
        <i class="pi pi-spin pi-spinner text-xl" />
      </div>
      <div
        v-else-if="platformAnnouncements.length === 0"
        class="py-6 text-center text-surface-400 dark:text-surface-500 text-sm"
      >
        {{ t('dashboard.notices.widget_notices_platform_empty') }}
      </div>
      <ul v-else class="divide-y divide-surface-200 dark:divide-surface-700">
        <li
          v-for="item in platformAnnouncements"
          :key="item.id"
          class="py-3 px-2"
        >
          <div class="flex items-start gap-2">
            <span
              class="mt-0.5 shrink-0 text-xs font-bold px-1.5 py-0.5 rounded"
              :class="{
                'bg-blue-100 text-blue-700 dark:bg-blue-900 dark:text-blue-200': item.severity === 'INFO',
                'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-200': item.severity === 'WARNING',
                'bg-red-100 text-red-700 dark:bg-red-900 dark:text-red-200': item.severity === 'URGENT',
              }"
            >{{ item.severity }}</span>
            <div class="min-w-0">
              <p class="text-sm font-medium text-surface-800 dark:text-surface-100 truncate">{{ item.title }}</p>
              <p class="text-xs text-surface-500 dark:text-surface-400 mt-0.5 line-clamp-2">{{ item.content }}</p>
            </div>
          </div>
        </li>
      </ul>
    </template>

    <!-- 要対応タブ -->
    <template v-else>
      <div v-if="actionRequiredLoading" class="py-4 text-center">
        <i class="pi pi-spin pi-spinner text-surface-400" />
      </div>
      <DashboardEmptyState
        v-else-if="actionRequiredItems.length === 0"
        icon="pi pi-check-circle"
        :message="t('dashboard.notices.actionRequiredEmpty')"
      />
      <div v-else class="divide-y divide-surface-300 dark:divide-surface-600">
        <button
          v-for="item in actionRequiredItems"
          :key="`${item.itemType}-${item.scopeId}-${item.itemId}`"
          type="button"
          class="flex w-full items-start gap-2 py-2 text-left hover:text-primary"
          :data-testid="`action-required-item-${item.itemType}-${item.itemId}`"
          @click="onActionItemClick(item)"
        >
          <i
            class="mt-0.5 shrink-0 text-xs"
            :class="actionItemIcon(item.itemType)"
          />
          <div class="min-w-0 flex-1">
            <p class="truncate text-sm font-medium">
              {{ item.title }}
            </p>
            <p class="text-xs text-surface-500">
              {{ item.scopeName }}
            </p>
          </div>
          <i class="pi pi-chevron-right shrink-0 text-xs text-surface-400" />
        </button>
      </div>
    </template>
  </DashboardWidgetCard>

  <!-- 回覧板確認モーダル -->
  <CirculationConfirmModal
    v-if="circulationModal.item"
    :visible="circulationModal.visible"
    :item="circulationModal.item"
    :scope-type="circulationModal.scopeType"
    :scope-id="circulationModal.scopeId"
    @update:visible="circulationModal.visible = $event"
    @confirmed="onCirculationConfirmed"
  />

  <!-- アンケート回答モーダル -->
  <SurveyAnswerModal
    v-if="surveyModal.item"
    :visible="surveyModal.visible"
    :item="surveyModal.item"
    :scope-type="surveyModal.scopeType"
    :scope-id="surveyModal.scopeId"
    @update:visible="surveyModal.visible = $event"
    @submitted="onSurveySubmitted"
  />

  <!-- 出席確認モーダル -->
  <AttendanceQuickModal
    v-if="attendanceModal.item"
    :visible="attendanceModal.visible"
    :item="attendanceModal.item"
    :scope-type="attendanceModal.scopeType"
    :scope-id="attendanceModal.scopeId"
    @update:visible="attendanceModal.visible = $event"
    @submitted="onAttendanceSubmitted"
  />
</template>
