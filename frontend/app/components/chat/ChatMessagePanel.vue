<script setup lang="ts">
import { useDebounceFn, useEventBus } from '@vueuse/core'
import type { ChatChannelResponse, ChatMessageResponse } from '~/types/chat'
import {
  mapBeMessage,
  aggregateReactions,
  mergeMyReactions,
  type BeMessageResponse,
  type BeReaction,
} from '~/composables/chat/chatMessageMapper'
import { useChatMembershipInvite } from '~/composables/chat/useChatMembershipInvite'
import { useChatReadSync } from '~/composables/chat/useChatReadSync'
import { useChatListSync } from '~/composables/chat/useChatListSync'
import { isMembershipGatedChannelType } from '~/utils/chatChannelType'
import type { ActiveThreadItem } from './message-panel/ChatActiveThreadsDrawer.vue'

const props = withDefaults(defineProps<{
  channel: ChatChannelResponse
  canPin?: boolean
  canDelete?: boolean
  /** 送信できるか（既定 true。false なら入力欄を無効化し、スレッド返信も送れない） */
  canSend?: boolean
  teamId?: string
  organizationId?: string
}>(), {
  canSend: true,
  teamId: undefined,
  organizationId: undefined,
})

const emit = defineEmits<{
  channelCreated: [channel: ChatChannelResponse]
}>()

const showInviteDialog = ref(false)
const showMembershipInviteDialog = ref(false)

const { joinInvite, declineInvite } = useChatMembershipInvite()
const { t } = useI18n()

const {
  getMessages,
  getMessage,
  sendTyping,
  addReaction,
  removeReaction,
  togglePin,
  editMessage,
  deleteMessage,
  bookmarkMessage,
  removeBookmark,
  getActiveThreads,
  subscribeChannel,
  unsubscribeChannel,
  wsConnectionFailed,
  wsUnauthenticated,
  isChannelDenied,
  isChannelClosed,
} = useChatApi()
// 購読拒否（閲覧権限なし）と未認証（再ログインが必要）は別の状態として出し分ける。
const channelDenied = computed(() => isChannelDenied(props.channel.id))
const channelClosed = computed(() => isChannelClosed(props.channel.id))
const { showSuccess, showError } = useNotification()
const authStore = useAuthStore()
const { markChannelRead } = useChatReadSync()
// 編集・削除は BE が部屋のプレビュー・未読数を更新する。一覧へ伝えて取り直させる（CMP-261105-1507）
const { notifyChannelContentChanged } = useChatListSync()

/**
 * 他人の投稿も削除できるか（F04.2 §5）。ページが渡す管理者フラグ（スコープ ADMIN）に加え、
 * チャンネルの OWNER / ADMIN も他人の投稿を削除できる。本人の投稿は ChatMessageList が isMine で判定する。
 */
const canDeleteOthers = computed(() => {
  const role = props.channel.viewer?.role
  return Boolean(props.canDelete) || role === 'OWNER' || role === 'ADMIN'
})

useChatChannelEventListener(props.channel.id)

const messages = ref<ChatMessageResponse[]>([])
const loading = ref(false)
const nextCursor = ref<string | null>(null)
const hasMore = ref(false)

// ChatMessageList の scrollContainer 参照を取得するための ref
const messageListRef = ref<{ scrollContainer: HTMLElement | null } | null>(null)
const scrollContainer = computed(() => messageListRef.value?.scrollContainer ?? null)

// --- スレッド展開パネル（新版: ChatThreadPanel コンポーネントへ委譲） ---
const threadRootMessageId = ref<number | null>(null)

function openThread(messageId: number) {
  threadRootMessageId.value = messageId
}

function closeThread() {
  threadRootMessageId.value = null
}

// --- アクティブスレッドドロワー ---
const showActiveThreadsDrawer = ref(false)
const activeThreadCount = ref(0)

/** チャンネルの active_thread_count を channel 拡張フィールドから取得（または API で別途取得） */
const channelActiveThreadCount = computed(() => {
  // ChatChannelResponse に active_thread_count が含まれる場合はそちらを優先
  const ch = props.channel as ChatChannelResponse & { activeThreadCount?: number }
  return ch.activeThreadCount ?? activeThreadCount.value
})

