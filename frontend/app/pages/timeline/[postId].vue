<script setup lang="ts">
import type { TimelinePostResponse } from '~/types/timeline'
import { isEffortTimelinePost } from '~/utils/effortShare'

definePageMeta({
  middleware: 'auth',
})

const route = useRoute()
const router = useRouter()
const postId = Number(route.params.postId)

const {
  getPost,
  createReply,
  getReplies,
  addBookmark,
  removeBookmark,
  pinPost,
  deletePost,
} = useTimelineApi()
const api = useApi()
const { t } = useI18n()
const confirm = useConfirm()
const { showSuccess, showError } = useNotification()

const post = ref<(TimelinePostResponse & { recentReplies: TimelinePostResponse[] }) | null>(null)
const replies = ref<TimelinePostResponse[]>([])
const replyContent = ref('')
const submittingReply = ref(false)
const loadingMore = ref(false)
const replyCursor = ref<number | null>(null)
const hasMoreReplies = ref(false)
// 取得状態: loading / error(不在・権限なしを区別しない) / loaded(post が非 null)
const loadingPost = ref(true)
const loadFailed = ref(false)

// 詳細 API の投稿元は slug を持たない。権限は slug で取得するため、所属一覧から引く。
const teamSlug = ref('')
const orgSlug = ref('')
const teamCapabilities = useTimelineScopeCapabilities('team', teamSlug)
const orgCapabilities = useTimelineScopeCapabilities('organization', orgSlug)
/** 所属一覧を取得できたか（取得失敗を「直接の所属が無い」と扱わない）。 */
const membershipResolved = ref(false)

const scopeType = computed(() => post.value?.scope?.scopeType)
const isScopedPost = computed(() => scopeType.value === 'TEAM' || scopeType.value === 'ORGANIZATION')
const scopeSlug = computed(() => (scopeType.value === 'TEAM' ? teamSlug.value : orgSlug.value))
const capabilities = computed(() => (scopeType.value === 'TEAM' ? teamCapabilities : orgCapabilities))

/** 返信・リアクションの入口。直接の所属が無い組織の投稿は、配下配信で届いた者なので出す。 */
const canInteract = computed(() => {
  if (!isScopedPost.value) return true
  if (scopeSlug.value) return capabilities.value.canInteract.value
  return scopeType.value === 'ORGANIZATION' && membershipResolved.value
})
const canModerate = computed(() => isScopedPost.value && !!scopeSlug.value && capabilities.value.canModerate.value)

/** 投稿元の slug を解決する。直接の所属が無ければ空文字。 */
async function resolveScopeSlug(type: string | undefined, scopeId: string | undefined): Promise<void> {
  if (type !== 'TEAM' && type !== 'ORGANIZATION') return
  const path = type === 'TEAM' ? 'teams' : 'organizations'
  try {
    const res = await api<{ data: { id: number, slug: string }[] }>(`/api/v1/me/${path}?includeArchived=true`)
    const slug = res.data.find(item => item.id === Number(scopeId))?.slug ?? ''
    if (type === 'TEAM') teamSlug.value = slug
    else orgSlug.value = slug
    membershipResolved.value = true
  } catch {
    membershipResolved.value = false
    showError(t('timeline.permissionLoadFailed'))
  }
}

async function recheckPermissions() {
  if (isScopedPost.value) await capabilities.value.reload()
}

async function loadPost() {
  loadingPost.value = true
  loadFailed.value = false
  try {
    const res = await getPost(postId)
    await resolveScopeSlug(res.data.scope?.scopeType, res.data.scope?.scopeId)
    const slug = res.data.scope?.scopeType === 'TEAM' ? teamSlug.value : orgSlug.value
    post.value = {
      ...res.data,
      // 本人の編集入口（TimelinePostEdit）も投稿元の slug で権限を取得する。
      ...(slug && res.data.scope ? { scope: { ...res.data.scope, slug } } : {}),
      mitayo: res.data.stats.mitayo,
      mitayoCount: res.data.stats.mitayoCount,
    }
    const recent = res.data.recentReplies || []
    replies.value = recent
    // recentReplies は会話の古い順・先頭最大 N 件のプレビュー。返信総数がプレビュー件数を超えるなら続きがある。
    // 返信一覧APIのカーソルは「その ID より後（新しい）」を返すため、末尾（=最新 ID）を起点にする。
    const total = res.data.stats?.replyCount ?? recent.length
    hasMoreReplies.value = total > recent.length
    replyCursor.value = recent.length > 0 ? recent[recent.length - 1]!.id : null
  } catch {
    // 不在(404)と権限なしを区別せず同じ表示にする（存在を漏らさない）
    post.value = null
    loadFailed.value = true
    showError(t('timeline.detail.loadFailed'))
  } finally {
    loadingPost.value = false
  }
}

async function loadMoreReplies() {
  if (!replyCursor.value || loadingMore.value) return
  loadingMore.value = true
  try {
    const res = await getReplies(postId, replyCursor.value)
    replies.value.push(...res.data.posts)
    replyCursor.value = res.meta.nextCursor
    hasMoreReplies.value = res.meta.hasNext
  } catch {
    showError(t('timeline.detail.repliesLoadFailed'))
  } finally {
    loadingMore.value = false
  }
}

async function onReply() {
  if (!replyContent.value.trim() || submittingReply.value) return
  submittingReply.value = true
  try {
    const res = await createReply(postId, replyContent.value.trim())
    replies.value.unshift(res.data)
    if (post.value?.stats) post.value.stats.replyCount++
    replyContent.value = ''
    showSuccess(t('timeline.detail.replySuccess'))
  } catch {
    showError(t('timeline.detail.replyFailed'))
    void recheckPermissions()
  } finally {
    submittingReply.value = false
  }
}

