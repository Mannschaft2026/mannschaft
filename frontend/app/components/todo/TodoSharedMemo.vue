<script setup lang="ts">
import type { SharedMemoEntry } from '~/types/todo'
import { formatTodoPostedAt } from '~/utils/todoDate'

const { t, locale } = useI18n()
const { userTimezone } = useDatetime()

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  todoId: number
}>()

const memoApi = useTodoMemo()
const notification = useNotification()
const errorReport = useErrorReport()

/** BE の SharedMemoEntryRequest の上限 */
const MEMO_MAX_LENGTH = 2000
/** useTodoMemo.getSharedMemos の1頁の件数 */
const MEMO_PAGE_SIZE = 20

const memos = ref<SharedMemoEntry[]>([])
const loading = ref(false)
const currentPage = ref(0)
const totalPages = ref(1)
const total = ref(0)
const loadError = ref<unknown>(null)
let loadSeq = 0

// 投稿フォーム
const newMemoText = ref('')
const quotedEntry = ref<SharedMemoEntry | null>(null)
const submitting = ref(false)

// 編集状態
const editingId = ref<number | null>(null)
const editingText = ref('')
const savingEdit = ref(false)

// 削除確認
const deletingId = ref<number | null>(null)
const deleting = ref(false)

/**
 * 指定した頁を表示する。その頁がもう無ければ（最後の1件を消した後など）、いまの最終頁を表示する。
 *
 * @param options.silent 表示中の一覧を残したまま背後で取り直す。失敗しても一覧は消さず、最新でないことを知らせる。
 */