const activeThreads = ref<ActiveThreadItem[]>([])
const activeThreadsLoading = ref(false)
const activeThreadsNextCursor = ref<string | null>(null)
const activeThreadsHasMore = ref(false)

async function loadActiveThreads(cursor?: string) {
  activeThreadsLoading.value = true
  try {
    const res = await getActiveThreads(props.channel.id, cursor)
    if (!cursor) {
      activeThreads.value = res.data
    } else {
      activeThreads.value.push(...res.data)
    }
    activeThreadCount.value = res.data.length
    activeThreadsNextCursor.value = res.meta.nextCursor
    activeThreadsHasMore.value = res.meta.hasMore
  } catch {
    // アクティブスレッド取得失敗はサイレント（バッジ非表示のみ）
  } finally {
    activeThreadsLoading.value = false
  }
}

function openActiveThreadsDrawer() {
  showActiveThreadsDrawer.value = true
  loadActiveThreads()
}

function onActiveThreadSelected(threadId: number) {
  openThread(threadId)
  showActiveThreadsDrawer.value = false
}

/** チャンネルを切り替えるたびに進める世代。切り替え前に始めた取得の結果は、同じチャンネルへ戻っても使わない。 */
let channelGeneration = 0

/**
 * 一覧を取得する。開始時のチャンネルと世代を覚えておき、応答が返るまでにチャンネルを切り替えていたら
 * （A→B も A→B→A も）その応答は捨てる（一覧・カーソル・既読・読み込み中の表示を古い応答で書き換えない。CMP-261222-2300）。
 */
async function loadMessages(cursor?: string) {
  const channelId = props.channel.id
  const generation = channelGeneration
  const stale = () => channelGeneration !== generation || props.channel.id !== channelId
  loading.value = true
  try {
    const res = await getMessages(channelId, cursor)
    if (stale()) return
    nextCursor.value = res.meta.nextCursor
    hasMore.value = res.meta.hasMore
    if (!cursor) {
      messages.value = res.data.reverse()
      await nextTick()
      scrollToBottom()
    } else {
      const prevHeight = scrollContainer.value?.scrollHeight || 0
      messages.value.unshift(...res.data.reverse())
      await nextTick()
      if (scrollContainer.value) {
        scrollContainer.value.scrollTop = scrollContainer.value.scrollHeight - prevHeight
      }
    }
  } catch {
    if (stale()) return
    showError(t('chat.message.loadFailed'))
    return
  } finally {
    if (!stale()) loading.value = false
  }
  if (stale()) return
  await markCurrentChannelRead()
}

/**
 * 表示中チャンネルを既読にする（CMP-261105-1507）。完了を待ち、成功したら一覧・タブの未読バッジを消す。
 * 既読の対象はメンバー行を持つ種別（DM・グループ DM・チーム/組織チャンネル）だけ。本文を読めた時点で利用者は
 * メンバーである。村ロビー・イベント・大会チャットはメンバー行を持たないので対象外。
 * viewer の有無では判定しない（作成・招待の応答は viewer を持たないため、正規のメンバーでも既読にならなかった）。
 * 失敗は握りつぶさずに通知する。
 */
async function markCurrentChannelRead() {
  if (!isMembershipGatedChannelType(props.channel.identity?.channelType)) return
  try {
    await markChannelRead(props.channel.id)
  } catch {
    showError(t('chat.message.markReadFailed'))
  }
}

function scrollToBottom() {
  if (scrollContainer.value) {
    scrollContainer.value.scrollTop = scrollContainer.value.scrollHeight
  }
}

/**
 * 自分のリアクションの追加・取り消し（CMP-261222-2300 Codex 検分5回目 P2-2）。
 *
 * BE は REST の応答より前に REACTION_UPDATED を配信するので、API の応答を待つ間に行が配信で新しいオブジェクトへ
 * 置き換わることがある。操作を始めたときの行を応答の後に書き換えると、表示中の行に本人の状態が載らない。
 * そこで応答の後に現在の行を ID で引き直して当てる（applyOwnReaction）。
 */
async function onReaction(messageId: number, emoji: string) {
  const before = messages.value.find((m) => m.id === messageId)
  if (!before) return
  const removing = before.myReactions.includes(emoji)
  try {
    if (removing) await removeReaction(messageId, emoji)
    else await addReaction(messageId, emoji)
  } catch {
    showError(t('chat.message.reactionFailed'))
    return
  }
  applyOwnReaction(messageId, emoji, removing, before)
}