function onMitayoToggled(targetId: number, mitayo: boolean, mitayoCount: number) {
  const target = targetId === postId ? post.value : replies.value.find((r) => r.id === targetId)
  if (!target) return
  target.mitayo = mitayo
  target.mitayoCount = mitayoCount
  if (target.stats) target.stats.reactionCount = mitayoCount
}

async function onBookmark(targetId: number) {
  const target = targetId === postId ? post.value : replies.value.find((r) => r.id === targetId)
  if (!target) return
  try {
    if (target.isBookmarked) {
      await removeBookmark(targetId)
      target.isBookmarked = false
    } else {
      await addBookmark(targetId)
      target.isBookmarked = true
    }
  } catch {
    showError(t('timeline.detail.bookmarkFailed'))
  }
}

async function onPin(targetId: number) {
  const target = targetId === postId ? post.value : replies.value.find((r) => r.id === targetId)
  if (!target) return
  const nextPinned = !target.content?.isPinned
  try {
    const res = await pinPost(targetId, nextPinned)
    const isPinned = res.data.content?.isPinned ?? nextPinned
    if (target.content) target.content.isPinned = isPinned
    showSuccess(t(isPinned ? 'timelineDashboard.pinned' : 'timelineDashboard.unpinned'))
  } catch {
    showError(t('timelineDashboard.pinError'))
    void recheckPermissions()
  }
}

/** 削除は取り消せないので、確認を通してから送る（投稿本体・返信の両方）。 */
function onDelete(targetId: number) {
  confirm.require({
    header: t('timelineDashboard.deleteConfirmHeader'),
    message: t('timelineDashboard.deleteConfirmMessage'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    acceptLabel: t('timelineDashboard.delete'),
    rejectLabel: t('timelineDashboard.cancel'),
    accept: () => doDelete(targetId),
  })
}

async function doDelete(targetId: number) {
  try {
    await deletePost(targetId)
    showSuccess(t('timelineDashboard.deleted'))
    if (targetId === postId) {
      goBack()
      return
    }
    replies.value = replies.value.filter(reply => reply.id !== targetId)
    if (post.value?.stats) post.value.stats.replyCount--
  } catch {
    showError(t('timelineDashboard.deleteError'))
    void recheckPermissions()
  }
}

function goBack() {
  // vue-router が積む history.state.back はアプリ内の直前ルート（URL 直開きなら null）。
  // history.length 判定はアプリ外ページが履歴にあると誤るため使わない。
  if (window.history.state?.back) {
    router.back()
  } else {
    router.push('/timeline')
  }
}

onMounted(() => loadPost())
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <!-- 戻るボタン -->
    <Button icon="pi pi-arrow-left" :label="t('timeline.detail.back')" text size="small" class="mb-4" @click="goBack" />

    <div v-if="post">
      <!-- メイン投稿 -->
      <TimelinePostCard
        :post="post"
        :replies-accordion="false"
        :can-react="canInteract"
        :can-pin="canModerate"
        :can-delete-others="canModerate"
        @mitayo-toggled="onMitayoToggled"
        @bookmark="onBookmark"
        @pin="onPin"
        @delete="onDelete"
        @action-failed="recheckPermissions"
        @edited="loadPost"
        @click-post="() => {}"
      />

      <!-- リプライフォーム（努力由来の投稿には出さない。返信は EFFORT_003 で必ず拒否される。親設計 §2） -->
      <div v-if="!isEffortTimelinePost(post) && canInteract" class="mt-4 rounded-xl border border-surface-300 bg-surface-0 p-4" data-testid="timeline-reply-form">
        <Textarea
          v-model="replyContent"
          :placeholder="t('timeline.detail.replyPlaceholder')"
          auto-resize
          rows="2"
          class="mb-2 w-full"
        />
        <div class="flex justify-end">
          <Button
            :label="t('timeline.detail.replySubmit')"
            size="small"
            :loading="submittingReply"
            :disabled="!replyContent.trim()"
            @click="onReply"
          />
        </div>
      </div>

      <!-- リプライ一覧 -->
      <div class="mt-4 flex flex-col gap-3">
        <p v-if="replies.length > 0" class="text-sm font-medium text-surface-500">
          {{ t('timeline.detail.replyCount', { count: post.stats?.replyCount ?? 0 }) }}
        </p>
        <TimelinePostCard
          v-for="reply in replies"
          :key="reply.id"
          :post="reply"
          :replies-accordion="false"
          :can-react="canInteract"
          :can-delete-others="canModerate"
          @mitayo-toggled="onMitayoToggled"
          @bookmark="onBookmark"
          @delete="onDelete"
          @action-failed="recheckPermissions"
          @click-post="(id) => router.push(`/timeline/${id}`)"
        />
        <Button
          v-if="hasMoreReplies"
          :label="t('timeline.detail.loadMoreReplies')"
          text
          :loading="loadingMore"
          @click="loadMoreReplies"
        />
      </div>
    </div>

    <!-- 取得失敗（不在・権限なし共通） -->
    <div
      v-else-if="loadFailed"
      data-testid="timeline-post-not-found"
      class="rounded border border-dashed border-surface-300 p-8 text-center text-surface-500 dark:border-surface-600"
    >
      {{ t('timeline.detail.notFound') }}
    </div>

    <!-- ローディング -->
    <PageLoading v-else-if="loadingPost" size="40px" />
  </div>
</template>
