<script setup lang="ts">
import type { KbPageResponse, KbPageRevisionSummaryResponse } from '~/types/knowledgeBase'
import type { KbScopeType } from '~/composables/useKnowledgeBaseApi'
import FavoriteToggleButton from '~/components/favorites/FavoriteToggleButton.vue'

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
  updated: []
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

const page = ref<KbPageResponse | null>(null)
const revisions = ref<KbPageRevisionSummaryResponse[]>([])
const showRevisions = ref(false)
const isPinned = ref(false)
const isFavorited = ref(false)

async function loadPage() {
  try {
    const res = await getPage(props.scopeId, props.pageId)
    page.value = res.data
  } catch {
    showError(t('kb.common.load_failed'))
  }
}

async function onPublish() {
  if (!page.value) return
  try {
    const res = await publishPage(props.scopeId, props.pageId)
    page.value = res.data
    showSuccess(t('kb.detail.published'))
    emit('updated')
  } catch {
    showError(t('kb.detail.publish_failed'))
  }
}

async function onArchive() {
  if (!page.value) return
  try {
    const res = await archivePage(props.scopeId, props.pageId)
    page.value = res.data
    showSuccess(t('kb.detail.archived'))
    emit('updated')
  } catch {
    showError(t('kb.detail.archive_failed'))
  }
}

async function onDelete() {
  try {
    await deletePage(props.scopeId, props.pageId)
    showSuccess(t('kb.detail.deleted'))
    emit('deleted')
  } catch {
    showError(t('kb.detail.delete_failed'))
  }
}

async function onTogglePin() {
  try {
    if (isPinned.value) {
      await unpinPage(props.scopeId, props.pageId)
      isPinned.value = false
      showSuccess(t('kb.detail.unpinned'))
    } else {
      await pinPage(props.scopeId, props.pageId)
      isPinned.value = true
      showSuccess(t('kb.detail.pinned'))
    }
  } catch {
    showError(t('kb.detail.operation_failed'))
  }
}

async function onToggleFavorite() {
  try {
    if (isFavorited.value) {
      await unfavoritePage(props.scopeId, props.pageId)
      isFavorited.value = false
      showSuccess(t('kb.detail.unfavorited'))
    } else {
      await favoritePage(props.scopeId, props.pageId)
      isFavorited.value = true
      showSuccess(t('kb.detail.favorited'))
    }
  } catch {
    showError(t('kb.detail.operation_failed'))
  }
}

async function loadRevisions() {
  try {
    const res = await getRevisions(props.scopeId, props.pageId)
    revisions.value = res.data
  } catch {
    showError(t('kb.detail.history_failed'))
  }
}

async function onRestoreRevision(revisionId: number) {
  try {
    const res = await restoreRevision(props.scopeId, props.pageId, revisionId)
    page.value = res.data
    showSuccess(t('kb.detail.restored'))
    emit('updated')
  } catch {
    showError(t('kb.detail.restore_failed'))
  }
}

function toggleRevisions() {
  showRevisions.value = !showRevisions.value
  if (showRevisions.value && revisions.value.length === 0) {
    loadRevisions()
  }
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
  showRevisions.value = false
  revisions.value = []
  loadPage()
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
            :icon="isPinned ? 'pi pi-thumbtack' : 'pi pi-thumbtack'"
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
            v-if="page.status === 'DRAFT'"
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
          <span v-if="page.icon" class="text-2xl">{{ page.icon }}</span>
          <h2 class="text-xl font-bold">{{ page.title }}</h2>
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
          <span class="text-xs text-surface-300 dark:text-surface-500">v{{ page.version }}</span>
        </div>
      </div>

      <!-- Body（sanitizeHtml により sanitize 済み） -->
      <!-- eslint-disable vue/no-v-html -->
      <div
        v-if="page.body"
        class="article-body text-sm leading-relaxed"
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
      <div v-if="revisions.length > 0" class="flex flex-col gap-2">
        <div
          v-for="rev in revisions"
          :key="rev.id"
          class="flex items-center justify-between rounded-lg border border-surface-100 p-3 dark:border-surface-700"
        >
          <div class="text-sm">
            <span class="font-medium">v{{ rev.version }}</span>
            <span class="ml-2 text-surface-400">{{ relativeTime(rev.createdAt) }}</span>
          </div>
          <Button
            v-if="canManage && rev.version !== page!.version"
            :label="$t('kb.detail.restore')"
            text
            size="small"
            @click="onRestoreRevision(rev.id)"
          />
        </div>
      </div>
      <p v-else class="text-sm text-surface-400">{{ $t('kb.detail.no_history') }}</p>
    </div>
  </div>

  <div v-else class="flex justify-center py-12">
    <LoadingBounce />
  </div>
</template>