/**
 * 成功した自分のリアクション操作を、表示中の行（ID で引き直した現在の行）に当てる。
 *
 * - 本人の状態（myReactions）: 操作の結果をそのまま当てる。名無しの対象の本人は配信の userId が null なので、
 *   配信からは見分けられない（mergeMyReactions は手元の状態を保つだけ）。
 * - 件数（reactionSummary・reactionCount）: 正はサーバーの状態とする。配信（REACTION_UPDATED）・単件取得は件数を
 *   絶対値で置き換え、そのたびに行を新しいオブジェクトにする。操作を始めてから行が置き換わっていれば、サーバーの
 *   状態が既に届いている（この操作を含むかどうかに関わらず、この操作の配信は絶対値で届く）ので、件数には手を
 *   付けない。置き換わっていなければ、この操作の配信はまだ届いていないので手元で 1 件だけ加減し、後から届く配信の
 *   絶対値で置き換わる。どちらの順序でも、サーバーが数えた件数に手元の加減を重ねることはない。
 */
function applyOwnReaction(messageId: number, emoji: string, removed: boolean, before: ChatMessageResponse) {
  const idx = messages.value.findIndex((m) => m.id === messageId)
  if (idx === -1) return
  const current = messages.value[idx]!
  const myReactions = removed
    ? current.myReactions.filter((e) => e !== emoji)
    : mergeMyReactions(current.myReactions, [emoji])
  let { reactionSummary, reactionCount } = current
  if (current === before) {
    const delta = removed ? -1 : 1
    const next = (reactionSummary[emoji] ?? 0) + delta
    reactionSummary = next > 0
      ? { ...reactionSummary, [emoji]: next }
      : Object.fromEntries(Object.entries(reactionSummary).filter(([k]) => k !== emoji))
    reactionCount = Math.max(0, reactionCount + delta)
  }
  messages.value[idx] = { ...current, myReactions, reactionSummary, reactionCount }
}

async function onPin(messageId: number) {
  const msg = messages.value.find((m) => m.id === messageId)
  if (!msg) return
  try {
    await togglePin(messageId, !msg.isPinned)
    msg.isPinned = !msg.isPinned
    showSuccess(msg.isPinned ? t('chat.message.pinned') : t('chat.message.unpinned'))
  } catch {
    showError(t('chat.message.pinFailed'))
  }
}

async function onDelete(messageId: number) {
  try {
    await deleteMessage(messageId)
    const msg = messages.value.find((m) => m.id === messageId)
    if (msg) {
      msg.isDeleted = true
      msg.body = null
      msg.sender = null
      msg.isMine = false
      msg.canEdit = false
      msg.canDelete = false
    }
    notifyChannelContentChanged(props.channel.id)
    showSuccess(t('chat.message.deleteSuccess'))
  } catch {
    showError(t('chat.message.deleteFailed'))
  }
}

// --- 本人の投稿の編集（CMP-261105-1507） ---
const editingMessageId = ref<number | null>(null)
const editingBody = ref('')
const editSaving = ref(false)
const showEditDialog = computed({
  get: () => editingMessageId.value !== null,
  set: (open: boolean) => {
    if (!open) editingMessageId.value = null
  },
})

function onEdit(messageId: number) {
  const msg = messages.value.find((m) => m.id === messageId)
  if (!msg) return
  editingBody.value = msg.body ?? ''
  editingMessageId.value = messageId
}

async function onEditSave(body: string) {
  const messageId = editingMessageId.value
  if (messageId === null) return
  editSaving.value = true
  try {
    const res = await editMessage(messageId, body)
    const idx = messages.value.findIndex((m) => m.id === messageId)
    if (idx !== -1) messages.value[idx] = res.data
    editingMessageId.value = null
    notifyChannelContentChanged(props.channel.id)
    showSuccess(t('chat.message.editSuccess'))
  } catch {
    showError(t('chat.message.editFailed'))
  } finally {
    editSaving.value = false
  }
}

