<script setup lang="ts">
import type { BlogPostResponse, BlogTag } from '~/types/cms'
import FavoriteToggleButton from '~/components/favorites/FavoriteToggleButton.vue'

const route = useRoute()
const userId = Number(route.params.userId)

const { getUserPosts } = useBlogApi()
const { handleError } = useErrorHandler()
const { relativeTime } = useRelativeTime()

const posts = ref<BlogPostResponse[]>([])
const loading = ref(true)
// 個人ブログの持ち主が退会者・不存在（API が 404。CMP-261218-1621 AC-3）。
// このときはお気に入り（BLOG_AUTHOR は entityId に旧ユーザー ID を載せる）などの導線を出さず、
// 「記事がありません」（有効ユーザーの 0 件）とは別の不在表示にする（AC-12）。
const notFound = ref(false)
const selectedTagIds = ref<number[]>([])

// F02.9 お気に入り表示用の著者名（先頭記事の author.displayName を参照）。
// 著者投稿が 0 件の場合は userId をフォールバックとする。
const authorDisplayName = computed<string>(
  () => posts.value[0]?.author?.displayName ?? String(userId),
)

// 全タグ一覧（投稿から収集）
const allTags = computed<BlogTag[]>(() => {
  const tagMap = new Map<number, BlogTag>()
  for (const post of posts.value) {
    for (const t of post.tags) {
      if (!tagMap.has(t.id)) tagMap.set(t.id, { id: t.id, name: t.name, postCount: 0 })
    }
  }
  return Array.from(tagMap.values())
})

// タグフィルタ適用後の記事一覧
const filteredPosts = computed<BlogPostResponse[]>(() => {
  if (selectedTagIds.value.length === 0) return posts.value
  return posts.value.filter((post) =>
    selectedTagIds.value.every((tagId) => post.tags.some((t) => t.id === tagId)),
  )
})

/** API の 404（退会者・不存在の個人ブログ）か。ofetch の FetchError は statusCode / response.status を持つ。 */
function isNotFoundError(error: unknown): boolean {
  const fetchError = error as { statusCode?: number; status?: number; response?: { status?: number } } | null
  return fetchError?.statusCode === 404 || fetchError?.status === 404 || fetchError?.response?.status === 404
}

const loadFailed = ref(false)
let postsSequence = 0
async function loadPosts() {
  const request = ++postsSequence
  loading.value = true
  notFound.value = false
  loadFailed.value = false
  try {
    const res = await getUserPosts(userId, { page: 0, size: 50 })
    if (request === postsSequence) posts.value = res.data
  } catch (error) {
    if (request !== postsSequence) return
    if (isNotFoundError(error)) {
      // 退会者・不存在は画面の不在表示で伝える（再試行しても変わらないためエラー通知は出さない）
      posts.value = []
      notFound.value = true
    } else {
      // 再取得に失敗したら、解除前の（限定記事を含む）一覧を画面に残さない
      posts.value = []
      loadFailed.value = true
      handleError(error)
    }
  } finally {
    if (request === postsSequence) loading.value = false
  }
}

function toggleTag(tagId: number) {
  const idx = selectedTagIds.value.indexOf(tagId)
  if (idx >= 0) {
    selectedTagIds.value.splice(idx, 1)
  } else {
    selectedTagIds.value.push(tagId)
  }
}

onMounted(() => loadPosts())
</script>

<template>
  <div class="mx-auto max-w-4xl px-4 py-8">
    <div class="mb-6 flex items-center gap-3">
      <PageHeader :title="$t('blog.post.published')" />
      <!-- CMP-261008-1704 フォロー／解除。解除後は一覧を取り直し、フォロワー限定記事を消す -->
      <UserFollowButton class="ml-auto" :user-id="userId" @changed="loadPosts" />
      <!-- F02.9 お気に入りトグル（ブログ作者）。持ち主が退会者・不存在（404）のときは出さない -->
      <FavoriteToggleButton
        v-if="!loading && !notFound"
        entity-type="BLOG_AUTHOR"
        :entity-id="String(userId)"
        :entity-name="authorDisplayName"
      />
    </div>

    <PageLoading v-if="loading" />

    <DashboardEmptyState
      v-else-if="notFound"
      icon="pi pi-book"
      :message="$t('blog.post.blogNotFound')"
    />

    <p v-else-if="loadFailed" class="text-sm text-red-600" data-testid="blog-list-load-failed">
      {{ $t('blog.post.loadListFailed') }}
    </p>

    <template v-else>
      <!-- タグフィルタ -->
      <div v-if="allTags.length > 0" class="mb-6 flex flex-wrap gap-2">
        <button
          v-for="tag in allTags"
          :key="tag.id"
          :class="[
            'rounded-full border px-3 py-1 text-xs transition-colors',
            selectedTagIds.includes(tag.id)
              ? 'border-primary-500 bg-primary-500 text-white'
              : 'border-surface-300 bg-surface-100 text-surface-600 hover:bg-surface-200 dark:border-surface-700 dark:bg-surface-800 dark:text-surface-300 dark:hover:bg-surface-700',
          ]"
          @click="toggleTag(tag.id)"
        >
          #{{ tag.name }}
        </button>
      </div>

      <!-- 記事一覧 -->
      <div v-if="filteredPosts.length > 0" class="grid gap-6 sm:grid-cols-2 lg:grid-cols-3">
        <NuxtLink
          v-for="post in filteredPosts"
          :key="post.id"
          :to="`/users/${userId}/blog/posts/${post.content?.slug}`"
          class="group overflow-hidden rounded-xl border border-surface-200 bg-surface-0 transition-shadow hover:shadow-md dark:border-surface-700 dark:bg-surface-900"
        >
          <img
            v-if="post.content?.coverImageUrl"
            :src="post.content.coverImageUrl"
            :alt="post.content?.title"
            class="h-40 w-full object-cover"
          >
          <div class="p-4">
            <div class="mb-2 flex flex-wrap gap-1">
              <span
                v-for="tag in post.tags.slice(0, 3)"
                :key="tag.id"
                class="rounded bg-surface-100 px-1.5 py-0.5 text-xs text-surface-500 dark:bg-surface-800"
              >
                #{{ tag.name }}
              </span>
            </div>
            <h3 class="mb-1 text-sm font-semibold text-surface-800 line-clamp-2 group-hover:text-primary-600 dark:text-surface-100">
              {{ post.content?.title }}
            </h3>
            <p v-if="post.content?.excerpt" class="mb-2 text-xs text-surface-400 line-clamp-2">
              {{ post.content.excerpt }}
            </p>
            <div class="flex items-center gap-2 text-xs text-surface-400">
              <span>{{ relativeTime(post.audit?.publishedAt || post.audit?.createdAt || '') }}</span>
              <span v-if="post.stats?.viewCount"><i class="pi pi-eye" /> {{ post.stats.viewCount }}</span>
            </div>
          </div>
        </NuxtLink>
      </div>

      <DashboardEmptyState
        v-else
        icon="pi pi-book"
        :message="$t('blog.post.noPost')"
      />
    </template>
  </div>
</template>
