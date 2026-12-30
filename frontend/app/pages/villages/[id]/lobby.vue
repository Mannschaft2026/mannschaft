<script setup lang="ts">
import { parseWallClockInTz } from '~/utils/wallClock'
/**
 * F17.1 村機能 — 井戸端会議タブ（永続シェル子）
 *
 * 設計書: docs/features/F17.1_village_community.md §4.10
 *
 * 永続シェル方式（SPA）: 村データ・権限・VillageHeader・アクションは親
 * `pages/villages/[id].vue` に集約。本ファイルはロビーパネル本体のみ。
 *
 * 構成（2 ペイン）:
 *   - 左ペイン: 日付ナビ（過去 7 日分の日次スレッド一覧 + メッセージ件数バッジ）
 *   - 右ペイン: 選択された日付のメッセージ表示
 *       - 「今日」選択時: リアルタイムチャット UI（送信フォーム表示 + WebSocket 購読）
 *       - 過去日選択時: 読み取り専用
 *
 * 注意:
 *   - WebSocket 購読 / presence は本タブのライフサイクル（onMounted / onBeforeUnmount）
 *     に紐づく。永続シェル下でもタブを離れる際に必ず購読解除・presence 停止する。
 *   - FE1 の DailyThreadResponse には threadDate / messages が無いため本ファイル内で
 *     拡張インターフェースを用意する（FE1 の改変はしない）。
 */
import dayjs from 'dayjs'
import { formatCalendarMonthDay } from '~/utils/localDate'
import type { ChatMessageResponse } from '~/types/chat'
import { mapBeMessage, type BeMessageResponse } from '~/composables/chat/chatMessageMapper'
import type {
  DailyThreadResponse,
  LobbyChannelResponse,
} from '~/types/village'
import { useVillageLobbyPresence } from '~/composables/village/useVillageLobbyPresence'
import { useVillageContext } from '~/composables/useVillageContext'

// auth は各タブで明示宣言（本コードベースの規約。親シェルも auth を持つ）。
definePageMeta({ middleware: 'auth' })

// =============================================================================
// 型補強 — FE1 の DailyThreadResponse には threadDate / messages が無い
// =============================================================================

/** 日次スレッド一覧アイテム（threadDate を含む拡張型） */
interface LobbyDailyThreadItem extends DailyThreadResponse {
  /** 設計書 §4.10.2 で返る ISO 日付（YYYY-MM-DD） */
  threadDate: string
}

/** 日次スレッド詳細レスポンス（messages を含む拡張型） */
interface LobbyDailyThreadDetail extends DailyThreadResponse {
  threadDate: string
  messages: ChatMessageResponse[]
  nextCursor: string | null
}

// =============================================================================
// ページ初期化
// =============================================================================

const route = useRoute()
const { t, locale } = useI18n()
const villageApi = useVillageApi()
const chatApi = useChatApi()
const authStore = useAuthStore()
const { userTimezone } = useDatetime()

const villageId = String(route.params.id)
const presence = useVillageLobbyPresence(villageId)

// 村本体は親シェルから inject（再フェッチしない）
const { village } = useVillageContext()

// 状態
const lobbyChannel = ref<LobbyChannelResponse | null>(null)
const dailyThreads = ref<LobbyDailyThreadItem[]>([])
const selectedDate = ref<string>('') // YYYY-MM-DD
const messages = ref<ChatMessageResponse[]>([])
const messageBody = ref<string>('')
const loading = ref<boolean>(false)
const sending = ref<boolean>(false)
const scrollPanelRef = ref<{ $el?: HTMLElement } | null>(null)

// =============================================================================
// 日付ヘルパ
// =============================================================================

/** 本日の ISO 日付（ユーザーTZ基準） */
const todayIso = computed(() => dayjs().tz(userTimezone.value).format('YYYY-MM-DD'))

/** 「今日」ボタンが選択されているか */
const isTodaySelected = computed(() => selectedDate.value === todayIso.value)

/**
 * BE から渡された ISO 文字列が parseWallClockInTz() へ安全に渡せるかを判定する。
 *
 * dayjs の timezone プラグインは内部で Intl.DateTimeFormat を使ってオフセットを
 * 算出するため、不正値（NaN Date）を渡すと `parseWallClockInTz()` 呼び出しの時点で
 * `RangeError: Invalid time value` を投げてタブ全体がクラッシュする
 * （Issue #2358）。tz プラグインを経由しないプレーンな `dayjs()` で
 * 事前に isValid() を確認してから tz 変換を行うことで根治する。
 */