async function onBookmark(messageId: number) {
  const msg = messages.value.find((m) => m.id === messageId)
  if (!msg) return
  try {
    if (msg.isBookmarked) {
      await removeBookmark(messageId)
      msg.isBookmarked = false
    } else {
      await bookmarkMessage(messageId)
      msg.isBookmarked = true
    }
  } catch {
    showError(t('chat.message.bookmarkFailed'))
  }
}

function onSent() {
  loadMessages()
  // 一覧のプレビュー（最後の発言）・並びを最新にする（重複通知は一覧側の reloadSilently がまとめる）
  notifyChannelContentChanged(props.channel.id)
}

// ============================================================
// 承諾型招待カード（F04.12）— 承諾 / 辞退
// ============================================================

/** 承諾/辞退 API 実行中の招待トークン（招待カードのボタンローディング用・多重送信防止）。 */
const pendingInviteToken = ref<number | null>(null)

/**
 * 招待カードの状態をローカルで差し替える（設計書 A-2）。
 *
 * 既存 WS は MESSAGE_CREATED のみで MESSAGE_UPDATED を招待カードに使わないため、
 * ユーザーが操作した当該カード（messageId 既知）を直接 JOINED/REVOKED へ差し替える。
 * 発行者側 DM は次回フェッチ時に BE が inviteData.status を再導出して最終整合する。
 */
function updateInviteStatus(messageId: number, status: 'JOINED' | 'REVOKED') {
  const msg = messages.value.find((m) => m.id === messageId)
  if (msg && msg.inviteData) {
    msg.inviteData = { ...msg.inviteData, status }
  }
}

async function onInviteJoin(messageId: number, tokenId: number) {
  if (pendingInviteToken.value) return
  pendingInviteToken.value = tokenId
  try {
    await joinInvite(tokenId)
    updateInviteStatus(messageId, 'JOINED')
    showSuccess(t('chat.invite.joinedSuccess'))
  } catch {
    showError(t('chat.invite.error.joinFailed'))
  } finally {
    pendingInviteToken.value = null
  }
}

async function onInviteDecline(messageId: number, tokenId: number) {
  if (pendingInviteToken.value) return
  pendingInviteToken.value = tokenId
  try {
    await declineInvite(tokenId)
    updateInviteStatus(messageId, 'REVOKED')
    showSuccess(t('chat.invite.declinedSuccess'))
  } catch {
    showError(t('chat.invite.error.declineFailed'))
  } finally {
    pendingInviteToken.value = null
  }
}

// ============================================================
// タイピングインジケーター
// ============================================================

/** 入力中ユーザーのマップ（userId → displayName）*/
const typingUsers = ref<Map<number, string>>(new Map())

/** タイピング自動消去タイマー（userId → タイマーID） */
const typingTimers: Record<number, ReturnType<typeof setTimeout>> = {}

/** タイピング通知を STOMP でデバウンス送信する（2秒間隔）。ChatMessageInput の typing イベントで呼ばれる。 */
const debouncedSendTyping = useDebounceFn(() => {
  sendTyping(props.channel.id)
}, 2000)

// ============================================================
// WebSocket STOMP 購読 — メッセージリアルタイム受信
// ============================================================

/** WebSocket イベント受信ハンドラ（MESSAGE_CREATED / UPDATED / DELETED / REACTION_UPDATED） */
const wsEventBus = useEventBus<{ type: string; data: unknown; fromRest?: boolean }>('chat:ws:event')

/**
 * 新規・更新の通知は内容を信用せず、単件取得で取り直す（CMP-261222-2300）。
 * 共通配信には閲覧者ごとの判定が載らないため。取得の追い越しは messageId ごとの通番で捨てる。
 * 通番はコンポーネントの生存期間を通して増やし続け、チャンネルを行き来しても再利用しない
 * （A→B→A と戻ったとき、最初に A で始めた古い取得が、戻った後の新しい取得と同じ番号にならないため）。
 */
const fetchTokens = new Map<number, number>()
let fetchSequence = 0
/** 新規の通知を受けて、まだ一覧に出していないメッセージ */
const pendingCreates = new Set<number>()
/** 新規の通知を受けた順。取得の完了順ではなく、この順で並べる。 */
const arrivalOrder = new Map<number, number>()
let arrivalSequence = 0
/** 単件取得の最中のメッセージ */
const inFlight = new Set<number>()
type ReactionPatch = Pick<ChatMessageResponse, 'reactionSummary' | 'reactionCount'> & {
  /** 配信のうち userId が自分と一致した分。自分のリアクションは手元の状態に足すだけにする（mergeMyReactions） */
  visibleMine: string[]
}

