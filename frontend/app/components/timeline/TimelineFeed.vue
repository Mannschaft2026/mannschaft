<script setup lang="ts">
import type {
  TimelinePostResponse,
  TimelineScopeType,
  TimelineMute,
  TimelineMutedType,
} from '~/types/timeline'
import { getLoadErrorHttpStatus } from '~/utils/loadError'

const props = withDefaults(defineProps<{
  /**
   * スコープ種別。myFeed=true（個人集約タイムライン）の場合は不要。
   * 単一スコープ表示時は必須（TEAM/ORGANIZATION/PUBLIC/VILLAGE）。
   */
  scopeType?: TimelineScopeType
  /** TEAM/ORGANIZATION は数値ID、VILLAGE は UUID 文字列 */
  scopeId?: string | number
  /**
   * 個人ダッシュボード集約タイムライン（所属 TEAM/ORGANIZATION/VILLAGE 横断）モード。
   * true の場合 GET /api/v1/timeline/my を使い、scopeType/scopeId は不要・pinned は常に空。
   */
  myFeed?: boolean
  canPin?: boolean
  canDeleteOthers?: boolean
  /** 返信の入力欄を出すか（TEAM・ORG の画面が役割で決める。既定 true） */
  canReply?: boolean
  /** リアクションのボタンを出すか（同上） */
  canReact?: boolean
  /**
   * ダッシュボードのウィジェット内など、狭い枠で先頭 N 件だけ表示したい場合の上限。
   * 指定時は追加ロードを無効化し、一覧ページ側へ委譲する。
   */
  limit?: number
}>(), {
  scopeType: undefined,
  scopeId: undefined,
  limit: undefined,
  canReply: true,
  canReact: true,
})

const emit = defineEmits<{
  'read-access': [allowed: boolean, scopeType: TimelineScopeType | undefined, scopeId: string | number | undefined]
  /** 手動更新や操作の失敗。画面は権限を取り直し、外された権限の入口を消す。 */
  'permission-recheck': []
}>()

// 投稿カード本体クリックは各カード内の返信アコーディオン開閉に統一済み。
// 旧 clickPost（詳細遷移）の中継はどのページからも購読されなくなったため撤去した。

const { getFeed, getMyTimeline, addBookmark, removeBookmark, pinPost, deletePost, repost } =
  useTimelineApi()
const { showSuccess, showError } = useNotification()
const { showUndoToast } = useUndoToast()
const { t } = useI18n()
const confirm = useConfirm()

// --- ミュート（個人集約フィードのみ・CMP-058） ---
const {
  mutes,
  muteCount,
  loading: mutesLoading,
  loadMutes,
  mute: addMuteEntry,
  unmute,
} = useTimelineMutes()
const mutedListVisible = ref(false)
/**
 * ミュートした対象の表示名の控え。BE の `MuteResponse` は名前を返さないため、
 * ミュート実行時に投稿カードから受け取った名前をここに残して一覧に出す。
 */
const mutedNames = ref<Record<string, string>>({})

function mutedNameKey(mutedType: TimelineMutedType, mutedId: number): string {
  return `${mutedType}-${mutedId}`
}

function resolveMutedName(m: TimelineMute): string | null {
  return mutedNames.value[mutedNameKey(m.mutedType, m.mutedId)] ?? null
}

/** ミュート0件のときはチップ自体を出さない（段階開示）。 */
const showMutedChip = computed(() => !!props.myFeed && muteCount.value > 0)

const pinnedPosts = ref<TimelinePostResponse[]>([])
const posts = ref<TimelinePostResponse[]>([])

/** limit 指定時は先頭 N 件だけ描画（ダッシュボード等の狭い枠向け）。未指定なら全件。 */
const displayPosts = computed(() =>
  props.limit != null ? posts.value.slice(0, props.limit) : posts.value,
)
const nextCursor = ref<number | null>(null)
const hasNext = ref(false)
const loading = ref(false)
const initialLoaded = ref(false)
const loadMoreTarget = ref<HTMLElement | null>(null)
const loadMoreFailed = ref(false)
const intersectionObserverAvailable = ref(true)
let loadMoreObserver: IntersectionObserver | null = null
const accessError = shallowRef<unknown>()
// 後続の拒否を古い成功が取り消さないよう、全取得経路で共通の世代を使う。
let feedRequestSeq = 0