function isValidIso(value: string | null | undefined): value is string {
  return !!value && dayjs(value).isValid()
}

/** 日付の表示ラベル（今日 / 昨日 / それ以外は localized 短縮形） */
function formatDateLabel(iso: string): string {
  if (iso === todayIso.value) return t('village.lobby.today')
  if (!isValidIso(iso)) return iso
  const today = parseWallClockInTz(todayIso.value, userTimezone.value)
  const target = parseWallClockInTz(iso, userTimezone.value)
  const diffDays = today.diff(target, 'day')
  if (diffDays === 1) return t('village.lobby.yesterday')
  // 月日表記
  return formatCalendarMonthDay(target.format('YYYY-MM-DD'), locale.value)
}

/**
 * メッセージの送信時刻を安全にフォーマットする。
 * createdAt が不正・欠落の場合は RangeError を投げず `--:--` にフォールバックする。
 */
function formatMessageTime(iso: string | null | undefined): string {
  if (!isValidIso(iso)) return '--:--'
  // API の LocalDateTime に加え、楽観表示は toISOString() を使う。
  const time = /(?:Z|[+-]\d{2}:\d{2})$/i.test(iso)
    ? dayjs(iso).tz(userTimezone.value)
    : parseWallClockInTz(iso, userTimezone.value)
  return time.format('HH:mm')
}

// =============================================================================
// データ取得
// =============================================================================

async function loadLobbyChannel() {
  lobbyChannel.value = await villageApi.getLobbyChannel(villageId)
}

async function loadDailyThreads() {
  const res = await villageApi.listDailyThreads(villageId, 7)
  // 拡張型に reshape（threadDate を含むことを設計書で保証）
  const threads = (res.threads ?? []) as LobbyDailyThreadItem[]
  // 念のため新しい順にソート
  dailyThreads.value = [...threads].sort((a, b) =>
    a.threadDate < b.threadDate ? 1 : a.threadDate > b.threadDate ? -1 : 0,
  )
}

/** 過去日: 既存 DailyThreadResponse.messages から取得（読み取り専用） */
async function loadPastDayMessages(date: string) {
  loading.value = true
  try {
    const res = (await villageApi.getDailyThread(villageId, date)) as LobbyDailyThreadDetail
    messages.value = res.messages ?? []
  }
  finally {
    loading.value = false
  }
}

/** 今日: 既存 chat API でメッセージ取得 + WebSocket 購読 */
async function loadTodayMessages() {
  if (!lobbyChannel.value) return
  loading.value = true
  try {
    const res = await chatApi.getMessages(lobbyChannel.value.chatChannelId)
    // chatApi.getMessages は ChatMessageListResponse（data 配列 + meta）を返す
    // バックエンドが古い順か新しい順かを問わず、表示は古い順で揃える
    const sorted = [...res.data].sort((a, b) =>
      a.createdAt < b.createdAt ? -1 : a.createdAt > b.createdAt ? 1 : 0,
    )
    messages.value = sorted
    nextTick(() => scrollToBottom())
  }
  finally {
    loading.value = false
  }
}

// =============================================================================
// WebSocket リアルタイム受信
// =============================================================================

const wsEventBus = useEventBus<{ type: string, data: unknown }>('chat:ws:event')

const offWsEvent = wsEventBus.on((event) => {
  // 今日のチャネルへの MESSAGE_CREATED のみ反映
  if (!isTodaySelected.value || !lobbyChannel.value) return
  if (event.type === 'MESSAGE_CREATED') {
    // WS の data は BE ネスト生形状のため、マッパーで FE フラット型へ変換する
    const newMsg = mapBeMessage(event.data as BeMessageResponse, authStore.user?.id)
    if (newMsg.channelId !== lobbyChannel.value.chatChannelId) return
    if (!messages.value.some(m => m.id === newMsg.id)) {
      messages.value.push(newMsg)
      nextTick(() => scrollToBottom())
    }
  }
  else if (event.type === 'MESSAGE_DELETED') {
    const deleted = event.data as { id: number }
    const idx = messages.value.findIndex(m => m.id === deleted.id)
    if (idx !== -1) {
      const original = messages.value[idx]
      if (original) {
        messages.value[idx] = { ...original, isDeleted: true, body: null, sender: null }
      }
    }
  }
})

