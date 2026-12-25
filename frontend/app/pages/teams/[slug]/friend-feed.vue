<script setup lang="ts">
/**
 * F01.5 管理者フィードページ。
 *
 * フレンドチームから配信された投稿を管理者が確認し、
 * 自チーム内タイムラインへ転送する操作を行う。
 *
 * 権限: ADMIN or MANAGE_FRIEND_TEAMS 保持 DEPUTY_ADMIN
 */
definePageMeta({ layout: 'team', middleware: 'auth', key: route => route.path })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { isAdmin, can, loadPermissions } = useRoleAccess('team', teamSlug)

const loading = ref(true)
const permissionDenied = ref(false)

/** 転送モーダル制御 */
const forwardModalVisible = ref(false)
const forwardPostId = ref<number | null>(null)
const forwardSourceTeamName = ref('')

/** FriendFeedPostList への ref（markAsForwarded 呼び出し用） */
const feedListRef = ref<{
  markAsForwarded: (postId: number, forwardId: number) => void
  refresh: () => Promise<void>
} | null>(null)

/** 権限チェック */
onGateOk(async () => {
  try {
    await loadPermissions()
    // ADMIN or MANAGE_FRIEND_TEAMS 保持者のみアクセス可
    if (!isAdmin.value && !can('MANAGE_FRIEND_TEAMS')) {
      permissionDenied.value = true
    }
  }
  finally {
    loading.value = false
  }
})

/** 転送ボタン押下 → モーダル表示 */
function onForward(postId: number, sourceTeamName: string) {
  forwardPostId.value = postId
  forwardSourceTeamName.value = sourceTeamName
  forwardModalVisible.value = true
}

/** 転送成功時 — 該当カードを転送済みに更新する */
function onForwardSuccess(forwardId: number) {
  if (forwardPostId.value !== null) {
    feedListRef.value?.markAsForwarded(forwardPostId.value, forwardId)
  }
  forwardModalVisible.value = false
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <!--
          pageTransition(out-in) は単一要素ルートを要求する。ルート直下のコメント＋
          コンポーネント先頭の v-if はフラグメント根（非要素）となりアニメ不能 →
          SPAバックで次ページが空白になる（#1863/#1866 と同型）。単一 <div> で包んで根治。
        -->
        <PageLoading v-if="loading" />

        <!-- 権限不足 -->
        <div v-else-if="permissionDenied" class="flex flex-col items-center justify-center py-16">
          <i class="pi pi-lock mb-4 text-4xl text-surface-400" />
          <p class="text-surface-500">{{ t('friend_feed.permission_denied') }}</p>
          <BackButton class="mt-4" />
        </div>

        <!-- メインコンテンツ -->
        <div v-else>
          <div class="mb-4 flex items-center gap-3">
            <PageHeader :title="t('friend_feed.title')">
              <template #subtitle>
                <span class="text-sm text-surface-400">{{ t('friend_feed.subtitle') }}</span>
              </template>
            </PageHeader>
          </div>

          <div class="mx-auto max-w-2xl">
            <!-- 投稿一覧 -->
            <FriendFeedPostList
              ref="feedListRef"
              :team-id="teamSlug"
              @forward="onForward"
            />
          </div>

          <!-- 転送モーダル -->
          <FriendForwardModal
            v-model="forwardModalVisible"
            :team-id="teamSlug"
            :post-id="forwardPostId"
            :source-team-name="forwardSourceTeamName"
            @success="onForwardSuccess"
            @already-forwarded="feedListRef?.refresh()"
          />
        </div>
      </div>
    </template>
  </div>
</template>