// --- リポスト確認 ---
const repostTargetId = ref<number | null>(null)
const repostSubmitting = ref(false)

/**
 * BE は走査上限（1000 行）に達すると「空ページ＋hasNext=true＋継続位置トークン（負の数）」を返す
 * （F06.4.1 API §6）。見える投稿が 0 件のページが続く間は利用者の操作なしで続きを読むが、
 * 無限ループを避けるため連続 MAX_EMPTY_PAGE_RUN ページで止め、「もっと読む」ボタンに委ねる。
 * cursor は不透明値として次の要求へそのまま渡すだけで、数値としての大小・符号は解釈しない。
 */
const MAX_EMPTY_PAGE_RUN = 5
/** 空ページが上限まで続いて自動継続を止めた状態（ボタンで続きを読む）。 */
const emptyRunStalled = ref(false)

async function loadFeed(cursor?: number, emptyRun = 0) {
  const requestSeq = ++feedRequestSeq
  const scopeType = props.scopeType
  const scopeId = props.scopeId
  const myFeed = props.myFeed
  const isCurrentRequest = () => requestSeq === feedRequestSeq
    && scopeType === props.scopeType && scopeId === props.scopeId && myFeed === props.myFeed
  loading.value = true
  loadMoreFailed.value = false
  emptyRunStalled.value = false
  let continueFrom: number | null = null
  try {
    // myFeed モード: 所属 TEAM/ORGANIZATION/VILLAGE 横断の個人集約タイムライン（pinned は常に空）。
    // 単一スコープモード: 従来通り scopeType/scopeId でフィード取得。
    const res = props.myFeed
      ? await getMyTimeline(cursor, props.limit)
      : await getFeed({
          scopeType: props.scopeType ?? 'PUBLIC',
          scopeId: props.scopeId,
          cursor,
          ...(props.limit != null ? { limit: props.limit } : {}),
        })
    if (!isCurrentRequest()) return
    accessError.value = undefined
    if (!cursor) {
      pinnedPosts.value = res.data.pinned
      posts.value = res.data.posts
    } else {
      posts.value.push(...res.data.posts)
    }
    nextCursor.value = res.meta.nextCursor
    hasNext.value = res.meta.hasNext
    initialLoaded.value = true
    emit('read-access', true, scopeType, scopeId)
    if (res.data.posts.length === 0 && res.meta.hasNext && res.meta.nextCursor != null) {
      if (emptyRun + 1 < MAX_EMPTY_PAGE_RUN) continueFrom = res.meta.nextCursor
      else emptyRunStalled.value = true
    }
  } catch (error) {
    if (!isCurrentRequest()) return
    const status = getLoadErrorHttpStatus(error)
    if (status === 403 || status === 404) {
      accessError.value = error
      pinnedPosts.value = []
      posts.value = []
      nextCursor.value = null
      hasNext.value = false
      initialLoaded.value = false
      emit('read-access', false, scopeType, scopeId)
      return
    }
    showError(t('timelineDashboard.loadError'))
    if (cursor != null) loadMoreFailed.value = true
  } finally {
    if (isCurrentRequest()) loading.value = false
  }
  if (continueFrom !== null && requestSeq === feedRequestSeq) await loadFeed(continueFrom, emptyRun + 1)
}

function loadMore() {
  if (props.limit == null && hasNext.value && nextCursor.value != null && !loading.value) {
    void loadFeed(nextCursor.value)
  }
}

/** 空ページで自動継続を止めたときの「もっと読む」。上限は利用者の操作ごとに数え直す。 */
function loadMoreAfterStall() {
  if (nextCursor.value != null && !loading.value) void loadFeed(nextCursor.value)
}

watch(loadMoreTarget, (target) => {
  loadMoreObserver?.disconnect()
  loadMoreObserver = null
  if (!target || typeof IntersectionObserver === 'undefined') return
  loadMoreObserver = new IntersectionObserver(
    (entries) => {
      if (!loadMoreFailed.value && !emptyRunStalled.value && entries.some((entry) => entry.isIntersecting)) loadMore()
    },
    { rootMargin: '200px' },
  )
  loadMoreObserver.observe(target)
})