// =============================================================================
// 日付選択 / 送信
// =============================================================================

async function onSelectDate(date: string) {
  if (selectedDate.value === date) return
  selectedDate.value = date
  if (date === todayIso.value) {
    await loadTodayMessages()
  }
  else {
    await loadPastDayMessages(date)
  }
}

async function onSend() {
  const body = messageBody.value.trim()
  if (!body || !lobbyChannel.value || sending.value) return
  sending.value = true
  try {
    const res = await chatApi.sendMessage(lobbyChannel.value.chatChannelId, body)
    // バックエンドは { data: ChatMessageResponse } で返す（useChatApi 参照）
    const created = res.data
    // WebSocket でも届く可能性があるため重複チェック
    if (!messages.value.some(m => m.id === created.id)) {
      messages.value.push(created)
      nextTick(() => scrollToBottom())
    }
    messageBody.value = ''
  }
  finally {
    sending.value = false
  }
}

function scrollToBottom() {
  const root = scrollPanelRef.value?.$el
  if (!root) return
  // PrimeVue ScrollPanel 内のスクロール用要素を探索
  const content = root.querySelector<HTMLElement>('.p-scrollpanel-content')
  if (content) {
    content.scrollTop = content.scrollHeight
  }
  else {
    root.scrollTop = root.scrollHeight
  }
}

// =============================================================================
// ライフサイクル
// =============================================================================

async function initialize() {
  await Promise.all([loadLobbyChannel(), loadDailyThreads()])
  // 今日のスレッドが一覧に無ければ仮想的に追加
  const hasToday = dailyThreads.value.some(thread => thread.threadDate === todayIso.value)
  if (!hasToday) {
    // バックエンド未生成の場合に備えてダミー要素を先頭に挿入（メッセージ件数 0）
    dailyThreads.value = [
      {
        id: lobbyChannel.value?.todayThreadId ?? '',
        villageId,
        chatChannelId: lobbyChannel.value?.chatChannelId ?? 0,
        threadDate: todayIso.value,
        messageCount: 0,
        summary: null,
        createdAt: dayjs().toISOString(),
      } as LobbyDailyThreadItem,
      ...dailyThreads.value,
    ]
  }
  // デフォルトで今日を選択
  selectedDate.value = todayIso.value
  await loadTodayMessages()
  // WebSocket 購読開始
  if (lobbyChannel.value) {
    chatApi.subscribeChannel(lobbyChannel.value.chatChannelId)
  }
  // 在席インジケーター開始（今日のみ）
  presence.start()
}

onMounted(() => {
  initialize()
})

onBeforeUnmount(() => {
  offWsEvent()
  if (lobbyChannel.value) {
    chatApi.unsubscribeChannel(lobbyChannel.value.chatChannelId)
  }
  presence.stop()
})
</script>

