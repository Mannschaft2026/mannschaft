<script setup lang="ts">
import { formatTodoPostedAt } from '~/utils/todoDate'

const { t, locale } = useI18n()
const { userTimezone } = useDatetime()

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  todoId: number
}>()

const todoApi = useTodoApi()
const authStore = useAuthStore()
const notification = useNotification()

interface CommentUser {
  id: number
  displayName: string
  avatarUrl?: string | null
}

/** BE レスポンス構造: user フィールドにネスト */
interface Comment {
  id: number
  todoId: number
  user: CommentUser
  body: string
  createdAt: string
  updatedAt: string
}

const comments = ref<Comment[]>([])
const loading = ref(true)
/** 取得の失敗。「コメントなし」と取り違えないよう、空の一覧とは別に持つ */
const loadError = shallowRef<unknown>(null)
const newComment = ref('')
const submitting = ref(false)
const editingId = ref<number | null>(null)
const editBody = ref('')

async function loadComments() {
  loading.value = true
  loadError.value = null
  try {
    const res = await todoApi.getComments(props.scopeType, props.scopeId, props.todoId)
    comments.value = res.data
  }
  catch (error) {
    comments.value = []
    loadError.value = error
  }
  finally { loading.value = false }
}

async function submitComment() {
  if (!newComment.value.trim()) return
  submitting.value = true
  try {
    await todoApi.addComment(props.scopeType, props.scopeId, props.todoId, newComment.value.trim())
    newComment.value = ''
    await loadComments()
  }
  catch { notification.error(t('todo_page.comment.post_failed')) }
  finally { submitting.value = false }
}

function startEdit(comment: Comment) {
  editingId.value = comment.id
  editBody.value = comment.body
}

async function saveEdit(commentId: number) {
  if (!editBody.value.trim()) return
  try {
    await todoApi.updateComment(props.scopeType, props.scopeId, props.todoId, commentId, editBody.value.trim())
    editingId.value = null
    await loadComments()
  }
  catch { notification.error(t('todo_page.comment.update_failed')) }
}

async function deleteComment(commentId: number) {
  if (!confirm(t('todo_page.comment.delete_confirm'))) return
  try {
    await todoApi.deleteComment(props.scopeType, props.scopeId, props.todoId, commentId)
    notification.success(t('todo_page.comment.deleted'))
    await loadComments()
  }
  catch { notification.error(t('todo_page.comment.delete_failed')) }
}

function formatDate(dateStr: string): string {
  return formatTodoPostedAt(dateStr, locale.value, userTimezone.value)
}

onMounted(loadComments)
</script>

<template>
  <div>
    <h4 class="mb-3 text-sm font-semibold">{{ $t('todo_page.comment.title') }}</h4>

    <!-- コメント一覧 -->
    <div v-if="loading" class="space-y-3">
      <Skeleton height="3rem" />
      <Skeleton height="3rem" />
    </div>
    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      show-retry
      testid="todo-comments-error"
      @retry="loadComments"
    />
    <div v-else-if="comments.length > 0" class="space-y-3">
      <div v-for="comment in comments" :key="comment.id" class="flex gap-3">
        <Avatar
          :image="comment.user.avatarUrl ?? undefined"
          :label="comment.user.avatarUrl ? undefined : (comment.user.displayName?.charAt(0) ?? '?')"
          shape="circle"
          size="normal"
        />
        <div class="min-w-0 flex-1">
          <div class="flex items-center gap-2">
            <span class="text-sm font-medium">{{ comment.user.displayName }}</span>
            <span class="text-xs text-surface-400">{{ formatDate(comment.createdAt) }}</span>
          </div>
          <!-- 編集モード -->
          <div v-if="editingId === comment.id" class="mt-1">
            <Textarea v-model="editBody" rows="2" class="w-full" auto-resize />
            <div class="mt-1 flex gap-1">
              <Button :label="$t('button.save')" size="small" @click="saveEdit(comment.id)" />
              <Button :label="$t('button.cancel')" size="small" text @click="editingId = null" />
            </div>
          </div>
          <!-- 表示モード -->
          <div v-else>
            <p class="mt-1 whitespace-pre-wrap text-sm text-surface-700 dark:text-surface-300">{{ comment.body }}</p>
            <div v-if="comment.user.id === authStore.currentUser?.id" class="mt-1 flex gap-1">
              <Button icon="pi pi-pencil" text rounded size="small" @click="startEdit(comment)" />
              <Button icon="pi pi-trash" text rounded size="small" severity="danger" @click="deleteComment(comment.id)" />
            </div>
          </div>
        </div>
      </div>
    </div>
    <p v-else class="text-sm text-surface-400">{{ $t('todo_page.comment.empty') }}</p>

    <!-- 投稿フォーム -->
    <div class="mt-4 flex gap-2">
      <Textarea v-model="newComment" rows="1" class="flex-1" :placeholder="$t('todo_page.comment.placeholder')" auto-resize data-testid="todo-comment-input" />
      <Button icon="pi pi-send" :loading="submitting" :disabled="!newComment.trim()" data-testid="todo-comment-submit" @click="submitComment" />
    </div>
  </div>
</template>
