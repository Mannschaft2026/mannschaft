<script setup lang="ts">
/**
 * F01.5 逆転送履歴ページ。
 *
 * 自チーム投稿が他フレンドチームへ転送された履歴を閲覧する（透明性確保用）。
 * 非公開フレンドの名前は「匿名チーム」に匿名化される。
 *
 * 権限: ADMIN or MANAGE_FRIEND_TEAMS 保持 DEPUTY_ADMIN
 */
definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { isAdmin, can, loadPermissions } = useRoleAccess('team', teamSlug)

const loading = ref(true)
const permissionDenied = ref(false)

/** 権限チェック */
onGateOk(async () => {
  try {
    await loadPermissions()
    if (!isAdmin.value && !can('MANAGE_FRIEND_TEAMS')) {
      permissionDenied.value = true
    }
  }
  finally {
    loading.value = false
  }
})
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
          <p class="text-surface-500">{{ t('forward_exports.permission_denied') }}</p>
          <BackButton class="mt-4" />
        </div>

        <!-- メインコンテンツ -->
        <div v-else>
          <div class="mb-4 flex items-center gap-3">
            <PageHeader :title="t('forward_exports.title')">
              <template #subtitle>
                <span class="text-sm text-surface-400">{{ t('forward_exports.subtitle') }}</span>
              </template>
            </PageHeader>
          </div>

          <div class="mx-auto max-w-3xl">
            <SectionCard>
              <FriendForwardExportList :team-id="teamSlug" />
            </SectionCard>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>