/** リアクション更新を行に当てる。自分のリアクションは手元の状態を保つ（名無しの対象の本人は配信で見分けられない）。 */
function applyReactionPatch(message: ChatMessageResponse, patch: ReactionPatch): ChatMessageResponse {
  return {
    ...message,
    reactionSummary: patch.reactionSummary,
    reactionCount: patch.reactionCount,
    myReactions: mergeMyReactions(message.myReactions, patch.visibleMine),
  }
}
/**
 * 単件取得の最中に届いたリアクション更新（取得結果より新しい）。messageId ごとに最後の1件だけ持ち、
 * 取得結果を出すときに上から当てる（後から返った取得結果で新しいリアクションを古い値に戻さない。
 * 新規メッセージの取得中に届いたリアクションも捨てない）。新しい取得を始めたら、その取得が
 * それまでのリアクションを含むので捨てる。
 */
const reactionPatches = new Map<number, ReactionPatch>()

function nextFetchToken(messageId: number): number {
  const token = ++fetchSequence
  fetchTokens.set(messageId, token)
  return token
}

function upsertMessage(fetched: ChatMessageResponse) {
  const patch = fetched.loadFailed ? undefined : reactionPatches.get(fetched.id)
  reactionPatches.delete(fetched.id)
  const message = patch ? applyReactionPatch(fetched, patch) : fetched
  const isCreate = pendingCreates.delete(message.id)
  const idx = messages.value.findIndex((m) => m.id === message.id)
  if (idx !== -1) {
    messages.value[idx] = message
    return
  }
  if (!isCreate) return
  const order = arrivalOrder.get(message.id) ?? 0
  const later = messages.value.findIndex((m) => (arrivalOrder.get(m.id) ?? 0) > order)
  if (later === -1) messages.value.push(message)
  else messages.value.splice(later, 0, message)
  nextTick(() => scrollToBottom())
}

function markDeleted(messageId: number) {
  nextFetchToken(messageId)
  pendingCreates.delete(messageId)
  inFlight.delete(messageId)
  reactionPatches.delete(messageId)
  const idx = messages.value.findIndex((m) => m.id === messageId)
  if (idx === -1) return
  messages.value[idx] = {
    ...messages.value[idx]!,
    isDeleted: true,
    loadFailed: false,
    body: null,
    sender: null,
    isMine: false,
    canEdit: false,
    canDelete: false,
  }
}

/** 取り直せなかった行。通知に載っていた内容は使わない（本名を推測して出さない）。 */
function failedMessage(messageId: number): ChatMessageResponse {
  const current = messages.value.find((m) => m.id === messageId)
  const blank = mapBeMessage({
    id: messageId,
    channelId: props.channel.id,
    senderId: null,
    thread: null,
    content: null,
    engagement: null,
    audit: null,
  })
  return {
    ...blank,
    parentId: current?.parentId ?? null,
    createdAt: current?.createdAt ?? '',
    loadFailed: true,
  }
}

async function refetchMessage(messageId: number) {
  const channelId = props.channel.id
  const generation = channelGeneration
  const token = nextFetchToken(messageId)
  const stale = () =>
    fetchTokens.get(messageId) !== token || channelGeneration !== generation || props.channel.id !== channelId
  // この取得はここまでのリアクションを含むので、それより前に届いた保留分は当てない
  reactionPatches.delete(messageId)
  inFlight.add(messageId)
  try {
    const res = await getMessage(channelId, messageId)
    if (stale()) return
    inFlight.delete(messageId)
    upsertMessage(res.data)
  } catch (error) {
    if (stale()) return
    inFlight.delete(messageId)
    const status = (error as { statusCode?: number }).statusCode
    if (status === 404) markDeleted(messageId)
    // 403 などの拒否は内容を出さない。ネットワーク断・5xx は再読込の案内を出す。
    else if (status === undefined || status >= 500) upsertMessage(failedMessage(messageId))
    else reactionPatches.delete(messageId)
  }
}

