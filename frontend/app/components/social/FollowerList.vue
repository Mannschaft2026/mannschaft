<script setup lang="ts">
import { followListTarget } from '~/utils/followListTarget'
import type { FollowRecord } from '~/types/social-profile'

const props = defineProps<{ mode: 'following' | 'followers'; userId: number }>()
const socialApi = useSocialProfileApi()
const { handleError } = useErrorHandler()
const records = ref<FollowRecord[]>([])
const loading = ref(true)
const nextCursor = ref<string | null>(null)
const loadingMore = ref(false)
const loadError = shallowRef<unknown>(null)
let generation = 0

async function loadInitial() {
  const request = ++generation
  records.value = []
  nextCursor.value = null
  loadError.value = null
  loading.value = true
  loadingMore.value = false
  try {
    if (!props.userId || props.userId <= 0) throw new Error('Follow target is required')
    const fn = props.mode === 'following' ? socialApi.getUserFollowing : socialApi.getUserFollowers
    const res = await fn(props.userId, { size: 20 })
    if (request !== generation) return
    records.value = res.data
    nextCursor.value = res.meta.nextCursor
  } catch (error) {
    if (request !== generation) return
    loadError.value = error
    handleError(error)
  } finally {
    if (request === generation) loading.value = false
  }
}

async function loadMore() {
  if (!nextCursor.value || loadingMore.value || loading.value) return
  const request = generation
  loadingMore.value = true
  try {
    const fn = props.mode === 'following' ? socialApi.getUserFollowing : socialApi.getUserFollowers
    const res = await fn(props.userId, { cursor: nextCursor.value, size: 20 })
    if (request !== generation) return
    records.value.push(...res.data)
    nextCursor.value = res.meta.nextCursor
  } catch (error) {
    if (request === generation) handleError(error)
  } finally {
    if (request === generation) loadingMore.value = false
  }
}

onMounted(loadInitial)
watch(() => [props.userId, props.mode], loadInitial)
onBeforeUnmount(() => { generation++ })
</script>

<template>
  <div>
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="loadInitial" />
    <DashboardEmptyState
      v-else-if="records.length === 0"
      icon="pi pi-users"
      :message="mode === 'following' ? $t('label.noFollowing') : $t('label.noFollowers')"
    />
    <div v-else class="space-y-3">
      <div
        v-for="record in records"
        :key="record.id"
        class="flex items-center gap-3 rounded-lg border border-surface-300 p-3 dark:border-surface-600"
      >
        <img v-if="record.avatarUrl" :src="record.avatarUrl" alt="" class="h-10 w-10 rounded-full object-cover">
        <div v-else class="flex h-10 w-10 items-center justify-center rounded-full bg-primary/10 text-primary">
          <i class="pi pi-user" />
        </div>
        <div class="min-w-0 flex-1">
          <GuardedLink
            v-if="followListTarget(record, mode === 'following')"
            :to="followListTarget(record, mode === 'following')!"
            class="inline-flex min-h-11 items-center truncate font-medium"
          >
            {{ record.displayName }}
          </GuardedLink>
          <p v-else class="text-sm font-medium">{{ record.displayName ?? $t('label.followTargetUnavailable') }}</p>
          <p v-if="record.handle" class="text-xs text-surface-500">@{{ record.handle }}</p>
        </div>
      </div>
      <div v-if="nextCursor" class="flex justify-center pt-4">
        <Button :label="$t('label.loadMore')" :loading="loadingMore" severity="secondary" outlined @click="loadMore" />
      </div>
    </div>
  </div>
</template>
