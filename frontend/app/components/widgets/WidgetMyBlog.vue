<script setup lang="ts">
import dayjs from 'dayjs'
import type { BlogPostResponse } from '~/types/cms'

const { t } = useI18n()
const { getMyPosts } = useBlogApi()
const { captureQuiet } = useErrorReport()
const { userTimezone } = useDatetime()

const posts = ref<BlogPostResponse[]>([])
const loading = ref(true)
const showCreate = ref(false)

const statusLabel = computed<Record<string, string>>(() => ({
  DRAFT: t('dashboard.widgets.myBlog.status.draft'),
  PUBLISHED: t('dashboard.widgets.myBlog.status.published'),
  SCHEDULED: t('dashboard.widgets.myBlog.status.scheduled'),
  UNPUBLISHED: t('dashboard.widgets.myBlog.status.unpublished'),
}))
const statusSeverity: Record<string, string> = {
  DRAFT: 'secondary',
  PUBLISHED: 'success',
  SCHEDULED: 'info',
  UNPUBLISHED: 'warn',
}

async function load() {
  loading.value = true
  try {
    const res = await getMyPosts({ size: 20 })
    posts.value = res.data
  } catch (error) {
    captureQuiet(error, { context: 'WidgetMyBlog: ブログ記事取得' })
    posts.value = []
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <DashboardWidgetCard
    :title="t('dashboard.widgets.myBlog.title')"
    icon="pi pi-book"
    to="/blog"
    :loading="loading"
    :col-span="2"
    refreshable
    @refresh="load"
  >
    <template #default>
      <div class="mb-3 flex justify-end">
        <Button :label="t('dashboard.widgets.myBlog.create')" icon="pi pi-plus" size="small" @click="showCreate = true" />
      </div>

      <div v-if="posts.length > 0" class="space-y-2">
        <div
          v-for="post in posts"
          :key="post.id"
          class="flex cursor-pointer items-center gap-3 rounded-lg border-2 border-surface-300 px-2 py-2 transition-colors hover:bg-surface-50 dark:border-surface-600 dark:hover:bg-surface-700/50"
          @click="navigateTo(`/blog/posts/${post.id}/edit`)"
        >
          <div class="min-w-0 flex-1">
            <p class="truncate text-sm font-medium">{{ post.content?.title }}</p>
            <p class="text-xs text-surface-400">
              {{ dayjs(post.audit?.publishedAt || post.audit?.createdAt).tz(userTimezone).format('YYYY/MM/DD') }}
            </p>
          </div>
          <Tag
            :value="statusLabel[post.meta?.status ?? ''] ?? post.meta?.status ?? ''"
            :severity="statusSeverity[post.meta?.status ?? ''] ?? 'secondary'"
            rounded
          />
        </div>
        <div class="flex justify-end pt-1">
          <NuxtLink to="/blog" class="text-sm text-primary hover:underline">
            {{ $t('button.view_all') }}
          </NuxtLink>
        </div>
      </div>
      <DashboardEmptyState v-else icon="pi pi-book" :message="t('dashboard.widgets.myBlog.empty')" />
    </template>
  </DashboardWidgetCard>

  <BlogCreateDialog v-model:visible="showCreate" />
</template>
