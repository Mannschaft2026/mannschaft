<script setup lang="ts">
import type { WorkflowCommentResponse } from '~/types/workflow'

defineProps<{
  comments: WorkflowCommentResponse[]
  submitting: boolean
}>()

const emit = defineEmits<{
  add: [body: string]
  delete: [commentId: number]
}>()

const { t } = useI18n()
const { formatDateTime } = useWorkflowStatus()

const newComment = ref('')

function onAdd() {
  if (!newComment.value.trim()) return
  emit('add', newComment.value.trim())
  newComment.value = ''
}

function onDelete(commentId: number) {
  if (!confirm(t('workflow.comment.delete_confirm'))) return
  emit('delete', commentId)
}
</script>

<template>
  <Card>
    <template #title>{{ $t('workflow.comment.heading', { count: comments.length }) }}</template>
    <template #content>
      <div class="space-y-3">
        <div v-for="comment in comments" :key="comment.id" class="rounded-lg border p-3">
          <div class="flex items-center justify-between">
            <span class="text-sm font-medium">{{ $t('workflow.comment.user', { id: comment.userId }) }}</span>
            <div class="flex items-center gap-2">
              <span class="text-xs text-surface-500">{{
                formatDateTime(comment.createdAt)
              }}</span>
              <Button
                icon="pi pi-trash"
                text
                rounded
                size="small"
                severity="danger"
                @click="onDelete(comment.id)"
              />
            </div>
          </div>
          <p class="mt-1 whitespace-pre-wrap text-sm">{{ comment.body }}</p>
        </div>
      </div>

      <div class="mt-4 flex gap-2">
        <InputText
          v-model="newComment"
          class="flex-1"
          :placeholder="$t('workflow.comment.placeholder')"
          @keyup.enter="onAdd"
        />
        <Button
          :label="$t('workflow.comment.send')"
          icon="pi pi-send"
          :loading="submitting"
          :disabled="!newComment.trim()"
          @click="onAdd"
        />
      </div>
    </template>
  </Card>
</template>