async function loadMemos(page: number = 0, options: { silent?: boolean } = {}) {
  const silent = options.silent === true
  const seq = ++loadSeq
  if (!silent) {
    loading.value = true
    loadError.value = null
  }
  currentPage.value = page
  try {
    let res = await memoApi.getSharedMemos(props.scopeType, props.scopeId, props.todoId, page)
    if (res.data.length === 0 && page > 0) {
      const lastPage = Math.max(0, res.meta.totalPages - 1)
      res = await memoApi.getSharedMemos(props.scopeType, props.scopeId, props.todoId, lastPage)
    }
    // 頁を続けて選んだとき、遅れて届いた前の応答で上書きしない
    if (seq !== loadSeq) return
    // 編集中のメモが取り直した頁に無いと、編集欄ごと書きかけが消えるので、いまの一覧を残す
    if (silent && editingId.value !== null && !res.data.some(memo => memo.id === editingId.value)) return
    memos.value = res.data
    currentPage.value = res.meta.page
    totalPages.value = res.meta.totalPages
    total.value = res.meta.total
  } catch (error) {
    if (seq !== loadSeq) return
    errorReport.captureQuiet(error, { context: 'todo.sharedMemo.load' })
    if (silent) notification.error(t('todo_page.memo.refresh_failed'))
    else loadError.value = error
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

/** 投稿したメモのある頁を表示する。一覧は作成日時の昇順なので末尾の頁にある。 */
async function showPostedMemo(id: number) {
  // 投稿前の件数から求める。その間に他の人の投稿で頁が増えていたら、増えた後の最終頁を見る
  await loadMemos(Math.floor(total.value / MEMO_PAGE_SIZE))
  if (!loadError.value && !memos.value.some(memo => memo.id === id) && currentPage.value < totalPages.value - 1) {
    await loadMemos(totalPages.value - 1)
  }
}

async function submitMemo() {
  const text = newMemoText.value.trim()
  if (!text) return
  submitting.value = true
  try {
    const created = await memoApi.createSharedMemo(props.scopeType, props.scopeId, props.todoId, {
      memo: text,
      quotedEntryId: quotedEntry.value?.id,
    })
    newMemoText.value = ''
    quotedEntry.value = null
    await showPostedMemo(created.data.id)
  } catch {
    notification.error(t('dialog.error'))
  } finally {
    submitting.value = false
  }
}

function startQuoteReply(entry: SharedMemoEntry) {
  quotedEntry.value = entry
}

function cancelQuote() {
  quotedEntry.value = null
}

function startEdit(entry: SharedMemoEntry) {
  editingId.value = entry.id
  editingText.value = entry.memo
}

function cancelEdit() {
  editingId.value = null
  editingText.value = ''
}

async function saveEdit() {
  if (savingEdit.value || editingId.value === null || !editingText.value.trim()) return
  savingEdit.value = true
  try {
    await memoApi.updateSharedMemo(
      props.scopeType,
      props.scopeId,
      props.todoId,
      editingId.value,
      { memo: editingText.value },
    )
    cancelEdit()
    await loadMemos(currentPage.value)
  } catch {
    notification.error(t('dialog.error'))
  } finally {
    savingEdit.value = false
  }
}

function requestDelete(id: number) {
  deletingId.value = id
}

function cancelDelete() {
  // 送信中は取り消せないので、確認を閉じて別のメモの確認と入れ替わらないようにする
  if (deleting.value) return
  deletingId.value = null
}

async function confirmDelete() {
  if (deleting.value || deletingId.value === null) return
  deleting.value = true
  try {
    await memoApi.deleteSharedMemo(
      props.scopeType,
      props.scopeId,
      props.todoId,
      deletingId.value,
    )
    deletingId.value = null
    await loadMemos(currentPage.value)
  } catch {
    notification.error(t('dialog.error'))
  } finally {
    deleting.value = false
  }
}

function formatDateTime(dateStr: string): string {
  return formatTodoPostedAt(dateStr, locale.value, userTimezone.value)
}

function goPage(page: number) {
  loadMemos(page)
}

onMounted(() => loadMemos())

// KeepAlive で隠れてから戻ったときは、書きかけを残したまま一覧だけ取り直す（初回の表示は onMounted が読み込む）
let hidden = false
onDeactivated(() => { hidden = true })
onActivated(() => {
  if (!hidden) return
  hidden = false
  void loadMemos(currentPage.value, { silent: !loading.value && !loadError.value })
})
</script>

<template>
  <div class="space-y-4">
    <h3 class="font-semibold text-surface-800 dark:text-surface-100">
      {{ t('todo.enhancement.shared_memo.title') }}
    </h3>

    <!-- メモ一覧 -->
    <div v-if="loading" class="space-y-3">
      <Skeleton v-for="i in 3" :key="i" height="4rem" />
    </div>

    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      show-retry
      testid="shared-memo-load-error"
      @retry="loadMemos(currentPage)"
    />

    <div v-else class="space-y-3">
      <div
        v-for="entry in memos"
        :key="entry.id"
        class="rounded-lg border border-surface-300 bg-surface-0 p-3 dark:border-surface-600 dark:bg-surface-800"
      >
        <!-- ヘッダー（ユーザー名 + 日時） -->
        <div class="mb-1 flex items-center justify-between gap-2">
          <span class="min-w-0 text-sm font-bold [overflow-wrap:anywhere] text-surface-800 dark:text-surface-100">
            {{ entry.userDisplayName }}
          </span>
          <span class="shrink-0 text-xs text-surface-400">{{ formatDateTime(entry.createdAt) }}</span>
        </div>

        <!-- 引用ボックス -->
        <div
          v-if="entry.quotedEntryId !== null && entry.quotedMemoPreview"
          class="mb-2 rounded border-l-4 border-surface-300 bg-surface-100 px-3 py-1.5 dark:border-surface-500 dark:bg-surface-700"
        >
          <p
            class="line-clamp-2 text-xs text-surface-500 [overflow-wrap:anywhere] dark:text-surface-400"
            data-testid="shared-memo-quote"
          >
            {{ entry.quotedMemoPreview }}
          </p>
        </div>

        <!-- 編集フォーム -->
        <div v-if="editingId === entry.id" class="mt-2 space-y-2">
          <textarea
            v-model="editingText"
            rows="3"
            :maxlength="MEMO_MAX_LENGTH"
            :readonly="savingEdit"
            data-testid="shared-memo-edit-input"
            class="w-full rounded-lg border border-surface-300 bg-surface-0 p-2 text-sm focus:outline-none focus:ring-2 focus:ring-primary dark:border-surface-600 dark:bg-surface-700"
          />
          <div class="flex gap-2">
            <button
              type="button"
              :disabled="savingEdit || !editingText.trim()"
              class="rounded-lg bg-primary px-3 py-1 text-xs text-white hover:bg-primary/90 disabled:cursor-not-allowed disabled:opacity-50"
              @click="saveEdit"
            >
              {{ t('button.save') }}
            </button>
            <button
              type="button"
              :disabled="savingEdit"
              class="rounded-lg border border-surface-300 px-3 py-1 text-xs text-surface-600 hover:bg-surface-100 disabled:cursor-not-allowed disabled:opacity-50 dark:border-surface-600 dark:text-surface-400"
              @click="cancelEdit"
            >
              {{ t('button.cancel') }}
            </button>
          </div>
        </div>

        <!-- 本文 -->
        <p
          v-else
          class="whitespace-pre-wrap text-sm [overflow-wrap:anywhere] text-surface-700 dark:text-surface-300"
        >
          {{ entry.memo }}
        </p>

        <!-- アクションボタン -->
        <div v-if="editingId !== entry.id" class="mt-2 flex gap-2">
          <button
            type="button"
            class="text-xs text-primary hover:underline"
            @click="startQuoteReply(entry)"
          >
            {{ t('todo.enhancement.shared_memo.quote_reply') }}
          </button>
          <button
            v-if="entry.ownMemo && entry.editable"
            type="button"
            :disabled="savingEdit"
            class="text-xs text-surface-500 hover:text-primary"
            @click="startEdit(entry)"
          >
            {{ t('button.edit') }}
          </button>
          <button
            v-if="entry.ownMemo"
            type="button"
            class="text-xs text-red-400 hover:text-red-600"
            @click="requestDelete(entry.id)"
          >
            {{ t('button.delete') }}
          </button>
        </div>
      </div>

      <div v-if="memos.length === 0" class="py-6 text-center text-sm text-surface-400">
        {{ t('todo.enhancement.shared_memo.no_data') }}
      </div>
    </div>

    <!-- ページネーション -->
    <div v-if="totalPages > 1 && !loadError" class="flex justify-center gap-2">
      <button
        v-for="page in totalPages"
        :key="page"
        type="button"
        class="h-8 w-8 rounded-full text-xs transition-colors"
        :class="page - 1 === currentPage
          ? 'bg-primary text-white'
          : 'border border-surface-300 text-surface-600 hover:bg-surface-100 dark:border-surface-600'"
        @click="goPage(page - 1)"
      >
        {{ page }}
      </button>
    </div>

    <!-- 投稿フォーム -->
    <div class="rounded-lg border border-surface-300 bg-surface-50 p-3 dark:border-surface-600 dark:bg-surface-800">
      <!-- 引用表示 -->
      <div
        v-if="quotedEntry"
        class="mb-2 flex items-start justify-between rounded border-l-4 border-primary bg-surface-100 px-3 py-1.5 dark:bg-surface-700"
      >
        <p
          class="min-w-0 text-xs text-surface-600 [overflow-wrap:anywhere] dark:text-surface-300"
          data-testid="shared-memo-quoting"
        >
          <span class="font-semibold">{{ quotedEntry.userDisplayName }}</span>:
          {{ quotedEntry.memo.slice(0, 80) }}{{ quotedEntry.memo.length > 80 ? '…' : '' }}
        </p>
        <button
          type="button"
          class="ml-2 shrink-0 text-surface-400 hover:text-surface-600"
          @click="cancelQuote"
        >
          <i class="pi pi-times text-xs" />
        </button>
      </div>

      <textarea
        v-model="newMemoText"
        rows="3"
        :maxlength="MEMO_MAX_LENGTH"
        data-testid="shared-memo-input"
        :placeholder="t('todo.enhancement.shared_memo.placeholder')"
        class="w-full resize-none rounded-lg border border-surface-300 bg-surface-0 p-2 text-sm focus:outline-none focus:ring-2 focus:ring-primary dark:border-surface-600 dark:bg-surface-700"
      />
      <div class="mt-2 flex justify-end">
        <button
          type="button"
          :disabled="submitting || !newMemoText.trim()"
          class="rounded-lg bg-primary px-4 py-1.5 text-sm text-white transition-colors hover:bg-primary/90 disabled:cursor-not-allowed disabled:opacity-50"
          @click="submitMemo"
        >
          {{ t('button.submit') }}
        </button>
      </div>
    </div>

    <!-- 削除確認モーダル -->
    <Teleport to="body">
      <div
        v-if="deletingId !== null"
        class="fixed inset-0 z-50 flex items-center justify-center bg-black/50 p-4"
        @click.self="cancelDelete"
      >
        <div class="w-full max-w-sm rounded-xl bg-surface-0 p-6 shadow-xl dark:bg-surface-800">
          <h3 class="mb-2 text-base font-semibold text-surface-800 dark:text-surface-100">
            {{ t('dialog.confirm_title') }}
          </h3>
          <p class="mb-5 text-sm text-surface-600 dark:text-surface-400">
            {{ t('dialog.confirm_delete') }}
          </p>
          <div class="flex justify-end gap-2">
            <button
              type="button"
              :disabled="deleting"
              class="rounded-lg border border-surface-300 px-4 py-2 text-sm text-surface-600 hover:bg-surface-100 disabled:cursor-not-allowed disabled:opacity-50 dark:border-surface-600 dark:text-surface-400"
              @click="cancelDelete"
            >
              {{ t('button.cancel') }}
            </button>
            <button
              type="button"
              :disabled="deleting"
              class="rounded-lg bg-red-500 px-4 py-2 text-sm text-white hover:bg-red-600 disabled:cursor-not-allowed disabled:opacity-50"
              @click="confirmDelete"
            >
              {{ t('button.delete') }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
