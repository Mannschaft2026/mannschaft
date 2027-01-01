<script setup lang="ts">
import type { BulletinThreadResponse, BulletinReplyResponse, BulletinAttachment } from '~/types/bulletin'

const props = withDefaults(defineProps<{
  threadId: number
  canManage?: boolean
  /** 返信欄を出すか（参加者画面の VIEW 利用者は false。既定 true） */
  canReply?: boolean
  /**
   * 他人の添付を削除できるか。TEAM・ORG は ADMIN か MANAGE_CONTENT を持つ DEPUTY_ADMIN だけなので、
   * canManage（ピン・ロック・スレッド削除の表示）とは分けて渡す。村・大会・個人は未指定なら canManage に従う。
   */
  canDeleteOthersAttachments?: boolean
}>(), {
  canReply: true,
  canDeleteOthersAttachments: undefined,
})

const emit = defineEmits<{
  back: []
}>()

const {
  getThread,
  markRead,
  getReplies,
  createReply,
  togglePin,
  toggleLock,
  deleteThread,
  listThreadAttachments,
  getAttachmentDownloadUrl,
  deleteAttachment,
} = useBulletinApi()
const { showSuccess, showError } = useNotification()
const { relativeTime } = useRelativeTime()
const { t } = useI18n()
const { confirmAction } = useConfirmDialog()
const authStore = useAuthStore()

const thread = ref<BulletinThreadResponse | null>(null)
/** システム生成などで投稿者名がない場合もスレッド本体を描画する。 */
const authorDisplayName = computed(() => thread.value?.author.displayName || t('bulletin.unknownAuthor'))
/** 返信一覧（スレッド詳細とは別APIで取得: GET /api/v1/bulletin/threads/{threadId}/replies） */
const replies = ref<BulletinReplyResponse[]>([])
/** APIで同梱された子返信も親の直後に表示する。 */
const visibleReplies = computed(() => flattenReplies(replies.value))
function flattenReplies(items: BulletinReplyResponse[]): BulletinReplyResponse[] {
  return items.flatMap(reply => [reply, ...flattenReplies(reply.children)])
}
/** 添付ファイル一覧 */
const attachments = ref<BulletinAttachment[]>([])
const replyBody = ref('')
const submitting = ref(false)
/** ダウンロード中の attachment id セット */
const downloadingIds = ref<Set<number>>(new Set())
/** 削除確認中の attachment id */
const deletingId = ref<number | null>(null)

/**
 * 削除を送信中、または削除に成功したスレッドの ID。ここにある間は削除を受け付けない
 * （2回目以降は 404 になり、削除できたのに失敗の通知が出る）。失敗したら外して再試行できるようにする。
 */
const deleteLockedThreadIds = ref<Set<number>>(new Set())

/** 現在のユーザー ID */
const currentUserId = computed(() => authStore.currentUser?.id ?? null)

/**
 * スレッドの削除。TEAM・ORG は BE（BulletinThreadService#deleteThread）と同じく、本人は権限なしで、
 * 他人のスレッドは管理の資格（canManage）がある者だけ。村・大会・個人は従来どおり canManage だけで出す。
 */
const canDeleteThread = computed(() => {
  if (props.canManage) return true
  const scoped = thread.value?.scopeType === 'TEAM' || thread.value?.scopeType === 'ORGANIZATION'
  return scoped && currentUserId.value !== null && thread.value?.author?.id === currentUserId.value
})

/** 本人はいつでも自分の添付を削除できる。他人の添付は管理の資格がある者だけ。 */
function canDeleteAttachment(attachment: BulletinAttachment): boolean {
  if (currentUserId.value !== null && attachment.createdBy === currentUserId.value) return true
  const scoped = thread.value?.scopeType === 'TEAM' || thread.value?.scopeType === 'ORGANIZATION'
  return (props.canDeleteOthersAttachments ?? (!scoped && props.canManage)) === true
}

async function loadThread() {
  try {
    const [threadRes, repliesRes, attachmentsRes] = await Promise.all([
      getThread(props.threadId),
      getReplies(props.threadId),
      listThreadAttachments(props.threadId),
    ])
    thread.value = threadRes.data
    replies.value = repliesRes.data ?? []
    attachments.value = attachmentsRes
    markRead(props.threadId)
  } catch {
    showError(t('bulletin.detail.load_failed'))
  }
}