<template>
  <div v-if="village">
    <div class="flex h-[calc(100vh-18rem)] overflow-hidden rounded-xl border border-surface-200 dark:border-surface-700 mt-4 mx-2 sm:mx-4">
      <!-- ============================================================ -->
      <!-- A. 左ペイン: 日付ナビ                                          -->
      <!-- ============================================================ -->
      <aside class="w-44 sm:w-56 shrink-0 border-r border-surface-200 dark:border-surface-700 bg-surface-50 dark:bg-surface-800 overflow-y-auto">
        <div class="p-3 border-b border-surface-200 dark:border-surface-700">
          <h3 class="text-sm font-semibold text-surface-700 dark:text-surface-200">
            <i class="pi pi-calendar mr-2" />
            {{ t('village.lobby.daily') }}
          </h3>
        </div>
        <ul class="py-1">
          <li v-for="thread in dailyThreads" :key="thread.threadDate">
            <button
              type="button"
              class="w-full flex items-center justify-between gap-2 px-3 py-2 text-left text-sm transition-colors"
              :class="
                selectedDate === thread.threadDate
                  ? 'bg-primary-100 dark:bg-primary-900 text-primary-800 dark:text-primary-100 font-semibold'
                  : 'hover:bg-surface-100 dark:hover:bg-surface-700 text-surface-700 dark:text-surface-200'
              "
              @click="onSelectDate(thread.threadDate)"
            >
              <span class="flex items-center gap-2 min-w-0">
                <i
                  :class="
                    thread.threadDate === todayIso ? 'pi pi-circle-fill text-primary-500' : 'pi pi-circle text-surface-400'
                  "
                  class="text-[6px]"
                />
                <span class="truncate">{{ formatDateLabel(thread.threadDate) }}</span>
              </span>
              <Badge
                v-if="thread.messageCount > 0"
                :value="thread.messageCount"
                severity="secondary"
                size="small"
              />
            </button>
          </li>
        </ul>
      </aside>

      <!-- ============================================================ -->
      <!-- B. 右ペイン: メッセージ                                        -->
      <!-- ============================================================ -->
      <section class="flex-1 flex flex-col bg-surface-0 dark:bg-surface-900 min-w-0">
        <!-- 状態ラベル -->
        <header class="px-4 py-2 border-b border-surface-200 dark:border-surface-700 flex items-center justify-between">
          <h2 class="text-base font-semibold text-surface-800 dark:text-surface-100">
            <i class="pi pi-comments mr-2" />
            {{ formatDateLabel(selectedDate) }}
          </h2>
          <span
            v-if="isTodaySelected"
            class="text-xs text-primary-700 dark:text-primary-300 flex items-center gap-1"
          >
            <i class="pi pi-bolt" />
            {{ t('village.lobby.realtime') }}
          </span>
          <!-- 在席インジケーター（今日のみ） -->
          <div
            v-if="isTodaySelected && presence.activeCount.value > 0"
            class="flex items-center gap-1.5 text-xs text-surface-500 dark:text-surface-400"
          >
            <div class="flex -space-x-1.5">
              <div
                v-for="m in presence.members.value.slice(0, 5)"
                :key="m.userId"
                class="w-6 h-6 rounded-full bg-primary-100 dark:bg-primary-800 border-2 border-white dark:border-surface-900 flex items-center justify-center text-[9px] font-bold text-primary-700 dark:text-primary-200 uppercase"
                :title="m.nickname || '?'"
              >
                {{ m.nickname ? m.nickname[0] : '?' }}
              </div>
            </div>
            <span>{{ t('village.lobby.presence.count', { count: presence.activeCount.value }) }}</span>
          </div>
        </header>

        <!-- メッセージ表示 -->
        <ScrollPanel
          ref="scrollPanelRef"
          class="flex-1"
          style="width: 100%; height: 100%;"
        >
          <div class="p-4 space-y-3">
            <div v-if="loading" class="text-center text-surface-400 py-6">
              <i class="pi pi-spin pi-spinner text-xl" />
            </div>
            <div
              v-else-if="messages.length === 0"
              class="text-center text-surface-400 py-12 text-sm"
            >
              {{ t('village.lobby.empty') }}
            </div>
            <div
              v-for="msg in messages"
              v-else
              :key="msg.id"
              class="flex gap-3"
            >
              <div class="w-9 h-9 rounded-full bg-surface-300 dark:bg-surface-600 flex items-center justify-center text-white text-sm shrink-0">
                <i class="pi pi-user" />
              </div>
              <div class="flex-1 min-w-0">
                <div class="flex items-center gap-2 text-xs text-surface-500">
                  <span class="font-semibold text-surface-700 dark:text-surface-200">
                    {{ msg.sender?.displayName ?? '—' }}
                  </span>
                  <span>{{ formatMessageTime(msg.createdAt) }}</span>
                  <span v-if="msg.isEdited" class="italic">*</span>
                </div>
                <div
                  class="text-sm whitespace-pre-wrap break-words"
                  :class="msg.isDeleted ? 'italic text-surface-400' : 'text-surface-800 dark:text-surface-100'"
                >
                  {{ msg.isDeleted ? '—' : msg.body }}
                </div>
              </div>
            </div>
          </div>
        </ScrollPanel>

        <!-- 送信フォーム（今日のみ） -->
        <footer
          v-if="isTodaySelected"
          class="border-t border-surface-200 dark:border-surface-700 p-3 bg-surface-50 dark:bg-surface-800"
        >
          <div class="flex items-end gap-2">
            <Textarea
              v-model="messageBody"
              :placeholder="t('village.lobby.placeholder')"
              :rows="2"
              auto-resize
              class="flex-1"
              :disabled="sending"
              @keydown.enter.exact.prevent="onSend"
            />
            <Button
              :label="t('village.action.submit')"
              icon="pi pi-send"
              :loading="sending"
              :disabled="!messageBody.trim()"
              @click="onSend"
            />
          </div>
        </footer>
      </section>
    </div>
  </div>
</template>
