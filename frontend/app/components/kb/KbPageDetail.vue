<script setup lang="ts">
import type { KbPageResponse, KbPageRevisionSummaryResponse } from '~/types/knowledgeBase'
import type { KbScopeType } from '~/composables/useKnowledgeBaseApi'
import FavoriteToggleButton from '~/components/favorites/FavoriteToggleButton.vue'
import { getApiErrorCode } from '~/utils/loadError'

const props = defineProps<{
  scopeType: KbScopeType
  scopeId: string
  pageId: number
  canManage?: boolean
}>()

const emit = defineEmits<{
  back: []
  edit: [page: KbPageResponse]
  deleted: []
  loaded: [page: KbPageResponse]
}>()

const {
  getPage,
  deletePage,
  publishPage,
  archivePage,
  pinPage,
  unpinPage,
  favoritePage,
  unfavoritePage,
  getRevisions,
  restoreRevision,
} = useKnowledgeBaseApi(props.scopeType)
const { t } = useI18n()
const { success: showSuccess, error: showError } = useNotification()
const { relativeTime } = useRelativeTime()
const { confirmAction } = useConfirmDialog()
const { markIfDenied } = useScopeNotFound()

const page = ref<KbPageResponse | null>(null)
const loadFailed = ref(false)
const revisions = ref<KbPageRevisionSummaryResponse[]>([])
const revisionsLoaded = ref(false)
const showRevisions = ref(false)
const isPinned = ref(false)
const isFavorited = ref(false)

/** 後から出した取得があるとき、古い応答を捨てるための番号。 */
let latestRequest = 0

async function loadPage() {
  const request = ++latestRequest
  loadFailed.value = false
  try {
    const res = await getPage(props.scopeId, props.pageId)
    if (request !== latestRequest) return
    page.value = res.data
    // 初期状態は詳細の取得の値だけを使う（公開などの応答では null のことがある）
    isPinned.value = res.data.pinned === true
    isFavorited.value = res.data.favorited === true
    emit('loaded', res.data)
  } catch (error) {
    if (request !== latestRequest) return
    page.value = null
    // COMMON_002 はスコープの拒否（親シェルが「見つかりません」に置き換える）。ページ単位の拒否は下の表示にする
    if (getApiErrorCode(error) === 'COMMON_002' && markIfDenied(error)) return
    loadFailed.value = true
    showError(t('kb.common.load_failed'))
  }
}

/** ページを操作して応答のページで表示を置き換える。応答が返る前に別のページへ移っていたら何もしない。 */
async function applyPageAction(
  action: () => Promise<{ data: KbPageResponse }>,
  successMessage: string,
  failureMessage: string,
): Promise<boolean> {
  const pageId = props.pageId
  try {
    const res = await action()
    if (pageId !== props.pageId) return false
    page.value = res.data
    showSuccess(successMessage)
    return true
  } catch {
    showError(failureMessage)
    return false
  }
}

async function onPublish() {
  await applyPageAction(
    () => publishPage(props.scopeId, props.pageId),
    t('kb.detail.published'),
    t('kb.detail.publish_failed'),
  )
}

async function onArchive() {
  await applyPageAction(
    () => archivePage(props.scopeId, props.pageId),
    t('kb.detail.archived'),
    t('kb.detail.archive_failed'),
  )
}

function onDelete() {
  const pageId = props.pageId
  confirmAction({
    header: t('kb.detail.delete_confirm_title'),
    message: t('kb.detail.delete_confirm_message'),
    onAccept: async () => {
      try {
        await deletePage(props.scopeId, pageId)
        showSuccess(t('kb.detail.deleted'))
        emit('deleted')
      } catch {
        showError(t('kb.detail.delete_failed'))
      }
    },
  })
}

async function onTogglePin() {
  const pageId = props.pageId
  const pinned = isPinned.value
  try {
    if (pinned) await unpinPage(props.scopeId, pageId)
    else await pinPage(props.scopeId, pageId)
    if (pageId !== props.pageId) return
    isPinned.value = !pinned
    showSuccess(t(pinned ? 'kb.detail.unpinned' : 'kb.detail.pinned'))
  } catch {
    showError(t('kb.detail.operation_failed'))
  }
}

