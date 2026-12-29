<script setup lang="ts">
import type { BulletinCategory, BulletinPriority, BulletinScopeType } from '~/types/bulletin'

const visible = defineModel<boolean>('visible', { default: false })

const props = defineProps<{
  scopeType: BulletinScopeType
  /** TEAM/ORGANIZATION は数値ID、VILLAGE は UUID 文字列 */
  scopeId: string | number
}>()

const emit = defineEmits<{
  saved: []
}>()

const { createThread, getCategories } = useBulletinApi()
const { showSuccess, showError } = useNotification()
const { t } = useI18n()
// VILLAGE スコープはお知らせウィジェット非対応のため、TEAM/ORGANIZATION 時のみ有効な scopeId を渡す
const announceScopeId = typeof props.scopeId !== 'undefined' ? String(props.scopeId) : ''
const { createAnnouncement } = useAnnouncementFeed(
  props.scopeType as 'TEAM' | 'ORGANIZATION',
  announceScopeId,
)

/** お知らせウィジェット連携は TEAM/ORGANIZATION のみ（VILLAGE・大会スコープは非対応で不正な API を叩かない） */
const supportsAnnouncement = computed(() => props.scopeType === 'TEAM' || props.scopeType === 'ORGANIZATION')

const title = ref('')
const body = ref('')
const categoryId = ref<number | undefined>(undefined)
const priority = ref<BulletinPriority>('INFO')
const categories = ref<BulletinCategory[]>([])
const submitting = ref(false)
/** アップロード中フラグ（ファイルが存在する場合のみ true になる） */
const uploading = ref(false)
// お知らせウィジェットに表示するフラグ
const displayInAnnouncement = ref(false)

// 添付ファイル
const attachedFiles = ref<File[]>([])
const fileInputRef = ref<HTMLInputElement | null>(null)

// 下書き自動保存
const draftKey = computed(() => `bulletin-draft-${props.scopeType}-${props.scopeId}`)

function saveDraft() {
  localStorage.setItem(draftKey.value, JSON.stringify({
    title: title.value,
    body: body.value,
    categoryId: categoryId.value,
    priority: priority.value,
  }))
}

function restoreDraft() {
  const saved = localStorage.getItem(draftKey.value)
  if (!saved) return
  try {
    const draft = JSON.parse(saved)
    title.value = draft.title ?? ''
    body.value = draft.body ?? ''
    categoryId.value = draft.categoryId
    priority.value = draft.priority ?? 'INFO'
  } catch { /* ignore */ }
}

function clearDraft() {
  localStorage.removeItem(draftKey.value)
}

// title・body が変化したら下書き保存（200ms debounce）
watch([title, body, categoryId, priority], () => {
  if (!title.value && !body.value) return
  saveDraft()
})

function onFileChange(event: Event) {
  const input = event.target as HTMLInputElement
  if (!input.files) return
  const newFiles = Array.from(input.files)
  const remaining = 5 - attachedFiles.value.length
  // サイズ超過チェック（10MB）
  for (const file of newFiles.slice(0, remaining)) {
    if (file.size > 10 * 1024 * 1024) {
      showError(t('bulletin.attachment.sizeLimitExceeded', { name: file.name }))
      continue
    }
    attachedFiles.value.push(file)
  }
  if (newFiles.length > remaining) {
    showError(t('bulletin.attachment.limitExceeded'))
  }
  input.value = '' // リセット
}

function removeFile(index: number) {
  attachedFiles.value.splice(index, 1)
}

// 表示言語の切替に追従するよう computed にする
const priorityOptions = computed(() => [
  { label: t('bulletin.archive.priority.CRITICAL'), value: 'CRITICAL' },
  { label: t('bulletin.archive.priority.IMPORTANT'), value: 'IMPORTANT' },
  { label: t('bulletin.archive.priority.WARNING'), value: 'WARNING' },
  { label: t('bulletin.archive.priority.INFO'), value: 'INFO' },
  { label: t('bulletin.archive.priority.LOW'), value: 'LOW' },
])

async function loadCategories() {
  try {
    const res = await getCategories(props.scopeType, props.scopeId)
    categories.value = res.data
  } catch { /* silent */ }
}