async function onDownloadAttachment(attachment: BulletinAttachment) {
  if (downloadingIds.value.has(attachment.id)) return
  downloadingIds.value = new Set([...downloadingIds.value, attachment.id])
  try {
    const { downloadUrl } = await getAttachmentDownloadUrl(attachment.id)
    // presigned URL を新タブで開いてダウンロード
    window.open(downloadUrl, '_blank', 'noopener,noreferrer')
  } catch {
    showError(t('bulletin.attachment.downloadFailed'))
  } finally {
    downloadingIds.value = new Set([...downloadingIds.value].filter(id => id !== attachment.id))
  }
}

async function onDeleteAttachment(attachment: BulletinAttachment) {
  if (deletingId.value !== null) return
  deletingId.value = attachment.id
  try {
    await deleteAttachment(attachment.id)
    attachments.value = attachments.value.filter(a => a.id !== attachment.id)
    showSuccess(t('bulletin.attachment.deleteSuccess'))
  } catch {
    showError(t('bulletin.attachment.deleteFailed'))
  } finally {
    deletingId.value = null
  }
}

async function onReply() {
  if (!replyBody.value.trim() || submitting.value) return
  submitting.value = true
  try {
    const res = await createReply(props.threadId, replyBody.value.trim())
    replies.value.push(res.data)
    if (thread.value) thread.value.replyCount++
    replyBody.value = ''
    showSuccess(t('bulletin.detail.replied'))
  } catch {
    showError(t('bulletin.detail.reply_failed'))
  } finally {
    submitting.value = false
  }
}

async function onPin() {
  if (!thread.value) return
  try {
    await togglePin(props.threadId, !thread.value.isPinned)
    thread.value.isPinned = !thread.value.isPinned
    showSuccess(thread.value.isPinned ? t('bulletin.detail.pinned') : t('bulletin.detail.unpinned'))
  } catch {
    showError(t('bulletin.detail.operation_failed'))
  }
}

async function onLock() {
  if (!thread.value) return
  try {
    await toggleLock(props.threadId, !thread.value.isLocked)
    thread.value.isLocked = !thread.value.isLocked
    showSuccess(thread.value.isLocked ? t('bulletin.detail.locked') : t('bulletin.detail.unlocked'))
  } catch {
    showError(t('bulletin.detail.operation_failed'))
  }
}

/** スレッドの削除は取り消せないので、確認を通してから送る。 */
function onDelete() {
  const threadId = props.threadId
  if (deleteLockedThreadIds.value.has(threadId)) return
  confirmAction({
    header: t('bulletin.thread.deleteConfirmHeader'),
    message: t('bulletin.thread.deleteConfirmMessage'),
    acceptLabel: t('bulletin.thread.deleteAccept'),
    rejectLabel: t('bulletin.thread.deleteCancel'),
    onAccept: () => doDeleteThread(threadId),
  })
}

async function doDeleteThread(threadId: number) {
  if (deleteLockedThreadIds.value.has(threadId)) return
  deleteLockedThreadIds.value.add(threadId)
  try {
    await deleteThread(threadId)
    showSuccess(t('bulletin.detail.deleted'))
    emit('back')
  } catch {
    deleteLockedThreadIds.value.delete(threadId)
    showError(t('bulletin.detail.delete_failed'))
  }
}

onMounted(() => loadThread())
watch(() => props.threadId, () => loadThread())
</script>