async function onToggleFavorite() {
  const pageId = props.pageId
  const favorited = isFavorited.value
  try {
    if (favorited) await unfavoritePage(props.scopeId, pageId)
    else await favoritePage(props.scopeId, pageId)
    if (pageId !== props.pageId) return
    isFavorited.value = !favorited
    showSuccess(t(favorited ? 'kb.detail.unfavorited' : 'kb.detail.favorited'))
  } catch {
    showError(t('kb.detail.operation_failed'))
  }
}

async function loadRevisions() {
  const pageId = props.pageId
  try {
    const res = await getRevisions(props.scopeId, pageId)
    if (pageId !== props.pageId) return
    revisions.value = res.data
    revisionsLoaded.value = true
  } catch {
    showError(t('kb.detail.history_failed'))
  }
}

async function onRestoreRevision(revisionId: number) {
  const restored = await applyPageAction(
    () => restoreRevision(props.scopeId, props.pageId, revisionId),
    t('kb.detail.restored'),
    t('kb.detail.restore_failed'),
  )
  // 復元すると、復元前の内容が履歴に積まれる
  if (restored) await loadRevisions()
}

function toggleRevisions() {
  showRevisions.value = !showRevisions.value
  if (showRevisions.value) loadRevisions()
}

function getStatusClass(status: string): string {
  switch (status) {
    case 'PUBLISHED': return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'DRAFT': return 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-300'
    case 'ARCHIVED': return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300'
    default: return 'bg-surface-100 text-surface-500'
  }
}

function getStatusLabel(status: string): string {
  const labels: Record<string, string> = { DRAFT: t('kb.common.status_draft'), PUBLISHED: t('kb.common.status_published'), ARCHIVED: t('kb.common.status_archived') }
  return labels[status] || status
}

function getAccessLabel(level: string): string {
  const labels: Record<string, string> = { ALL_MEMBERS: t('kb.common.access_all_members'), ADMIN_ONLY: t('kb.common.access_admin_only'), CUSTOM: t('kb.common.access_custom') }
  return labels[level] || level
}

function getAccessIcon(level: string): string {
  switch (level) {
    case 'ALL_MEMBERS': return 'pi pi-users'
    case 'ADMIN_ONLY': return 'pi pi-shield'
    case 'CUSTOM': return 'pi pi-cog'
    default: return 'pi pi-users'
  }
}

onMounted(() => loadPage())
watch(() => props.pageId, () => {
  page.value = null
  isPinned.value = false
  isFavorited.value = false
  showRevisions.value = false
  revisions.value = []
  revisionsLoaded.value = false
  loadPage()
})

defineExpose({
  /** 編集の保存の後などに、同じページを読み直す。 */
  reload: async () => {
    await loadPage()
    if (showRevisions.value) await loadRevisions()
  },
})
</script>

