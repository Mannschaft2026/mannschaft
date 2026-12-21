<script setup lang="ts">
/**
 * F01.5 管理者フィード投稿一覧コンポーネント。
 *
 * フレンドチームからの投稿一覧を表示し、先のページの取得と転送取消を行う。
 */
import type { FriendFeedPost } from '~/types/friendFeed'
import { isScopeNotFound } from '~/utils/loadError'

const { t } = useI18n()

const props = defineProps<{
  teamId: string
}>()

const emit = defineEmits<{
  forward: [postId: number, sourceTeamName: string]
}>()

const {
  posts, loading, error, failed, generation, canLoadMore, loadingMore, loadMoreError, loadMoreFailed,
  fetchFeed, loadMore, markAsForwarded, markAsRevoked,
} = useFriendFeed(props.teamId)
const { confirmAction } = useConfirmDialog()
const { revokeForward } = useFriendForwardApi()
const { handleApiError } = useErrorHandler()
const notification = useNotification()
const revoking = ref(new Set<number>())
let active = true

onBeforeUnmount(() => { active = false })

onMounted(() => {
  fetchFeed()
})

function revokeId(post?: FriendFeedPost) {
  const id = post?.forwardStatus.forwardId
  return post?.forwardStatus.isForwarded && typeof id === 'number' && Number.isSafeInteger(id) && id > 0
    ? id : null
}

/** API型 → カード型のマッピング */
function toCardPost(p: FriendFeedPost) {
  return {
    id: p.postId,
    sourceTeamName: p.sourceTeam.name,
    content: p.content,
    createdAt: p.receivedAt,
    isForwarded: p.forwardStatus.isForwarded,
    canRevoke: revokeId(p) !== null,
  }
}

function onForward(postId: number) {
  // 転送モーダルに転送元チーム名を渡す（投稿データに含まれている）
  const sourceTeamName = posts.value.find(p => p.postId === postId)?.sourceTeam.name ?? ''
  emit('forward', postId, sourceTeamName)
}

function onRevoke(postId: number) {
  const currentId = () => revokeId(posts.value.find(post => post.postId === postId))
  const forwardId = currentId()
  if (forwardId === null || revoking.value.has(postId)) return
  const teamId = props.teamId
  const version = generation.value
  const sameTeam = () => active && props.teamId === teamId
  let accepted = false

  confirmAction({
    message: t('friend_feed.forward.revoke_confirm'),
    header: t('dialog.confirm_title'),
    onAccept: async () => {
      // 確認ダイアログは画面共通。古い画面や再取得前の確認を承諾しても送信しない。
      if (accepted || !sameTeam() || generation.value !== version || failed.value
        || currentId() !== forwardId || revoking.value.has(postId)) return
      accepted = true
      revoking.value.add(postId)
      try {
        await revokeForward(teamId, forwardId)
        if (sameTeam() && !failed.value) {
          markAsRevoked(postId, forwardId)
          notification.success(t('friend_feed.forward.revoke_success'))
        }
      }
      catch (cause) {
        if (sameTeam()) handleApiError(cause, 'friend-forward')
      }
      finally {
        revoking.value.delete(postId)
      }
    },
  })
}

/** 親コンポーネントから呼び出せるよう公開する */
defineExpose({ markAsForwarded, refresh: () => fetchFeed() })
</script>

<template>
  <div>
    <!-- ローディング中 -->
    <div v-if="loading" class="flex justify-center py-8">
      <i class="pi pi-spin pi-spinner text-2xl text-primary" />
    </div>

    <ScopeNotFound v-else-if="failed && isScopeNotFound(error)" />

    <!-- エラー -->
    <DashboardErrorState
      v-else-if="failed"
      :error="error"
      testid="friend-feed-error"
      @retry="fetchFeed()"
    />

    <!-- 投稿なし -->
    <DashboardEmptyState
      v-else-if="posts.length === 0"
      icon="pi pi-inbox"
      :message="t('friend_feed.list.empty')"
    />

    <!-- 投稿カード一覧 -->
    <div v-else class="flex flex-col gap-4">
      <FriendFeedPostCard
        v-for="post in posts"
        :key="post.postId"
        :post="toCardPost(post)"
        :revoking="revoking.has(post.postId)"
        @forward="onForward"
        @revoke="onRevoke"
      />
      <DashboardErrorState
        v-if="loadMoreFailed"
        :error="loadMoreError"
        testid="friend-feed-load-more-error"
        @retry="loadMore"
      />
      <div v-else-if="canLoadMore" class="flex justify-center">
        <Button
          :label="t('label.loadMore')"
          :loading="loadingMore"
          :disabled="loadingMore"
          outlined
          data-testid="friend-feed-load-more"
          @click="loadMore"
        />
      </div>
    </div>
  </div>
</template>