const offWsEvent = wsEventBus.on((event) => {
  const currentUserId = authStore.user?.id
  if (event.type === 'MESSAGE_CREATED' || event.type === 'MESSAGE_UPDATED') {
    const notified = event.data as { id: number; channelId?: number }
    if (notified.channelId != null && notified.channelId !== props.channel.id) return
    if (event.type === 'MESSAGE_CREATED' && !arrivalOrder.has(notified.id)) {
      arrivalOrder.set(notified.id, ++arrivalSequence)
    }
    if (event.fromRest) {
      // 再接続のキャッチアップ（REST の応答そのもの）。重複は足さない。
      if (!messages.value.some((m) => m.id === notified.id)) {
        messages.value.push(mapBeMessage(event.data as BeMessageResponse, currentUserId))
        nextTick(() => scrollToBottom())
      }
    } else {
      if (event.type === 'MESSAGE_CREATED') pendingCreates.add(notified.id)
      void refetchMessage(notified.id)
    }
    // 他者の新着・自分の送信の WS 反射でも、一覧のプレビューを最新にする
    notifyChannelContentChanged(props.channel.id)
  } else if (event.type === 'MESSAGE_DELETED') {
    markDeleted((event.data as { id: number }).id)
    notifyChannelContentChanged(props.channel.id)
  } else if (event.type === 'REACTION_UPDATED') {
    // BE は { messageId, reactions[] }（生）を送るため、ここで集計形へ変換する
    const reaction = event.data as { messageId: number; reactions: BeReaction[] }
    const { reactionSummary, myReactions: visibleMine } = aggregateReactions(
      reaction.reactions ?? [],
      currentUserId,
    )
    const patch: ReactionPatch = { reactionSummary, visibleMine, reactionCount: (reaction.reactions ?? []).length }
    // 取得中なら、取得結果を出すときにこの値を当てる（取得結果の古いリアクションで上書きさせない）
    if (inFlight.has(reaction.messageId)) reactionPatches.set(reaction.messageId, patch)
    const idx = messages.value.findIndex((m) => m.id === reaction.messageId)
    if (idx !== -1) {
      messages.value[idx] = applyReactionPatch(messages.value[idx]!, patch)
    }
  } else if (event.type === 'TYPING') {
    const typing = event.data as { userId: number; displayName: string }
    const currentUserId = authStore.user?.id
    if (typing.userId === currentUserId) return
    typingUsers.value.set(typing.userId, typing.displayName)
    if (typingTimers[typing.userId]) clearTimeout(typingTimers[typing.userId])
    typingTimers[typing.userId] = setTimeout(() => {
      typingUsers.value.delete(typing.userId)
    }, 3000)
  }
})

watch(
  () => props.channel.id,
  (newId, oldId) => {
    if (oldId !== undefined) {
      unsubscribeChannel(oldId)
    }
    channelGeneration++
    fetchTokens.clear()
    pendingCreates.clear()
    arrivalOrder.clear()
    inFlight.clear()
    reactionPatches.clear()
    closeThread()
    loadMessages()
    // アクティブスレッド数をリセット
    activeThreadCount.value = 0
    activeThreads.value = []
    subscribeChannel(newId)
    // チャンネル切り替え時にタイピングインジケーターをリセット
    typingUsers.value = new Map()
    for (const timerId of Object.values(typingTimers)) {
      clearTimeout(timerId)
    }
  },
)
onMounted(() => {
  loadMessages()
  subscribeChannel(props.channel.id)
})
onUnmounted(() => {
  unsubscribeChannel(props.channel.id)
  offWsEvent()
  for (const timerId of Object.values(typingTimers)) {
    clearTimeout(timerId)
  }
})
</script>