<template>
  <div v-if="page">
    <!-- Back button + Actions -->
    <div class="mb-4 flex flex-wrap items-center justify-between gap-1">
      <Button icon="pi pi-arrow-left" :label="$t('kb.detail.back_to_list')" text size="small" @click="emit('back')" />
      <div class="flex flex-wrap items-center gap-1">
        <!-- F02.9 ダッシュボードショートカット用お気に入り（F06.5 ブックマークとは別系統） -->
        <FavoriteToggleButton
          entity-type="KB_PAGE"
          :entity-id="String(pageId)"
          :entity-name="page.title"
        />
        <!-- F06.5 KB 内ブックマーク (available to all) -->
        <Button
          :icon="isFavorited ? 'pi pi-bookmark-fill' : 'pi pi-bookmark'"
          :label="isFavorited ? $t('kb.detail.unbookmark') : $t('kb.detail.bookmark')"
          text
          size="small"
          @click="onToggleFavorite"
        />

        <!-- Admin actions -->
        <template v-if="canManage">
          <Button
            icon="pi pi-thumbtack"
            :label="isPinned ? $t('kb.detail.unpin') : $t('kb.detail.pin')"
            text
            size="small"
            @click="onTogglePin"
          />
          <Button
            icon="pi pi-pencil"
            :label="$t('button.edit')"
            text
            size="small"
            @click="emit('edit', page!)"
          />
          <Button
            v-if="page.status === 'DRAFT' || page.status === 'ARCHIVED'"
            icon="pi pi-check-circle"
            :label="$t('kb.detail.publish')"
            text
            size="small"
            severity="success"
            @click="onPublish"
          />
          <Button
            v-if="page.status === 'PUBLISHED'"
            icon="pi pi-inbox"
            :label="$t('kb.detail.archive')"
            text
            size="small"
            severity="warn"
            @click="onArchive"
          />
          <Button
            icon="pi pi-history"
            :label="$t('kb.detail.history')"
            text
            size="small"
            @click="toggleRevisions"
          />
          <Button
            icon="pi pi-trash"
            :label="$t('button.delete')"
            text
            size="small"
            severity="danger"
            @click="onDelete"
          />
        </template>
      </div>
    </div>

    <!-- Page content -->
    <div class="rounded-xl border border-surface-300 bg-surface-0 p-6 dark:border-surface-600 dark:bg-surface-800">
      <!-- Title & Meta -->
      <div class="mb-4">
        <div class="mb-2 flex items-center gap-2">
          <span v-if="page.icon" class="max-w-[30%] shrink-0 text-2xl [overflow-wrap:anywhere]">{{ page.icon }}</span>
          <h2 class="min-w-0 text-xl font-bold [overflow-wrap:anywhere]">{{ page.title }}</h2>
        </div>
        <div class="flex flex-wrap items-center gap-3 text-sm text-surface-400">
          <span
            :class="getStatusClass(page.status)"
            class="rounded px-1.5 py-0.5 text-xs font-medium"
          >
            {{ getStatusLabel(page.status) }}
          </span>
          <span class="flex items-center gap-1">
            <i :class="getAccessIcon(page.accessLevel)" class="text-xs" />
            {{ getAccessLabel(page.accessLevel) }}
          </span>
          <span>{{ relativeTime(page.updatedAt) }}</span>
          <span><i class="pi pi-eye" /> {{ page.viewCount }}</span>
        </div>
      </div>

      <!-- Body（sanitizeHtml により sanitize 済み） -->
      <!-- eslint-disable vue/no-v-html -->
      <div
        v-if="page.body"
        class="article-body user-html break-words text-sm leading-relaxed"
        v-html="sanitizeHtml(page.body)"
      />
      <!-- eslint-enable vue/no-v-html -->
      <div v-else class="py-8 text-center text-surface-400">
        <i class="pi pi-file mb-2 text-3xl" />
        <p>{{ $t('kb.detail.no_body') }}</p>
      </div>
    </div>

    <!-- Revisions panel -->
    <div v-if="showRevisions" class="mt-4 rounded-xl border border-surface-300 bg-surface-0 p-4 dark:border-surface-600 dark:bg-surface-800">
      <h3 class="mb-3 text-sm font-semibold text-surface-500">{{ $t('kb.detail.history_heading') }}</h3>
      <div v-if="revisionsLoaded" class="mb-2 flex flex-col gap-2">
        <!-- 履歴は「更新前の内容」だけを持つので、現行版の行は画面で足す（復元はできない） -->
        <div class="rounded-lg border border-surface-100 p-3 text-sm dark:border-surface-700">
          <span class="font-medium">{{ $t('kb.detail.current_version') }}</span>
          <span class="ml-2 text-surface-400">{{ relativeTime(page.updatedAt) }}</span>
        </div>
        <div
          v-for="rev in revisions"
          :key="rev.id"
          class="flex items-center justify-between rounded-lg border border-surface-100 p-3 dark:border-surface-700"
        >
          <div class="text-sm">
            <span class="font-medium">v{{ rev.revisionNumber }}</span>
            <span class="ml-2 text-surface-400">{{ relativeTime(rev.createdAt) }}</span>
          </div>
          <Button
            v-if="canManage"
            :label="$t('kb.detail.restore')"
            text
            size="small"
            @click="onRestoreRevision(rev.id)"
          />
        </div>
      </div>
      <p v-if="revisions.length === 0" class="text-sm text-surface-400">{{ $t('kb.detail.no_history') }}</p>
    </div>
  </div>

  <div v-else-if="loadFailed" class="flex flex-col items-center gap-3 py-12">
    <p class="text-surface-400">{{ $t('kb.common.load_failed') }}</p>
    <Button icon="pi pi-arrow-left" :label="$t('kb.detail.back_to_list')" text @click="emit('back')" />
  </div>

  <div v-else class="flex justify-center py-12">
    <LoadingBounce />
  </div>
</template>
