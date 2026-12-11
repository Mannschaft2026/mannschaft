<script setup lang="ts">
import type { BlogPostResponse, BlogTag } from '~/types/cms'

const props = withDefaults(
  defineProps<{
    scopeType?: string
    scopeId?: string
    canCreate?: boolean
    showCreate?: boolean
    /**
     * チーム・組織のブログへ直接書けるスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）。
     * 記事の作成ボタン・編集・公開切替・削除に使う（掲載申請モデル。作者本人でも MEMBER には出さない。CMP-261207-0832）。
     */
    canManage?: boolean
    /** タグ更新・削除の権限（ADMIN/DEPUTY_ADMIN。BE の checkScopeAdmin）。未指定なら canManage と同じ。 */
    canManageTags?: boolean
  }>(),
  {
    scopeType: undefined,
    scopeId: undefined,
    canCreate: false,
    showCreate: undefined,
    canManage: false,
    canManageTags: undefined,
  },
)

const emit = defineEmits<{
  select: [post: BlogPostResponse]
}>()

const { t } = useI18n()
const { getPosts, createPost, changePublishStatus, deletePost, getTags, createTag, deleteTag } =
  useBlogApi()
const { error: showError, success } = useNotification()
const { relativeTime } = useRelativeTime()
const authStore = useAuthStore()
// 複製（CMP-261206-2114）: 編集できる記事（canEditPost）にだけ出す。確認 → 複製 → 新しい下書きの編集画面へ
const { duplicate, duplicatingId } = useBlogDuplicate()

const isGroupScope = computed(() => props.scopeType === 'TEAM' || props.scopeType === 'ORGANIZATION')

// scopeType が未指定（個人ブログ）の場合は常に作成可能。showCreate=false で明示的に非表示化。
// チーム・組織の記事を作れるのはスコープ管理者（canManage）だけ（BE は MEMBER を 403。CMP-261207-0832）。
const showCreateButton = computed(
  () =>
    props.showCreate !== false &&
    (isGroupScope.value
      ? props.canManage
      : props.canCreate || !props.scopeType || props.scopeType === 'PERSONAL'),
)

/** タグ削除ボタンの表示権限（未指定なら canManage）。 */
const canDeleteTags = computed(() => props.canManageTags ?? props.canManage)

// タグ機能はチーム/組織スコープのみ（blog_tags は team_id/organization_id を持つスコープ単位の語彙で、
// 個人ブログにはタグの概念が無い）。BE のガード実測に合わせ、一覧・作成はメンバー（canCreate）、
// 更新・削除は ADMIN/DEPUTY_ADMIN（canManage）に限定する。
const showTagSection = computed(
  () => (props.scopeType === 'TEAM' || props.scopeType === 'ORGANIZATION') && props.canCreate,
)

const posts = ref<BlogPostResponse[]>([])
const loading = ref(false)
/** 一覧取得の失敗。true の間は「記事がありません」ではなく失敗表示を出す。 */
const loadError = ref(false)

// 新規作成ダイアログ
const showCreateDialog = ref(false)
const creating = ref(false)
const createForm = ref({ title: '' })

