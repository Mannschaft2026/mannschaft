<script setup lang="ts">
import type { BlogPostResponse, BlogPostStatus } from '~/types/cms'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const { getMyPosts, deleteMyPost, publishMyPost } = useBlogApi()
const { handleError } = useErrorHandler()
const { success } = useNotification()
const { formatDate } = useDatetime()
// 複製（CMP-261206-2114）: 確認 → 複製 → 新しい下書きの編集画面へ
const { duplicate, duplicatingId } = useBlogDuplicate()

const myPosts = ref<BlogPostResponse[]>([])
const loadingMine = ref(false)
const showCreateDialog = ref(false)
const showGuide = ref(false)
const deletingId = ref<number | null>(null)
const publishingId = ref<number | null>(null)

const latestMyPosts = computed<BlogPostResponse[]>(() => myPosts.value.slice(0, 5))

async function loadMyPosts() {
  loadingMine.value = true
  try {
    const res = await getMyPosts({ page: 0, size: 20 })
    myPosts.value = res.data
  } catch (error) {
    handleError(error)
  } finally {
    loadingMine.value = false
  }
}

async function handleDelete(postId: number) {
  deletingId.value = postId
  try {
    await deleteMyPost(postId)
    myPosts.value = myPosts.value.filter((p) => p.id !== postId)
    success(t('blog.post.deleteSuccess'))
  } catch (error) {
    handleError(error)
  } finally {
    deletingId.value = null
  }
}

/**
 * 公開切替の行き先（CMP-261202-1047）。公開中は UNPUBLISHED（下書きには戻さない）、非公開は再公開、
 * それ以外は公開。BlogPostList の公開切替と同じ規則。
 */
function publishToggle(post: BlogPostResponse): { status: BlogPostStatus, label: string, toast: string } {
  const current = post.meta?.status ?? 'DRAFT'
  if (current === 'PUBLISHED') {
    return { status: 'UNPUBLISHED', label: t('blog.post.unpublishButton'), toast: t('blog.post.unpublishSuccess') }
  }
  if (current === 'UNPUBLISHED') {
    return { status: 'PUBLISHED', label: t('blog.post.republishButton'), toast: t('blog.post.republishSuccess') }
  }
  return { status: 'PUBLISHED', label: t('blog.post.publishButton'), toast: t('blog.post.publishSuccess') }
}

async function handleTogglePublish(post: BlogPostResponse) {
  publishingId.value = post.id
  try {
    const toggle = publishToggle(post)
    await publishMyPost(post.id, { status: toggle.status })
    const idx = myPosts.value.findIndex((p) => p.id === post.id)
    if (idx >= 0 && myPosts.value[idx]) {
      myPosts.value[idx] = {
        ...myPosts.value[idx]!,
        meta: { ...myPosts.value[idx]!.meta, status: toggle.status, visibility: myPosts.value[idx]!.meta?.visibility ?? null, postType: myPosts.value[idx]!.meta?.postType ?? null, publicVisible: myPosts.value[idx]!.meta?.publicVisible ?? false },
      }
    }
    success(toggle.toast)
  } catch (error) {
    handleError(error)
  } finally {
    publishingId.value = null
  }
}

function getStatusClass(status: BlogPostStatus): string {
  switch (status) {
    case 'DRAFT':
      return 'bg-surface-100 text-surface-600 dark:bg-surface-800 dark:text-surface-300'
    case 'PUBLISHED':
      return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'SCHEDULED':
      return 'bg-blue-100 text-blue-700 dark:bg-blue-900 dark:text-blue-300'
    case 'ARCHIVED':
      return 'bg-surface-100 text-surface-500'
    case 'UNPUBLISHED':
      return 'bg-orange-100 text-orange-700 dark:bg-orange-900 dark:text-orange-300'
    default:
      return 'bg-surface-100 text-surface-600'
  }
}

function getStatusLabel(status: BlogPostStatus): string {
  switch (status) {
    case 'DRAFT':
      return t('blog.post.draft')
    case 'PUBLISHED':
      return t('blog.post.published')
    case 'SCHEDULED':
      return t('blog.post.scheduled')
    case 'ARCHIVED':
      return t('blog.post.archived')
    case 'UNPUBLISHED':
      return t('blog.post.unpublished')
    default:
      return status
  }
}

onMounted(() => loadMyPosts())
</script>

