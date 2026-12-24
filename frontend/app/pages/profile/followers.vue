<script setup lang="ts">
import { followListTarget } from '~/utils/followListTarget'
definePageMeta({ middleware: 'auth' })

const { loadMyFollowers, loadMoreMyFollowers, followers, followersCursor, followersLoading } =
  useFollowList()
const socialApi = useSocialProfileApi()
const { handleError } = useErrorHandler()

const totalCount = ref(0)
const loadError = shallowRef<unknown>(null)

async function loadData() {
  loadError.value = null
  try {
    await loadMyFollowers(20)
  } catch (e) {
    loadError.value = e
    handleError(e)
    return
  }
  try {
    // フォロワー件数はプロフィールから取得
    const profile = await socialApi.getMyProfile()
    totalCount.value = profile?.followerCount ?? 0
  } catch (e) {
    handleError(e)
  }
}

onMounted(loadData)
</script>

<template>
  <div class="mx-auto max-w-2xl px-4 py-6">
    <PageHeader :title="`${$t('label.followers')} ${totalCount}`" back-to="/settings/social-profiles" />

    <PageLoading v-if="followersLoading && followers.length === 0" />

    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="loadData" />

    <template v-else>
      <div v-if="followers.length > 0" class="space-y-3">
        <div
          v-for="record in followers"
          :key="record.id"
          class="flex items-center gap-3 rounded-xl border border-surface-200 bg-surface-0 px-4 py-3 dark:border-surface-700 dark:bg-surface-900"
        >
          <div class="flex-shrink-0">
            <img
              v-if="record.avatarUrl"
              :src="record.avatarUrl"
              alt=""
              class="h-10 w-10 rounded-full object-cover"
            >
            <div
              v-else
              class="flex h-10 w-10 items-center justify-center rounded-full bg-primary/10 text-primary"
            >
              <i class="pi pi-user" />
            </div>
          </div>
          <div class="min-w-0 flex-1">
            <GuardedLink v-if="followListTarget(record, false)" :to="followListTarget(record, false)!" class="inline-flex min-h-11 items-center truncate font-medium">
              {{ record.displayName }}
            </GuardedLink>
            <p v-else class="truncate font-medium">{{ record.displayName ?? $t('label.followTargetUnavailable') }}</p>
            <p v-if="record.handle" class="truncate text-sm text-surface-500">@{{ record.handle }}</p>
          </div>
        </div>
      </div>

      <DashboardEmptyState
        v-else
        icon="pi pi-users"
        :message="$t('label.noFollowers')"
      />

      <div v-if="followersCursor" class="mt-6 flex justify-center">
        <Button
          :label="$t('label.loadMore')"
          :loading="followersLoading"
          severity="secondary"
          @click="loadMoreMyFollowers(20)"
        />
      </div>
    </template>
  </div>
</template>