async function loadPosts() {
  loading.value = true
  try {
    const res = await getPosts({
      scope_type: props.scopeType,
      scope_id: props.scopeId,
      page: 0,
      size: 20,
    })
    posts.value = res.data
    loadError.value = false
  } catch {
    posts.value = []
    loadError.value = true
    showError(t('blog.post.loadListFailed'))
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  createForm.value = { title: '' }
  showCreateDialog.value = true
}

async function submitCreate() {
  if (!createForm.value.title.trim()) return
  creating.value = true
  try {
    const res = await createPost({
      title: createForm.value.title,
      body: '.',
      scopeType: props.scopeType ?? null,
      scopeId: props.scopeId ?? null,
    })
    showCreateDialog.value = false
    const q = new URLSearchParams({ title: res.data.content?.title ?? '' })
    if (res.data.scopeType) q.set('scopeType', res.data.scopeType)
    if (res.data.scopeId != null) q.set('scopeId', String(res.data.scopeId))
    navigateTo(`/blog/posts/${res.data.id}/edit?${q.toString()}`)
  } catch {
    showError(t('blog.post.createFailed'))
  } finally {
    creating.value = false
  }
}

function isValidId(id: number | null | undefined): id is number {
  return typeof id === 'number' && Number.isSafeInteger(id) && id > 0
}

/** 現行APIの scope.authorId を正準とし、欠損同士を本人一致としない。 */
function isOwnPost(post: BlogPostResponse): boolean {
  const authorId = post.scope?.authorId
  const currentUserId = authStore.currentUser?.id
  return isValidId(authorId) && isValidId(currentUserId) && authorId === currentUserId
}

/**
 * 編集入口: チーム/組織スコープではスコープ管理者（canManage）だけ（作者本人でも MEMBER は BE の書込の門で 403。
 * CMP-261207-0832）。それ以外（個人ブログの一覧）は投稿者本人。
 * 編集画面は編集用取得 API（書込の門）で開くので、管理者も他人の記事を編集できる（CMP-261202-1046）。
 */
function canEditPost(post: BlogPostResponse): boolean {
  if (!isValidId(post.id)) return false
  if (!isGroupScope.value) return isOwnPost(post)
  if (!props.canManage) return false
  // BE の書込判定（canWrite）は記事ごとにチームを先に見る（team_id があればそのチームの ADMIN、無ければ組織の ADMIN）。
  // canManage は表示中のスコープの管理権限なので、記事が表示中のスコープの判定先であるときだけ編集を出す
  if (props.scopeType === 'TEAM') return isValidId(post.scope?.teamId)
  if (props.scopeType === 'ORGANIZATION') {
    return !isValidId(post.scope?.teamId) && isValidId(post.scope?.organizationId)
  }
  return false
}

/** タイトルは公開記事の閲覧入口。未公開・スコープ不明の記事を編集へ送り込まない。 */
function postReadRoute(post: BlogPostResponse): { path: string; query?: Record<string, string> } | null {
  const slug = post.content?.slug
  if (post.meta?.status !== 'PUBLISHED' || !slug?.trim() || !post.scope) return null
  const { teamId, organizationId, userId } = post.scope
  if ([teamId, organizationId, userId].filter(id => id != null).length !== 1) return null
  const encodedSlug = encodeURIComponent(slug)
  if (isValidId(teamId)) return { path: `/blog/posts/${encodedSlug}`, query: { teamId: String(teamId) } }
  if (isValidId(organizationId)) return { path: `/blog/posts/${encodedSlug}`, query: { organizationId: String(organizationId) } }
  if (isValidId(userId)) return { path: `/users/${userId}/blog/posts/${encodedSlug}` }
  return null
}

/**
 * スコープ管理者（canManage）だけが公開切替・削除できる（BE の書込の門。作者本人でも MEMBER は 403。CMP-261207-0832）。
 * チーム/組織スコープでのみ表示する。個人ブログ（scopeType 未指定）の「みんなの投稿」には元々この操作が無く、
 * `/blog`（マイブログ）ページ側に専用の自分の投稿管理 UI（/users/me/blog/posts 系）が既にあるため、
 * ここで重複して出すと同じ操作の入口が二重になる。
 */
function canModeratePost(post: BlogPostResponse): boolean {
  if (props.scopeType !== 'TEAM' && props.scopeType !== 'ORGANIZATION') return false
  if (!isValidId(post.id)) return false
  return props.canManage
}

/**
 * 公開切替の行き先（CMP-261202-1047）。公開中は「非公開」で UNPUBLISHED（下書きには戻さない。下書きにすると
 * 管理者の一覧から消えるため）、非公開は「再公開」で PUBLISHED、それ以外は「公開」で PUBLISHED。
 */
function publishToggle(post: BlogPostResponse): { status: 'PUBLISHED' | 'UNPUBLISHED', label: string, toast: string } {
  const current = post.meta?.status
  if (current === 'PUBLISHED') {
    return { status: 'UNPUBLISHED', label: t('blog.post.unpublishButton'), toast: t('blog.post.unpublishSuccess') }
  }
  if (current === 'UNPUBLISHED') {
    return { status: 'PUBLISHED', label: t('blog.post.republishButton'), toast: t('blog.post.republishSuccess') }
  }
  return { status: 'PUBLISHED', label: t('blog.post.publishButton'), toast: t('blog.post.publishSuccess') }
}

async function togglePublish(post: BlogPostResponse) {
  const toggle = publishToggle(post)
  try {
    await changePublishStatus(post.id, toggle.status)
    success(toggle.toast)
    await loadPosts()
  } catch {
    showError(t('blog.post.publishStatusFailed'))
  }
}

async function removePost(id: number) {
  if (!confirm(t('blog.post.deleteConfirm'))) return
  try {
    await deletePost(id)
    success(t('blog.post.deleteSuccess'))
    await loadPosts()
  } catch {
    showError(t('blog.post.deleteFailed'))
  }
}

// --- Tags ---
const tags = ref<BlogTag[]>([])
const tagsLoading = ref(false)
const showTagDialog = ref(false)
const tagName = ref('')
const tagSaving = ref(false)

async function loadTags() {
  if (!showTagSection.value) return
  tagsLoading.value = true
  try {
    const res = await getTags({ scope_type: props.scopeType, scope_id: props.scopeId })
    tags.value = res.data
  } catch {
    showError(t('blog.tag.loadFailed'))
  } finally {
    tagsLoading.value = false
  }
}

function openTagDialog() {
  tagName.value = ''
  showTagDialog.value = true
}

async function saveTag() {
  if (!tagName.value.trim()) return
  tagSaving.value = true
  try {
    await createTag({ name: tagName.value, scopeType: props.scopeType, scopeId: props.scopeId })
    success(t('blog.tag.createSuccess'))
    showTagDialog.value = false
    tagName.value = ''
    await loadTags()
  } catch {
    showError(t('blog.tag.createFailed'))
  } finally {
    tagSaving.value = false
  }
}

async function removeTag(id: number) {
  try {
    await deleteTag(id)
    success(t('blog.tag.deleteSuccess'))
    await loadTags()
  } catch {
    showError(t('blog.tag.deleteFailed'))
  }
}

function getStatusClass(status: string): string {
  switch (status) {
    case 'DRAFT':
      return 'bg-surface-100 text-surface-600'
    case 'PUBLISHED':
      return 'bg-green-100 text-green-700'
    case 'SCHEDULED':
      return 'bg-blue-100 text-blue-700'
    case 'UNPUBLISHED':
      return 'bg-orange-100 text-orange-700'
    default:
      return 'bg-surface-100'
  }
}

function getStatusLabel(status: string): string {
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

onMounted(() => {
  loadPosts()
  loadTags()
})
defineExpose({ refresh: loadPosts })
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <h2 class="text-lg font-semibold">{{ $t('blog.post.listHeading') }}</h2>
      <Button
        v-if="showCreateButton"
        :label="$t('blog.post.createButton')"
        icon="pi pi-plus"
        data-testid="blog-post-create-button"
        @click="openCreateDialog"
      />
    </div>

    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <div
      v-else-if="loadError"
      role="alert"
      data-testid="blog-post-load-error"
      class="flex flex-col items-center gap-3 py-8 text-center text-surface-500"
    >
      <i class="pi pi-exclamation-triangle text-3xl" aria-hidden="true" />
      <p class="text-sm">{{ $t('blog.post.loadListErrorHint') }}</p>
      <Button
        :label="$t('blog.post.reloadList')"
        icon="pi pi-refresh"
        severity="secondary"
        data-testid="blog-post-reload-button"
        @click="loadPosts"
      />
    </div>

    <div v-else class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
      <div
        v-for="post in posts"
        :key="post.id"
        data-testid="blog-post-card"
        class="overflow-hidden rounded-xl border border-surface-300 bg-surface-0 text-left transition-shadow hover:shadow-md dark:border-surface-600 dark:bg-surface-800"
      >
        <div class="block w-full text-left">
          <img v-if="post.content?.coverImageUrl" :src="post.content.coverImageUrl" class="h-40 w-full object-cover" >
          <div class="p-4">
            <div class="mb-2 flex flex-wrap items-center gap-2">
              <span
                :class="getStatusClass(post.meta?.status ?? 'DRAFT')"
                class="rounded px-2 py-0.5 text-xs font-medium"
                >{{ getStatusLabel(post.meta?.status ?? 'DRAFT') }}</span
              >
              <span
                v-for="tag in post.tags.slice(0, 3)"
                :key="tag.id"
                class="rounded bg-surface-100 px-1.5 py-0.5 text-xs text-surface-500"
                >{{ tag.name }}</span
              >
            </div>
            <h3 class="mb-1 text-sm font-semibold">
              <NuxtLink
                v-if="postReadRoute(post)"
                :to="postReadRoute(post) ?? ''"
                :data-testid="`blog-post-read-${post.id}`"
                class="flex min-h-11 items-center hover:underline"
                @click="emit('select', post)"
              >
                <span class="line-clamp-2">{{ post.content?.title }}</span>
              </NuxtLink>
              <span v-else class="line-clamp-2">{{ post.content?.title }}</span>
            </h3>
            <p v-if="post.content?.excerpt" class="mb-2 text-xs text-surface-400 line-clamp-2">
              {{ post.content.excerpt }}
            </p>
            <div class="flex items-center gap-2 text-xs text-surface-400">
              <span v-if="post.author?.displayName">{{ post.author.displayName }}</span>
              <span>{{ relativeTime(post.audit?.publishedAt || post.audit?.createdAt || '') }}</span>
              <span v-if="post.stats?.viewCount"><i class="pi pi-eye" /> {{ post.stats.viewCount }}</span>
            </div>
          </div>
        </div>

        <div
          v-if="canEditPost(post) || canModeratePost(post)"
          class="flex flex-wrap justify-end gap-1 border-t border-surface-200 px-2 py-1 dark:border-surface-700"
        >
          <Button
            v-if="canEditPost(post)"
            :label="$t('blog.post.editPost')"
            icon="pi pi-pencil"
            size="small"
            text
            class="min-h-11 min-w-11"
            :data-testid="`blog-post-edit-${post.id}`"
            @click="navigateTo(`/blog/posts/${post.id}/edit`)"
          />
          <Button
            v-if="canEditPost(post)"
            :label="$t('blog.duplicate.button')"
            icon="pi pi-copy"
            size="small"
            text
            class="min-h-11 min-w-11"
            :loading="duplicatingId === post.id"
            :data-testid="`blog-post-duplicate-${post.id}`"
            @click.stop="duplicate(post.id)"
          />
          <Button
            v-if="canModeratePost(post)"
            :label="publishToggle(post).label"
            size="small"
            :severity="publishToggle(post).status === 'UNPUBLISHED' ? 'secondary' : 'success'"
            text
            :data-testid="`blog-post-toggle-publish-${post.id}`"
            @click.stop="togglePublish(post)"
          />
          <Button
            v-if="canModeratePost(post)"
            icon="pi pi-trash"
            size="small"
            severity="danger"
            text
            :aria-label="$t('blog.post.deletePost')"
            :data-testid="`blog-post-delete-${post.id}`"
            @click.stop="removePost(post.id)"
          />
        </div>
      </div>
    </div>

    <DashboardEmptyState v-if="!loading && !loadError && posts.length === 0" data-testid="blog-post-empty" icon="pi pi-book" :message="$t('blog.post.noPost')" />

    <!-- 新規作成ダイアログ -->
    <Dialog
      v-model:visible="showCreateDialog"
      :header="$t('blog.post.createDialogTitle')"
      :style="{ width: '480px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('blog.post.titleLabel') }} <span class="text-red-500">*</span></label>
          <InputText v-model="createForm.title" :placeholder="$t('blog.post.titlePlaceholder')" class="w-full" />
        </div>
        <p class="text-xs text-surface-500">
          {{ $t('blog.post.createDialogHint') }}
        </p>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showCreateDialog = false" />
        <Button
          :label="$t('button.create')"
          icon="pi pi-check"
          :loading="creating"
          :disabled="!createForm.title.trim()"
          data-testid="blog-post-create-submit"
          @click="submitCreate"
        />
      </template>
    </Dialog>

    <!-- タグ（チーム/組織スコープのみ） -->
    <div v-if="showTagSection" class="mt-8">
      <div class="mb-3 flex items-center justify-between">
        <h2 class="text-lg font-semibold">{{ $t('blog.tag.heading') }}</h2>
        <Button
          :label="$t('blog.tag.addButton')"
          icon="pi pi-plus"
          size="small"
          data-testid="blog-tag-add-button"
          @click="openTagDialog"
        />
      </div>
      <div v-if="tagsLoading" class="flex justify-center py-4">
        <LoadingBounce />
      </div>
      <div v-else class="flex flex-wrap gap-2" data-testid="blog-tag-list">
        <div
          v-for="tag in tags"
          :key="tag.id"
          data-testid="blog-tag-chip"
          class="flex items-center gap-1 rounded-full bg-surface-100 px-3 py-1 text-sm dark:bg-surface-700"
        >
          <span>{{ tag.name }}</span>
          <button
            v-if="canDeleteTags"
            class="ml-1 text-surface-400 hover:text-red-500"
            :aria-label="$t('button.delete')"
            :data-testid="`blog-tag-delete-${tag.id}`"
            @click="removeTag(tag.id)"
          >
            <i class="pi pi-times text-xs" />
          </button>
        </div>
        <div v-if="tags.length === 0" class="text-surface-500">{{ $t('blog.tag.empty') }}</div>
      </div>

      <!-- タグ追加ダイアログ -->
      <Dialog v-model:visible="showTagDialog" :header="$t('blog.tag.addDialogTitle')" :style="{ width: '340px' }" modal>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('blog.tag.nameLabel') }} <span class="text-red-500">*</span></label>
          <InputText v-model="tagName" class="w-full" :placeholder="$t('blog.tag.namePlaceholder')" />
        </div>
        <template #footer>
          <Button :label="$t('button.cancel')" severity="secondary" text @click="showTagDialog = false" />
          <Button
            :label="$t('button.create')"
            :loading="tagSaving"
            :disabled="!tagName.trim()"
            data-testid="blog-tag-create-submit"
            @click="saveTag"
          />
        </template>
      </Dialog>
    </div>
  </div>
</template>