async function onSubmit() {
  if (!title.value.trim() || !body.value.trim() || submitting.value) return
  submitting.value = true
  if (attachedFiles.value.length > 0) uploading.value = true
  try {
    // (1) スレッド作成 → threadId 取得 → (2) presign→R2直PUT→確定
    const { thread, uploadErrors } = await createThread(
      props.scopeType,
      props.scopeId,
      {
        title: title.value.trim(),
        body: body.value.trim(),
        categoryId: categoryId.value,
        priority: priority.value,
      },
      attachedFiles.value,
    )
    // アップロード失敗があれば1件ずつ通知（スレッド作成自体は成功）
    for (const name of uploadErrors) {
      showError(t('bulletin.attachment.uploadFailed', { name }))
    }
    // お知らせウィジェットに表示する場合、スレッド作成後に登録
    if (displayInAnnouncement.value && thread?.id) {
      await createAnnouncement({
        sourceType: 'BULLETIN_THREAD',
        sourceId: thread.id,
      }).catch(() => {
        // お知らせ登録失敗は投稿自体には影響しない（silent fail）
        showError(t('bulletin.form.announce_failed'))
      })
    }
    showSuccess(t('bulletin.form.created'))
    clearDraft()
    attachedFiles.value = []
    visible.value = false
    title.value = ''
    body.value = ''
    categoryId.value = undefined
    priority.value = 'INFO'
    displayInAnnouncement.value = false
    emit('saved')
  } catch {
    showError(t('bulletin.form.create_failed'))
  } finally {
    submitting.value = false
    uploading.value = false
  }
}

watch(visible, (v) => {
  if (v) {
    loadCategories()
    restoreDraft()
  }
})
</script>

<template>
  <Dialog v-model:visible="visible" :header="$t('bulletin.list.newThread')" modal class="w-full max-w-2xl">
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('bulletin.form.title') }}</label>
        <InputText v-model="title" class="w-full" :placeholder="$t('bulletin.form.title_placeholder')" />
      </div>
      <div class="flex gap-4">
        <div class="flex-1">
          <label class="mb-1 block text-sm font-medium">{{ $t('bulletin.list.category') }}</label>
          <Select v-model="categoryId" :options="categories" option-label="name" option-value="id" :placeholder="$t('bulletin.form.uncategorized')" class="w-full" />
        </div>
        <div class="flex-1">
          <label class="mb-1 block text-sm font-medium">{{ $t('bulletin.form.priority') }}</label>
          <Select v-model="priority" :options="priorityOptions" option-label="label" option-value="value" class="w-full" />
        </div>
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('bulletin.form.body') }}</label>
        <Textarea v-model="body" auto-resize rows="8" class="w-full" :placeholder="$t('bulletin.form.body_placeholder')" />
      </div>

      <!-- 添付ファイル -->
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('bulletin.attachment.label') }}</label>
        <div class="flex flex-col gap-2">
          <div v-for="(file, i) in attachedFiles" :key="i" class="flex items-center gap-2 rounded border border-surface-200 px-3 py-2 text-sm dark:border-surface-700">
            <i class="pi pi-file text-surface-400" />
            <span class="flex-1 truncate">{{ file.name }}</span>
            <span class="text-surface-400">{{ (file.size / 1024 / 1024).toFixed(1) }}MB</span>
            <Button icon="pi pi-times" text rounded severity="danger" size="small" :disabled="submitting" @click="removeFile(i)" />
          </div>
          <!-- アップロード進捗インジケーター -->
          <div v-if="uploading" class="flex items-center gap-2 text-sm text-surface-400">
            <i class="pi pi-spin pi-spinner" />
            <span>{{ $t('bulletin.attachment.uploading') }}</span>
          </div>
          <Button
            v-if="attachedFiles.length < 5 && !submitting"
            :label="$t('bulletin.attachment.addFile')"
            icon="pi pi-paperclip"
            text
            size="small"
            @click="fileInputRef?.click()"
          />
          <input
            ref="fileInputRef"
            type="file"
            multiple
            accept="image/*,.pdf,.doc,.docx,.xls,.xlsx,.ppt,.pptx"
            class="hidden"
            @change="onFileChange"
          >
        </div>
      </div>

      <!-- お知らせウィジェット表示フラグ（VILLAGE スコープでは非表示） -->
      <AnnouncementToggle v-if="supportsAnnouncement" v-model="displayInAnnouncement" />

      <!-- 下書き保存インジケーター -->
      <div v-if="title || body" class="text-right text-xs text-surface-400">
        <i class="pi pi-save" /> {{ $t('bulletin.form.draft_saving') }}
      </div>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button :label="$t('bulletin.form.submit')" :loading="submitting" :disabled="!title.trim() || !body.trim()" @click="onSubmit" />
    </template>
  </Dialog>
</template>