/** 返信アコーディオンで返信が追加されたら返信数を +1（対象 post の shared ref を更新）。 */
function onReplyAdded(postId: number) {
  const post = [...pinnedPosts.value, ...posts.value].find((p) => p.id === postId)
  if (post?.stats) post.stats.replyCount += 1
}

function onMitayoToggled(postId: number, mitayo: boolean, mitayoCount: number) {
  const post = [...pinnedPosts.value, ...posts.value].find((p) => p.id === postId)
  if (!post) return
  post.mitayo = mitayo
  post.mitayoCount = mitayoCount
  if (post.stats) post.stats.reactionCount = mitayoCount
}

async function onBookmark(postId: number) {
  const post = [...pinnedPosts.value, ...posts.value].find((p) => p.id === postId)
  if (!post) return
  try {
    if (post.isBookmarked) {
      await removeBookmark(postId)
      post.isBookmarked = false
    } else {
      await addBookmark(postId)
      post.isBookmarked = true
    }
  } catch {
    showError(t('timelineDashboard.bookmarkError'))
  }
}

async function onPin(postId: number) {
  const post = [...pinnedPosts.value, ...posts.value].find((p) => p.id === postId)
  if (!post) return
  const nextPinned = !post.content?.isPinned
  try {
    const res = await pinPost(postId, nextPinned)
    const isPinned = res.data.content?.isPinned ?? nextPinned
    for (const p of [...pinnedPosts.value, ...posts.value]) {
      if (p.id === postId && p.content) p.content.isPinned = isPinned
    }
    showSuccess(t(isPinned ? 'timelineDashboard.pinned' : 'timelineDashboard.unpinned'))
    // ピン留め欄と通常欄の並びは BE のフィードが決めるので取り直す。
    refresh()
  } catch {
    showError(t('timelineDashboard.pinError'))
    emit('permission-recheck')
  }
}

