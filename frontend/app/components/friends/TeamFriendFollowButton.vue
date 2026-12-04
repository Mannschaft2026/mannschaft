<script setup lang="ts">
import type { FollowTeamSuccess, FriendFollowOperation } from '~/types/friends'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

defineOptions({ inheritAttrs: false })
const attrs = useAttrs()
const props = defineProps<{
  teamId: string
  targetTeamSlug: string
  comment?: string
  disabled?: boolean
  refreshAfterClose?: (teamId: string) => void
}>()

const emit = defineEmits<{
  busy: [value: boolean]
  forbidden: []
  refresh: []
  followed: [response: FollowTeamSuccess]
  alreadyFollowing: []
  retryScheduled: [seconds: number]
}>()

const { t } = useI18n()
const { issueFollowOperation, follow, unfollow } = useFriendTeamsApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()

const MAX_RETRY = 3
const submitting = ref(false)
const retryCountdown = ref(0)
const manualRefresh = ref(false)
const activeOperation = shallowRef<{
  teamId: string
  targetTeamSlug: string
  comment?: string
  issued: FriendFollowOperation
} | null>(null)
let retryCount = 0
let disposed = false
let retryTimer: ReturnType<typeof setInterval> | null = null

function stopCountdown() {
  if (retryTimer !== null) clearInterval(retryTimer)
  retryTimer = null
  retryCountdown.value = 0
}

function scheduleRetry(seconds: number) {
  retryCountdown.value = Math.max(1, seconds)
  emit('retryScheduled', retryCountdown.value)
  retryTimer = setInterval(() => {
    if (retryCountdown.value > 1) {
      retryCountdown.value -= 1
    }
    else {
      void execute(true)
    }
  }, 1000)
}

function reportFailure(error: unknown) {
  const status = getLoadErrorHttpStatus(error)
  const code = getApiErrorCode(error)
  if (status === 409 && code === 'SOCIAL_102') {
    activeOperation.value = null
    notification.info(t('friends.messages.already_following'))
    emit('alreadyFollowing')
  }
  else if (status === 403) {
    activeOperation.value = null
    handleApiError(error)
    emit('forbidden')
  }
  else if (status === 404 && code === 'SOCIAL_104') {
    activeOperation.value = null
    notification.error(t('friends.errors.target_unavailable'))
  }
  else {
    const expired = status === 409 && code === 'SOCIAL_114'
    const conflict = status === 409 && code === 'SOCIAL_108'
    // 通信断やサーバーエラーでは確定の有無が分からず、明示取消に操作IDを保持する。
    const outcomeUnknown = status === undefined || status >= 500
    if (!conflict && !outcomeUnknown) activeOperation.value = null
    if (expired || conflict || activeOperation.value) {
      manualRefresh.value = true
      emit('refresh')
    }
    if (expired || conflict) notification.error(t(`error.${code}`))
    else handleApiError(error)
  }
}

async function execute(retrying = false) {
  if (disposed || submitting.value || (!retrying && (activeOperation.value !== null || props.disabled))) return
  submitting.value = true
  stopCountdown()
  manualRefresh.value = false
  try {
    if (!retrying) {
      retryCount = 0
      const { teamId, targetTeamSlug, comment } = props
      const issued = await issueFollowOperation(teamId, { targetTeamSlug })
      if (disposed) return
      activeOperation.value = { teamId, targetTeamSlug, comment, issued }
    }
    const operation = activeOperation.value
    if (!operation) return
    const { teamId, targetTeamSlug, comment, issued } = operation
    const response = await follow(teamId, { targetTeamSlug, comment, operationId: issued.operationId })
    if (disposed) {
      if (response.retryAfterSeconds == null) props.refreshAfterClose?.(teamId)
      return
    }

    if (response.retryAfterSeconds != null) {
      if (retryCount >= MAX_RETRY) {
        manualRefresh.value = true
        notification.info(t('friends.request.pending'))
      }
      else {
        retryCount += 1
        scheduleRetry(response.retryAfterSeconds)
      }
      return
    }

    activeOperation.value = null
    notification.success(t(response.mutual ? 'friends.messages.follow_mutual_success' : 'friends.messages.follow_success'))
    emit('followed', response)
  }
  catch (error) {
    if (!disposed) reportFailure(error)
  }
  finally {
    if (!disposed) submitting.value = false
  }
}

async function cancelOperation() {
  const operation = activeOperation.value
  if (disposed || submitting.value || !operation) return
  submitting.value = true
  stopCountdown()
  manualRefresh.value = false
  try {
    await unfollow(operation.teamId, operation.issued.targetTeamId, {
      pastForwardHandling: 'KEEP',
      operationId: operation.issued.operationId,
    })
    if (disposed) {
      props.refreshAfterClose?.(operation.teamId)
      return
    }
    activeOperation.value = null
    notification.success(t('friends.request.operation_cancelled'))
    emit('refresh')
  }
  catch (error) {
    if (!disposed) reportFailure(error)
  }
  finally {
    if (!disposed) submitting.value = false
  }
}

const buttonLabel = computed(() => retryCountdown.value > 0
  ? t('friends.messages.follow_retry', { seconds: retryCountdown.value })
  : t('friends.actions.follow'))
const isBusy = computed(() => submitting.value || activeOperation.value !== null)
watch(isBusy, value => emit('busy', value), { flush: 'sync' })

onBeforeUnmount(() => {
  disposed = true
  stopCountdown()
})
</script>

<template>
  <span class="inline-flex flex-wrap items-center gap-2">
    <Button
      v-bind="attrs"
      :label="buttonLabel"
      :loading="submitting"
      :disabled="disabled || isBusy"
      icon="pi pi-user-plus"
      @click="execute()"
    />
    <Button
      v-if="activeOperation && (retryCountdown > 0 || manualRefresh)"
      :label="t('friends.request.cancel_operation')"
      :disabled="submitting"
      severity="secondary"
      outlined
      class="min-h-11"
      data-testid="friend-request-cancel-operation"
      @click="cancelOperation"
    />
    <Button
      v-if="manualRefresh"
      :label="t('friends.request.refresh')"
      icon="pi pi-refresh"
      class="min-h-11"
      data-testid="friend-request-manual-refresh"
      @click="emit('refresh')"
    />
  </span>
</template>