<template>
  <div v-if="thread">
    <!-- 戻るボタン + アクション -->
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <Button icon="pi pi-arrow-left" :label="$t('bulletin.detail.back')" text size="small" class="min-h-11 min-w-11 shrink-0 whitespace-nowrap" @click="emit('back')" />
      <div v-if="canManage || canDeleteThread" class="flex flex-wrap items-center gap-1">
        <template v-if="canManage">
          <Button :icon="thread.isPinned ? 'pi pi-thumbtack' : 'pi pi-thumbtack'" :label="thread.isPinned ? $t('bulletin.detail.unpin') : $t('bulletin.detail.pin')" text size="small" class="min-h-11 min-w-11 shrink-0 whitespace-nowrap" @click="onPin" />
          <Button :icon="thread.isLocked ? 'pi pi-unlock' : 'pi pi-lock'" :label="thread.isLocked ? $t('bulletin.detail.unlock') : $t('bulletin.detail.lock')" text size="small" class="min-h-11 min-w-11 shrink-0 whitespace-nowrap" @click="onLock" />
        </template>
        <Button v-if="canDeleteThread" icon="pi pi-trash" :label="$t('bulletin.thread.deleteAccept')" text size="small" severity="danger" class="min-h-11 min-w-11 shrink-0 whitespace-nowrap" :loading="deleteLockedThreadIds.has(props.threadId)" @click="onDelete" />
      </div>
    </div>

    <!-- スレッド本体 -->
    <SectionCard>
      <h2 class="mb-2 break-words text-xl font-bold [overflow-wrap:anywhere]">{{ thread.title }}</h2>
      <div class="mb-4 flex flex-wrap items-center gap-x-3 gap-y-1 text-sm text-surface-400">
        <Avatar :label="authorDisplayName.charAt(0)" shape="circle" size="small" class="shrink-0" />
        <span class="min-w-0 break-words [overflow-wrap:anywhere]">{{ authorDisplayName }}</span>
        <span class="shrink-0 whitespace-nowrap">{{ relativeTime(thread.createdAt) }}</span>
        <span v-if="thread.readTrackingMode !== 'NONE'" class="shrink-0 whitespace-nowrap"><i class="pi pi-eye" /> {{ $t('bulletin.detail.read_count', { count: thread.readCount }) }}</span>
      </div>
      <!-- eslint-disable-next-line vue/no-v-html -->
      <div class="article-body user-html whitespace-pre-wrap break-words text-sm leading-relaxed [overflow-wrap:anywhere]" v-html="sanitizeHtml(thread.body)" />
    </SectionCard>

    <!-- 添付ファイル一覧 -->
    <div v-if="attachments.length > 0" class="mt-4">
      <h3 class="mb-2 text-sm font-semibold text-surface-500">
        <i class="pi pi-paperclip mr-1" />{{ $t('bulletin.detail.attachments') }}
      </h3>
      <div class="flex flex-col gap-2">
        <div
          v-for="attachment in attachments"
          :key="attachment.id"
          class="flex items-center gap-2 rounded border border-surface-200 bg-surface-50 px-3 py-2 text-sm dark:border-surface-700 dark:bg-surface-800"
        >
          <i class="pi pi-file text-surface-400" />
          <span class="flex-1 truncate">{{ attachment.originalFilename }}</span>
          <span class="text-surface-400">{{ (attachment.fileSize / 1024 / 1024).toFixed(1) }}MB</span>
          <Button
            :label="$t('bulletin.attachment.download')"
            icon="pi pi-download"
            text
            size="small"
            :loading="downloadingIds.has(attachment.id)"
            @click="onDownloadAttachment(attachment)"
          />
          <Button
            v-if="canDeleteAttachment(attachment)"
            :label="$t('bulletin.attachment.delete')"
            icon="pi pi-trash"
            text
            size="small"
            severity="danger"
            :loading="deletingId === attachment.id"
            @click="onDeleteAttachment(attachment)"
          />
        </div>
      </div>
    </div>

    <!-- 返信一覧 -->
    <div class="mt-6">
      <h3 class="mb-3 text-sm font-semibold text-surface-500">{{ $t('bulletin.detail.replies', { count: thread.replyCount }, thread.replyCount) }}</h3>
      <div class="flex flex-col gap-3">
        <div
          v-for="reply in visibleReplies"
          :key="reply.id"
          data-testid="bulletin-reply"
          class="rounded-lg border border-surface-100 bg-surface-0 p-4 dark:border-surface-700 dark:bg-surface-800"
          :style="{ marginLeft: `${reply.depth * 24}px` }"
        >
          <div class="mb-2 flex flex-wrap items-center gap-2 text-xs text-surface-400">
            <span class="font-medium text-surface-600">{{ reply.author.displayName }}</span>
            <span>{{ relativeTime(reply.createdAt) }}</span>
          </div>
          <p class="whitespace-pre-wrap break-words text-sm [overflow-wrap:anywhere]">{{ reply.body }}</p>
        </div>
      </div>
    </div>

    <!-- 返信フォーム -->
    <SectionCard v-if="canReply && !thread.isLocked" class="mt-4">
      <Textarea v-model="replyBody" :placeholder="$t('bulletin.detail.reply_placeholder')" auto-resize rows="2" class="mb-2 w-full" />
      <div class="flex justify-end">
        <Button :label="$t('bulletin.detail.reply')" size="small" class="min-h-11 min-w-11 whitespace-nowrap" :loading="submitting" :disabled="!replyBody.trim()" @click="onReply" />
      </div>
    </SectionCard>
    <div v-else-if="thread.isLocked" class="mt-4 rounded-lg bg-surface-100 p-3 text-center text-sm text-surface-400">
      <i class="pi pi-lock" /> {{ $t('bulletin.detail.locked_notice') }}
    </div>
  </div>

  <div v-else class="flex justify-center py-12">
    <LoadingBounce />
  </div>
</template>