<template>
  <div class="flex h-full flex-col">
    <!-- 接続失敗バナー -->
    <div v-if="wsUnauthenticated" class="reconnect-warning" role="status">
      <span>{{ $t('chat.connection.unauthenticated') }}</span>
    </div>
    <div v-else-if="channelClosed" class="reconnect-warning" role="status">
      <span>{{ $t('chat.connection.closed') }}</span>
    </div>
    <div v-else-if="channelDenied" class="reconnect-warning" role="status">
      <span>{{ $t('chat.connection.denied') }}</span>
    </div>
    <div v-else-if="wsConnectionFailed" class="reconnect-warning">
      <span>{{ $t('chat.connection.failed') }}</span>
    </div>

    <!-- チャンネルヘッダー -->
    <ChatChannelHeader
      :channel="channel"
      @invite="showInviteDialog = true"
      @membership-invite="showMembershipInviteDialog = true"
    />

    <!-- アクティブスレッドバッジ -->
    <ChatActiveThreadsBar
      :count="channelActiveThreadCount"
      @open="openActiveThreadsDrawer"
    />

    <!-- メインコンテンツエリア（メッセージ + サイドスレッドパネル） -->
    <div class="flex flex-1 overflow-hidden">
      <!-- メッセージエリア -->
      <div
        class="flex flex-1 flex-col"
        :class="threadRootMessageId ? 'border-r border-surface-200 dark:border-surface-700' : ''"
      >
        <!-- メッセージ一覧 -->
        <ChatMessageList
          ref="messageListRef"
          :messages="messages"
          :loading="loading"
          :has-more="hasMore"
          :next-cursor="nextCursor"
          :can-pin="canPin"
          :can-delete="canDeleteOthers"
          :pending-invite-token="pendingInviteToken"
          @load-more="(cursor: string) => loadMessages(cursor)"
          @reload="refetchMessage"
          @reaction="onReaction"
          @pin="onPin"
          @delete="onDelete"
          @edit="onEdit"
          @bookmark="onBookmark"
          @reply="openThread"
          @invite-join="onInviteJoin"
          @invite-decline="onInviteDecline"
        />

        <!-- タイピングインジケーター -->
        <ChatTypingIndicator :typing-users="typingUsers" />

        <!-- 入力 -->
        <ChatMessageInput
          :channel-id="channel.id"
          :disabled="channel.settings.isArchived || !canSend"
          @sent="onSent"
          @typing="debouncedSendTyping"
        />
      </div>

      <!-- スレッドパネル（デスクトップ: 右スライドイン） -->
      <Transition name="slide-right">
        <div
          v-if="threadRootMessageId"
          class="w-80 shrink-0 bg-surface-50 dark:bg-surface-900"
        >
          <ChatThreadPanel
            :root-message-id="threadRootMessageId"
            :channel-id="channel.id"
            :can-delete="canDeleteOthers"
            :can-send="canSend"
            @close="closeThread"
          />
        </div>
      </Transition>
    </div>
  </div>

  <!-- アクティブスレッドドロワー -->
  <ChatActiveThreadsDrawer
    v-model:visible="showActiveThreadsDrawer"
    :count="channelActiveThreadCount"
    :threads="activeThreads"
    :loading="activeThreadsLoading"
    :has-more="activeThreadsHasMore"
    :next-cursor="activeThreadsNextCursor"
    @select-thread="onActiveThreadSelected"
    @load-more="(cursor: string) => loadActiveThreads(cursor)"
  />

  <ChatInviteToZimmerDialog
    v-model:visible="showInviteDialog"
    :channel-id="channel.id"
    :dm-partner-user-id="channel.dmPartner?.userId"
    :team-id="teamId"
    :organization-id="organizationId"
    @created="(ch) => emit('channelCreated', ch)"
  />

  <ChatMessageEditDialog
    v-model:visible="showEditDialog"
    :initial-body="editingBody"
    :saving="editSaving"
    @save="onEditSave"
  />

  <!-- チーム/組織への承諾型招待モーダル（F04.12）。発行後にメッセージを再取得してカードを反映する -->
  <ChatMembershipInviteDialog
    v-model:visible="showMembershipInviteDialog"
    :channel-id="channel.id"
    @invited="loadMessages()"
  />
</template>

<style scoped>
.reconnect-warning {
  background-color: #fef3c7;
  border-bottom: 1px solid #f59e0b;
  color: #92400e;
  font-size: 0.875rem;
  padding: 8px 16px;
  text-align: center;
}

:global(.dark) .reconnect-warning {
  background-color: #451a03;
  border-bottom-color: #92400e;
  color: #fef3c7;
}

.slide-right-enter-active,
.slide-right-leave-active {
  transition: transform 0.25s ease, opacity 0.25s ease;
}
.slide-right-enter-from,
.slide-right-leave-to {
  transform: translateX(100%);
  opacity: 0;
}
</style>