<template>
  <div class="mx-auto max-w-5xl px-4 py-8">
    <!-- ヘッダー -->
    <PageHeader :title="$t('blog.post.myBlog')" help @help="showGuide = true">
      <template #actions>
        <NuxtLink to="/me/blog/settings">
          <Button
            icon="pi pi-cog"
            :label="$t('blog.post.settings')"
            text
            severity="secondary"
          />
        </NuxtLink>
        <Button
          icon="pi pi-plus"
          :label="$t('blog.post.createNew')"
          @click="showCreateDialog = true"
        />
      </template>
    </PageHeader>

    <!-- 上段: 自分の投稿（横スクロール） -->
    <section class="mb-8">
      <div class="mb-3 flex items-center justify-between">
        <h2 class="text-base font-semibold text-surface-800 dark:text-surface-100">
          {{ $t('blog.post.myPosts') }}
        </h2>
        <span v-if="myPosts.length > 0" class="text-xs text-surface-400">
          {{ $t('blog.post.latestCount', { count: latestMyPosts.length, total: myPosts.length }) }}
        </span>
      </div>

      <PageLoading v-if="loadingMine" />

      <div v-else-if="latestMyPosts.length > 0" class="flex gap-3 overflow-x-auto pb-2">
        <div
          v-for="post in latestMyPosts"
          :key="post.id"
          class="flex w-60 shrink-0 flex-col gap-2 rounded-xl border border-surface-200 bg-surface-0 p-3 dark:border-surface-700 dark:bg-surface-900"
        >
          <!-- サムネイル -->
          <div class="relative">
            <img
              v-if="post.content?.coverImageUrl"
              :src="post.content.coverImageUrl"
              :alt="post.content?.title"
              class="h-28 w-full rounded-lg object-cover"
            >
            <div
              v-else
              class="flex h-28 w-full items-center justify-center rounded-lg bg-surface-100 dark:bg-surface-800"
            >
              <i class="pi pi-book text-3xl text-surface-300" />
            </div>
            <span
              :class="getStatusClass(post.meta?.status ?? 'DRAFT')"
              class="absolute top-1.5 left-1.5 rounded px-1.5 py-0.5 text-[10px] font-medium"
            >
              {{ getStatusLabel(post.meta?.status ?? 'DRAFT') }}
            </span>
          </div>

          <!-- 記事情報 -->
          <h3 class="line-clamp-2 text-sm font-semibold text-surface-800 dark:text-surface-100">
            {{ post.content?.title }}
          </h3>
          <p v-if="post.audit?.publishedAt" class="text-[10px] text-surface-400">
            {{ formatDate(post.audit.publishedAt) }}
          </p>

          <!-- 操作ボタン -->
          <div class="mt-auto flex items-center justify-end gap-0.5 border-t border-surface-100 pt-1.5 dark:border-surface-800">
            <Button
              v-if="post.meta?.status !== 'ARCHIVED'"
              :icon="post.meta?.status === 'PUBLISHED' ? 'pi pi-eye-slash' : 'pi pi-eye'"
              :loading="publishingId === post.id"
              text
              severity="secondary"
              size="small"
              class="min-h-11 min-w-11"
              :title="publishToggle(post).label"
              :aria-label="publishToggle(post).label"
              :data-testid="`blog-my-post-toggle-${post.id}`"
              @click="handleTogglePublish(post)"
            />
            <NuxtLink :to="`/blog/posts/${post.id}/edit`">
              <Button
                icon="pi pi-pencil"
                text
                severity="secondary"
                size="small"
              class="min-h-11 min-w-11"
                :title="$t('blog.post.editPost')"
              />
            </NuxtLink>
            <Button
              icon="pi pi-copy"
              text
              severity="secondary"
              size="small"
              class="min-h-11 min-w-11"
              :loading="duplicatingId === post.id"
              :title="t('blog.duplicate.button')"
              :aria-label="t('blog.duplicate.button')"
              :data-testid="`blog-my-post-duplicate-${post.id}`"
              @click="duplicate(post.id)"
            />
            <Button
              icon="pi pi-trash"
              text
              severity="danger"
              size="small"
              class="min-h-11 min-w-11"
              :loading="deletingId === post.id"
              :title="$t('blog.post.deletePost')"
              @click="handleDelete(post.id)"
            />
          </div>
        </div>
      </div>

      <!-- 空状態 -->
      <div
        v-else
        class="flex flex-col items-center justify-center gap-3 rounded-xl border border-dashed border-surface-300 bg-surface-50 py-6 dark:border-surface-600 dark:bg-surface-800/50"
      >
        <DashboardEmptyState icon="pi pi-book" :message="$t('blog.post.noPost')" />
        <Button
          :label="$t('blog.post.createFirst')"
          icon="pi pi-plus"
          size="small"
          @click="showCreateDialog = true"
        />
      </div>
    </section>

    <!-- 下段: みんなの投稿 -->
    <section>
      <h2 class="mb-3 text-base font-semibold text-surface-800 dark:text-surface-100">
        {{ $t('blog.post.allPosts') }}
      </h2>
      <BlogPostList :show-create="false" />
    </section>

    <!-- 新規作成ダイアログ -->
    <BlogCreateDialog v-model:visible="showCreateDialog" />

    <!-- 使い方ガイドモーダル -->
    <BlogGuideModal v-model:visible="showGuide" />
  </div>
</template>
