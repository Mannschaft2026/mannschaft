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
const { handleApiError } = useErrorHandler()
const { isAdminOrDeputy, loadPermissions } = useRoleAccess(props.scopeType, props.scopeId)

const request = ref<WorkflowRequestResponse | null>(null)
const comments = ref<WorkflowCommentResponse[]>([])
const loading = ref(true)
const submittingComment = ref(false)

const showDecideDialog = ref(false)
const decisionType = ref<'APPROVED' | 'REJECTED'>('APPROVED')
const submittingDecision = ref(false)
/** 提出・取下げの送信中。 */
const acting = ref(false)

const loadError = ref<unknown>(null)
const commentsError = ref<unknown>(null)

async function loadRequest() {
  loading.value = true
  loadError.value = null
  try {
    const res = await workflowApi.getRequest(props.scopeType, props.scopeId, props.requestId)
    request.value = res.data
  } catch (error) {
    loadError.value = error
    handleApiError(error, 'ワークフロー申請の取得', t('workflow.detail.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadComments() {
  commentsError.value = null
  try {
    const res = await workflowApi.listComments(props.requestId)
    comments.value = res.data
  } catch (error) {
    commentsError.value = error
    handleApiError(error, 'ワークフローコメントの取得')
  }
}

const myId = computed(() => authStore.user?.id)
/** 提出・取下げができる人（申請者本人か、このスコープの管理者）。 */
const isOwnerOrAdmin = computed(
  () => isAdminOrDeputy.value || (myId.value !== undefined && request.value?.requestedBy === myId.value),
)
const canSubmit = computed(() => request.value?.status === 'DRAFT' && isOwnerOrAdmin.value)
const canWithdraw = computed(
  () => (request.value?.status === 'PENDING' || request.value?.status === 'IN_PROGRESS') && isOwnerOrAdmin.value,
)
/** 承認・却下は、進行中の現在のステップの、まだ判断していない承認者だけ。 */
const canDecide = computed(() => {
  const current = request.value
  if (current?.status !== 'IN_PROGRESS') return false
  const step = current.steps.find((s) => s.stepOrder === current.currentStepOrder)
  return !!step?.approvers.some((a) => a.approverUserId === myId.value && a.decision === 'PENDING')
})

async function onSubmitRequest() {
  if (acting.value || !confirm(t('workflow.detail.submit_confirm'))) return
  acting.value = true
  try {
    await workflowApi.submitRequest(props.scopeType, props.scopeId, props.requestId)
    notification.success(t('workflow.detail.submitted'))
    await loadRequest()
  } catch (error) {
    handleApiError(error, 'ワークフロー申請の提出', t('workflow.detail.submit_failed'))
  } finally {
    acting.value = false
  }
}

async function onWithdraw() {
  if (acting.value || !confirm(t('workflow.detail.withdraw_confirm'))) return
  acting.value = true
  try {
    await workflowApi.withdrawRequest(props.scopeType, props.scopeId, props.requestId)
    notification.success(t('workflow.detail.withdrawn'))
    await loadRequest()
  } catch (error) {
    handleApiError(error, 'ワークフロー申請の取下げ', t('workflow.detail.withdraw_failed'))
  } finally {
    acting.value = false
  }
}

function openDecide(type: 'APPROVED' | 'REJECTED') {
  decisionType.value = type
  showDecideDialog.value = true
}

async function submitDecision(comment: string, sealId: number | undefined) {
  // 連打と、送信後に閉じるアニメーション中の再押下で二重に送らない
  if (submittingDecision.value || !showDecideDialog.value) return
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
  } catch (error) {
    handleApiError(error, 'ワークフロー申請の承認・却下', t('workflow.detail.process_failed'))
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
  } catch (error) {
    handleApiError(error, 'ワークフローコメントの追加', t('workflow.detail.comment_add_failed'))
  } finally {
    submittingComment.value = false
  }
}

async function deleteComment(commentId: number) {
  try {
    await workflowApi.deleteComment(props.requestId, commentId)
    notification.success(t('workflow.detail.comment_deleted'))
    await loadComments()
  } catch (error) {
    handleApiError(error, 'ワークフローコメントの削除', t('workflow.common.delete_failed'))
  }
}

onMounted(async () => {
  const permissions = await loadPermissions()
  if (!permissions.ok) handleApiError(permissions.error, '権限の取得')
  await loadRequest()
  await loadComments()
})
</script>

<template>
  <div>
    <div v-if="loading" class="flex items-center justify-center py-12">
      <LoadingBounce />
    </div>

    <DashboardErrorState v-else-if="loadError" :error="loadError" show-retry @retry="loadRequest" />

    <div v-else-if="request">
      <!-- ヘッダー -->
      <div class="mb-6 flex flex-wrap items-start justify-between gap-3">
        <div class="min-w-0 max-w-full">
          <h1 class="text-2xl font-bold [overflow-wrap:anywhere]">{{ request.title || $t('workflow.common.request_fallback', { id: request.id }) }}</h1>
          <div class="mt-2 flex flex-wrap items-center gap-3">
            <Tag :value="statusLabel(request.status)" :severity="statusSeverity(request.status)" />
            <span v-if="request.requestedAt" class="text-sm text-surface-500"
              >{{ $t('workflow.detail.requested_at', { date: formatDateTime(request.requestedAt) }) }}</span
            >
          </div>
        </div>
        <div class="flex flex-wrap gap-2">
          <Button
            v-if="canSubmit"
            :label="$t('workflow.detail.submit')"
            icon="pi pi-send"
            severity="success"
            :loading="acting"
            @click="onSubmitRequest"
          />
          <Button
            v-if="canWithdraw"
            :label="$t('workflow.detail.withdraw')"
            icon="pi pi-undo"
            severity="warn"
            outlined
            :loading="acting"
            @click="onWithdraw"
          />
          <Button
            v-if="canDecide"
            :label="$t('workflow.common.approve')"
            icon="pi pi-check"
            severity="success"
            @click="openDecide('APPROVED')"
          />
          <Button
            v-if="canDecide"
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
        :load-error="commentsError"
        @retry="loadComments"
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