/** 削除は取り消せないので、確認を通してから送る（本人の削除・管理者による他人の投稿の削除の両方）。 */
function onDelete(postId: number) {
  confirm.require({
    header: t('timelineDashboard.deleteConfirmHeader'),
    message: t('timelineDashboard.deleteConfirmMessage'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    acceptLabel: t('timelineDashboard.delete'),
    rejectLabel: t('timelineDashboard.cancel'),
    accept: () => doDelete(postId),
  })
}

async function doDelete(postId: number) {
  try {
    await deletePost(postId)
    posts.value = posts.value.filter((p) => p.id !== postId)
    pinnedPosts.value = pinnedPosts.value.filter((p) => p.id !== postId)
    showSuccess(t('timelineDashboard.deleted'))
  } catch {
    showError(t('timelineDashboard.deleteError'))
    emit('permission-recheck')
  }
}

// --- リポスト ---
function onRepost(postId: number) {
  repostTargetId.value = postId
}

function cancelRepost() {
  repostTargetId.value = null
}

async function confirmRepost() {
  if (!repostTargetId.value) return
  repostSubmitting.value = true
  try {
    await repost(repostTargetId.value)
    showSuccess(t('timelineDashboard.reposted'))
    repostTargetId.value = null
    refresh()
  } catch {
    showError(t('timelineDashboard.repostError'))
  } finally {
    repostSubmitting.value = false
  }
}

// --- ミュート操作 ---

/** 指定スコープの投稿を一覧から即時除去する（楽観更新）。 */
function removePostsOfScope(mutedType: TimelineMutedType, mutedId: number) {
  const matches = (p: TimelinePostResponse) =>
    p.scope?.scopeType === mutedType && Number(p.scope.scopeId) === mutedId
  posts.value = posts.value.filter((p) => !matches(p))
  pinnedPosts.value = pinnedPosts.value.filter((p) => !matches(p))
}

/**
 * 投稿カードの「非表示にする」。確認ダイアログは出さず即実行し（摩擦ゼロ）、
 * 「元に戻す」付きトーストで誤タップから復旧できるようにする（ADHD 配慮）。
 * API が失敗した場合は楽観更新を巻き戻し、エラーは useTimelineMutes 側で必ずユーザーに見せる。
 */
async function onMute(payload: {
  postId: number
  mutedType: TimelineMutedType
  mutedId: number
  name: string
}) {
  const { mutedType, mutedId, name } = payload
  const removed = [...pinnedPosts.value, ...posts.value].filter(
    (p) => p.scope?.scopeType === mutedType && Number(p.scope.scopeId) === mutedId,
  )
  removePostsOfScope(mutedType, mutedId)
  if (name) mutedNames.value[mutedNameKey(mutedType, mutedId)] = name

  const ok = await addMuteEntry(mutedType, mutedId)
  if (!ok) {
    // 失敗（200件上限 TIMELINE_017 等）。エラーは表示済みなので、消した投稿を戻して状態を偽らない。
    if (removed.length > 0) refresh()
    return
  }

  showUndoToast({
    severity: 'success',
    summary: t('timeline.mute.muted', { name: name || t(`timeline.mute.targetType.${mutedType}`) }),
    undoLabel: t('timeline.mute.undo'),
    onUndo: async () => {
      const undone = await unmute(mutedType, mutedId)
      if (undone) refresh()
    },
  })
}

/** ミュート一覧ダイアログからの解除。解除後はフィードを取り直して投稿を復帰させる。 */
async function onUnmute(m: TimelineMute) {
  const ok = await unmute(m.mutedType, m.mutedId)
  if (!ok) return
  const removedKey = mutedNameKey(m.mutedType, m.mutedId)
  mutedNames.value = Object.fromEntries(
    Object.entries(mutedNames.value).filter(([key]) => key !== removedKey),
  )
  showSuccess(t('timeline.mute.unmuted'))
  refresh()
}

function openMutedList() {
  mutedListVisible.value = true
}

/** 手動更新だけを抑止し、投稿後など既存の内部更新要求は維持する。 */
function refreshManually() {
  if (loading.value) return
  emit('permission-recheck')
  refresh()
}

function refresh() {
  loadFeed()
}

onMounted(() => {
  intersectionObserverAvailable.value = typeof IntersectionObserver !== 'undefined'
  loadFeed()
  // 個人集約フィードのみミュート一覧を取得する（チップ表示・件数の根拠）。
  if (props.myFeed) void loadMutes()
})

onBeforeUnmount(() => {
  feedRequestSeq++
  loadMoreObserver?.disconnect()
})

defineExpose({ refresh })
</script>

<template>
  <DashboardErrorState v-if="accessError" :error="accessError" testid="timeline-access-error" />
  <div v-else class="flex flex-col gap-3" data-testid="timeline-feed" :data-loaded="initialLoaded">
    <!-- フィードだけを更新。非表示中チップは個人集約フィードのミュートがあるときだけ表示。 -->
    <div class="flex flex-wrap items-center justify-end gap-2">
      <Button
        type="button"
        :label="t('timeline.refresh')"
        icon="pi pi-refresh"
        severity="secondary"
        text
        class="min-h-11 min-w-11"
        :loading="loading"
        :disabled="loading"
        data-testid="timeline-refresh"
        @click="refreshManually"
      />
      <button
        v-if="showMutedChip"
        type="button"
        class="inline-flex min-h-11 items-center gap-1 rounded-full bg-surface-100 px-3 text-xs font-medium text-surface-600 hover:bg-surface-200 dark:bg-surface-700 dark:text-surface-200"
        data-testid="timeline-muted-chip"
        @click="openMutedList"
      >
        <i class="pi pi-eye-slash text-[10px]" />
        <span>{{ t('timeline.mute.chip', { count: muteCount }) }}</span>
      </button>
    </div>

    <!-- ピン留め投稿 -->
    <TimelinePostCard
      v-for="post in pinnedPosts"
      :key="`pin-${post.id}`"
      :post="post"
      :can-pin="canPin"
      :can-delete-others="canDeleteOthers"
      :can-reply="canReply"
      :can-react="canReact"
      :can-mute="myFeed"
      @action-failed="emit('permission-recheck')"
      @mitayo-toggled="onMitayoToggled"
      @reply-added="onReplyAdded"
      @bookmark="onBookmark"
      @pin="onPin"
      @delete="onDelete"
      @edited="loadFeed()"
      @repost="onRepost"
      @mute="onMute"
    />

    <!-- 通常投稿 -->
    <TimelinePostCard
      v-for="post in displayPosts"
      :key="post.id"
      :post="post"
      :can-pin="canPin"
      :can-delete-others="canDeleteOthers"
      :can-reply="canReply"
      :can-react="canReact"
      :can-mute="myFeed"
      @action-failed="emit('permission-recheck')"
      @mitayo-toggled="onMitayoToggled"
      @reply-added="onReplyAdded"
      @bookmark="onBookmark"
      @pin="onPin"
      @delete="onDelete"
      @edited="loadFeed()"
      @repost="onRepost"
      @mute="onMute"
    />

    <!-- 空状態 -->
    <div
      v-if="initialLoaded && !hasNext && posts.length === 0 && pinnedPosts.length === 0"
      class="py-12 text-center"
    >
      <i class="pi pi-comments mb-3 text-4xl text-surface-300" />
      <p class="text-surface-400 dark:text-surface-300">{{ t('timelineDashboard.empty') }}</p>
    </div>

    <!-- 表示上限のない一覧だけ、末尾が近づいたら次ページを取得する -->
    <div
      v-if="hasNext && limit == null"
      ref="loadMoreTarget"
      class="flex justify-center py-4"
      data-testid="timeline-load-more-target"
    >
      <Button
        v-if="loadMoreFailed || emptyRunStalled || !intersectionObserverAvailable"
        :label="t('timelineDashboard.loadMore')"
        text
        :loading="loading"
        data-testid="timeline-load-more-button"
        @click="loadMoreAfterStall"
      />
      <LoadingBounce v-else-if="loading" />
    </div>

    <!--
      表示上限つき（ダッシュボード等）は追加ロードを持たないため、空ページの自動継続が上限で止まったり
      続きの取得が失敗したりすると、hasNext のまま空状態も出ず空白になる。中断を示し、再試行と一覧への導線を出す。
    -->
    <div
      v-if="limit != null && hasNext && !loading && (loadMoreFailed || emptyRunStalled) && displayPosts.length === 0 && pinnedPosts.length === 0"
      class="flex flex-col items-center gap-2 py-6 text-center"
      role="alert"
      data-testid="timeline-limited-interrupted"
    >
      <p class="text-sm text-surface-500 dark:text-surface-300">{{ t('timeline.feedInterrupted') }}</p>
      <div class="flex flex-wrap justify-center gap-2">
        <Button
          :label="t('timeline.feedRetry')"
          icon="pi pi-refresh"
          outlined
          class="min-h-11"
          data-testid="timeline-limited-retry"
          @click="loadMoreAfterStall"
        />
        <NuxtLink
          v-if="myFeed"
          to="/timeline"
          class="inline-flex min-h-11 items-center text-sm text-primary underline"
          data-testid="timeline-limited-open-all"
        >
          {{ t('timeline.feedOpenAll') }}
        </NuxtLink>
      </div>
    </div>

    <!-- ローディング -->
    <div v-if="loading && !initialLoaded" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
  </div>

  <!-- 非表示中（ミュート）一覧ダイアログ -->
  <TimelineMutedListDialog
    v-if="myFeed"
    v-model:visible="mutedListVisible"
    :mutes="mutes"
    :loading="mutesLoading"
    :name-resolver="resolveMutedName"
    @unmute="onUnmute"
  />

  <!-- リポスト確認ダイアログ -->
  <Dialog
    :visible="repostTargetId !== null"
    modal
    :header="t('timelineDashboard.repost')"
    :style="{ width: '360px' }"
    @update:visible="
      (v) => {
        if (!v) cancelRepost()
      }
    "
  >
    <p class="text-sm text-surface-600 dark:text-surface-300">{{ t('timelineDashboard.repostConfirm') }}</p>
    <template #footer>
      <Button :label="t('timelineDashboard.cancel')" severity="secondary" text @click="cancelRepost" />
      <Button
        :label="t('timelineDashboard.repostAction')"
        severity="success"
        :loading="repostSubmitting"
        @click="confirmRepost"
      />
    </template>
  </Dialog>
</template>
