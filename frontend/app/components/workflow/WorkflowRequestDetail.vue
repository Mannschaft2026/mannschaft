<script setup lang="ts">
import type { WorkflowCommentResponse, WorkflowRequestResponse } from '~/types/workflow'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  requestId: number
}>()

const { t } = useI18n()
const workflowApi = useWorkflowApi()
const notification = useNotification()
const { statusLabel, statusSeverity, formatDateTime } = useWorkflowStatus()
const authStore = useAuthStore()

const request = ref<WorkflowRequestResponse | null>(null)
const comments = ref<WorkflowCommentResponse[]>([])
const loading = ref(true)
const submittingComment = ref(false)

const showDecideDialog = ref(false)
const decisionType = ref<'APPROVED' | 'REJECTED'>('APPROVED')
const submittingDecision = ref(false)

async function loadRequest() {
  loading.value = true
  try {
    const res = await workflowApi.getRequest(props.scopeType, props.scopeId, props.requestId)
    request.value = res.data
  } catch {
    notification.error(t('workflow.detail.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadComments() {
  try {
    const res = await workflowApi.listComments(props.requestId)
    comments.value = res.data
  } catch {
    comments.value = []
  }
}

async function onSubmitRequest() {
  if (!confirm(t('workflow.detail.submit_confirm'))) return
  try {
    await workflowApi.submitRequest(props.scopeType, props.scopeId, props.requestId)
    notification.success(t('workflow.detail.submitted'))
    await loadRequest()
  } catch {
    notification.error(t('workflow.detail.submit_failed'))
  }
}

async function onWithdraw() {
  if (!confirm(t('workflow.detail.withdraw_confirm'))) return
  try {
    await workflowApi.withdrawRequest(props.scopeType, props.scopeId, props.requestId)
    notification.success(t('workflow.detail.withdrawn'))
    await loadRequest()
  } catch {
    notification.error(t('workflow.detail.withdraw_failed'))
  }
}

function openDecide(type: 'APPROVED' | 'REJECTED') {
  decisionType.value = type
  showDecideDialog.value = true
}

async function submitDecision(comment: string, sealId: number | undefined) {
  submittingDecision.value = true
  try {
    await workflowApi.decideRequest(props.requestId, {
      decision: decisionType.value,
      comment: comment || undefined,
      sealId: sealId,
    })
    notification.success(decisionType.value === 'APPROVED' ? t('workflow.detail.approved') : t('workflow.detail.rejected'))
    showDecideDialog.value = false
    await loadRequest()
  } catch {
    notification.error(t('workflow.detail.process_failed'))
  } finally {
    submittingDecision.value = false
  }
}

async function addComment(body: string) {
  submittingComment.value = true
  try {
    await workflowApi.addComment(props.requestId, { body })
    notification.success(t('workflow.detail.comment_added'))
    await loadComments()
  } catch {
    notification.error(t('workflow.detail.comment_add_failed'))
  } finally {
    submittingComment.value = false
  }
}

async function deleteComment(commentId: number) {
  try {
    await workflowApi.deleteComment(props.requestId, commentId)
    notification.success(t('workflow.detail.comment_deleted'))
    await loadComments()
  } catch {
    notification.error(t('workflow.common.delete_failed'))
  }
}

onMounted(async () => {
  await loadRequest()
  await loadComments()
})
</script>

<template>
  <div>
    <div v-if="loading" class="flex items-center justify-center py-12">
      <LoadingBounce />
    </div>

    <div v-else-if="request">
      <!-- ヘッダー -->
      <div class="mb-6 flex items-start justify-between">
        <div>
          <h1 class="text-2xl font-bold">{{ request.title || $t('workflow.common.request_fallback', { id: request.id }) }}</h1>
          <div class="mt-2 flex items-center gap-3">
            <Tag :value="statusLabel(request.status)" :severity="statusSeverity(request.status)" />
            <span v-if="request.requestedAt" class="text-sm text-surface-500"
              >{{ $t('workflow.detail.requested_at', { date: formatDateTime(request.requestedAt) }) }}</span
            >
          </div>
        </div>
        <div class="flex gap-2">
          <Button
            v-if="request.status === 'DRAFT'"
            :label="$t('workflow.detail.submit')"
            icon="pi pi-send"
            severity="success"
            @click="onSubmitRequest"
          />
          <Button
            v-if="request.status === 'SUBMITTED'"
            :label="$t('workflow.detail.withdraw')"
            icon="pi pi-undo"
            severity="warn"
            outlined
            @click="onWithdraw"
          />
          <Button
            v-if="request.status === 'SUBMITTED'"
            :label="$t('workflow.common.approve')"
            icon="pi pi-check"
            severity="success"
            @click="openDecide('APPROVED')"
          />
          <Button
            v-if="request.status === 'SUBMITTED'"
            :label="$t('workflow.common.reject')"
            icon="pi pi-times"
            severity="danger"
            outlined
            @click="openDecide('REJECTED')"
          />
        </div>
      </div>

      <WorkflowApprovalSteps :steps="request.steps ?? []" />

      <!-- フィールド値 -->
      <Card v-if="request.fieldValues" class="mb-4">
        <template #title>{{ $t('workflow.detail.values') }}</template>
        <template #content>
          <pre class="overflow-auto rounded bg-surface-100 p-3 text-sm dark:bg-surface-800">{{
            request.fieldValues
          }}</pre>
        </template>
      </Card>

      <WorkflowCommentSection
        :comments="comments"
        :submitting="submittingComment"
        @add="addComment"
        @delete="deleteComment"
      />

      <WorkflowDecisionDialog
        v-model:visible="showDecideDialog"
        :decision-type="decisionType"
        :submitting="submittingDecision"
        :is-seal-required="request?.isSealRequired"
        :user-id="authStore.user?.id"
        @submit="submitDecision"
      />
    </div>
  </div>
</template>
