<script setup lang="ts">
/**
 * 確認通知の受信者本人の画面（F04.9 / CMP-261002-1602）。
 *
 * - GET /api/v1/me/confirmable-notifications/{id} で 1 件を読み、題名・本文・締切・スコープ・状態を出す
 * - 「確認する」は ACTIVE かつ未確認のときだけ出し、既存の POST .../{id}/confirm を呼ぶ
 * - 確認に成功したら、BE がベルの通知行を既読にするので、ベルのバッジ（badge:notifCount）を取り直して即時に反映する
 * - 確認した通知は受信箱の未読からも外れるので、受信箱のバッジの件数も取り直す（CMP-270101-0902）
 * - 受信者でない・除外・脱退・不存在（403/404）と不正な ID は区別せず同じ「見つかりません」にする（トーストなし）
 * - CANCELLED / EXPIRED は内容を出し、確認ボタンは出さない
 * - ログイン後の画面なので、データはブラウザ側で取得する（FRONTEND_CODING_CONVENTION §4a）
 */
import type { MyConfirmableNotification } from '~/types/confirmable'
import {
  canConfirmNotification,
  parseConfirmationId,
  resolveConfirmableActionLink,
} from '~/utils/confirmableReceiver'
import { getLoadErrorHttpStatus } from '~/utils/loadError'

definePageMeta({
  middleware: 'auth',
})

const { t } = useI18n()
const route = useRoute()
const { getMyNotification, confirmPersonalNotification } = useConfirmableNotificationApi()
const { getUnreadCount } = useNotificationApi()
const inboxStore = useInboxStore()
const { captureQuiet } = useErrorReport()
const { handleApiError } = useErrorHandler()
const notification = useNotification()
const { formatDateTime } = useDatetime()

type ViewState = 'loading' | 'loaded' | 'notFound' | 'error'

const state = ref<ViewState>('loading')
const detail = ref<MyConfirmableNotification | null>(null)
const loadError = ref<unknown>(null)
const confirming = ref(false)
const notifBadgeCount = useState<number>('badge:notifCount', () => 0)
/** 画面を離れた・別の ID へ移った後に届いた古い応答を捨てるための世代。 */
let generation = 0

const notificationId = computed(() => parseConfirmationId(route.params.id))

function isDenied(error: unknown): boolean {
  const status = getLoadErrorHttpStatus(error)
  return status === 403 || status === 404
}

/** 確認でベルの通知行が既読になるので、ベルのバッジを BE の件数に合わせる（失敗しても 60 秒ごとのポーリングで追いつく）。 */
async function refreshBellBadge() {
  try {
    const res = await getUnreadCount()
    notifBadgeCount.value = res.data.unreadCount
  }
  catch (error) {
    captureQuiet(error, { context: 'confirmations/[id]: 確認後のベルのバッジ更新' })
  }
}

/** 初回表示・再試行・確認失敗後の取り直しで同じ取得処理を通す。 */
async function load(options: { silent?: boolean } = {}) {
  const current = ++generation
  const id = notificationId.value
  if (id === null) {
    detail.value = null
    state.value = 'notFound'
    return
  }
  if (!options.silent) state.value = 'loading'
  try {
    const res = await getMyNotification(id)
    if (current !== generation) return
    detail.value = res.data
    state.value = 'loaded'
  }
  catch (error) {
    if (current !== generation) return
    detail.value = null
    if (isDenied(error)) {
      state.value = 'notFound'
      return
    }
    loadError.value = error
    state.value = 'error'
  }
}

async function onConfirm() {
  const id = notificationId.value
  if (id === null || !detail.value || confirming.value) return
  confirming.value = true
  try {
    await confirmPersonalNotification(id)
    detail.value = { ...detail.value, isConfirmed: true, confirmedAt: new Date().toISOString() }
    notification.success(t('confirmable.receiver.confirm_success'))
    void inboxStore.fetchSummary() // 失敗はストアが記録し、次のポーリングで追いつく
    await refreshBellBadge()
  }
  catch (error) {
    if (isDenied(error)) {
      // 脱退・除外などで受信者でなくなった（AC1-11）。存在の有無を示さず「見つかりません」にする。
      generation++
      detail.value = null
      state.value = 'notFound'
      return
    }
    handleApiError(error, 'confirmable-receiver:confirm')
    // 期限切れ・取り消しなどで状態が変わっている可能性があるので、最新を取り直す。
    await load({ silent: true })
  }
  finally {
    confirming.value = false
  }
}

const canConfirm = computed(() => detail.value !== null && canConfirmNotification(detail.value))
const actionLink = computed(() => resolveConfirmableActionLink(detail.value?.actionUrl))
const scopeLabel = computed(() => {
  const d = detail.value
  if (!d) return ''
  if (d.scopeName) return d.scopeName
  return d.scopeType === 'ORGANIZATION'
    ? t('confirmable.receiver.scope_organization')
    : t('confirmable.receiver.scope_team')
})
const statusLabel = computed(() => {
  const d = detail.value
  if (!d) return ''
  if (d.isConfirmed) return t('confirmable.already_confirmed')
  return d.status ? t(`confirmable.status.${d.status}`) : ''
})
const statusSeverity = computed(() => {
  const d = detail.value
  if (d?.isConfirmed) return 'success'
  if (d?.status === 'ACTIVE') return 'warn'
  return 'secondary'
})

onMounted(() => load())
watch(() => route.params.id, () => load())
onBeforeUnmount(() => {
  generation++
})
</script>

<template>
  <div class="mx-auto max-w-3xl px-4 py-6">
    <PageHeader :title="t('confirmable.receiver.page_title')" class="mb-6" />

    <PageLoading v-if="state === 'loading'" />

    <div v-else-if="state === 'notFound'" data-testid="confirmation-not-found">
      <DashboardEmptyState
        icon="pi pi-search"
        :message="t('confirmable.receiver.not_found')"
        :sub-message="t('confirmable.receiver.not_found_hint')"
      />
    </div>

    <DashboardErrorState
      v-else-if="state === 'error'"
      testid="confirmation-load-error"
      :error="loadError"
      :title="t('confirmable.receiver.load_error')"
      @retry="load()"
    />

    <SectionCard v-else-if="detail">
      <div class="flex flex-wrap items-center gap-2">
        <Tag :value="statusLabel" :severity="statusSeverity" data-testid="confirmation-status" />
        <Tag
          v-if="detail.priority && detail.priority !== 'NORMAL'"
          :value="t(`confirmable.priority.${detail.priority}`)"
          severity="danger"
        />
      </div>

      <h2 class="mt-3 text-xl font-semibold [overflow-wrap:break-word] [hyphens:auto]" data-testid="confirmation-title">
        {{ detail.title }}
      </h2>

      <dl class="mt-3 grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm">
        <dt class="text-surface-500">{{ t('confirmable.receiver.scope') }}</dt>
        <dd class="min-w-0 [overflow-wrap:break-word] [hyphens:auto]" data-testid="confirmation-scope">{{ scopeLabel }}</dd>
        <dt class="text-surface-500">{{ t('confirmable.deadline') }}</dt>
        <dd v-if="detail.deadlineAt" data-testid="confirmation-deadline">{{ formatDateTime(detail.deadlineAt) }}</dd>
        <dd v-else class="text-surface-400" data-testid="confirmation-deadline-none">{{ t('confirmable.receiver.deadline_none') }}</dd>
      </dl>

      <p
        v-if="detail.body"
        class="mt-4 whitespace-pre-wrap [overflow-wrap:break-word] [hyphens:auto] text-surface-700 dark:text-surface-200"
        data-testid="confirmation-body"
      >
        {{ detail.body }}
      </p>

      <div v-if="actionLink" class="mt-4">
        <NuxtLink
          v-if="actionLink.kind === 'internal'"
          :to="actionLink.to"
          class="inline-flex min-h-11 items-center gap-1 text-primary hover:underline"
          data-testid="confirmation-related-link"
        >
          <i class="pi pi-link" />{{ t('confirmable.receiver.related_link') }}
        </NuxtLink>
        <a
          v-else
          :href="actionLink.href"
          target="_blank"
          rel="noopener noreferrer"
          class="inline-flex min-h-11 items-center gap-1 text-primary hover:underline"
          data-testid="confirmation-related-link"
        >
          <i class="pi pi-external-link" />{{ t('confirmable.receiver.related_link') }}
        </a>
      </div>

      <div class="mt-6 border-t border-surface-200 pt-4 dark:border-surface-700">
        <Message v-if="detail.isConfirmed" severity="success" :closable="false" data-testid="confirmation-confirmed">
          {{ t('confirmable.receiver.confirmed_message', { at: formatDateTime(detail.confirmedAt) }) }}
        </Message>
        <Message v-else-if="detail.status === 'CANCELLED'" severity="secondary" :closable="false" data-testid="confirmation-cancelled">
          {{ t('confirmable.receiver.cancelled_message') }}
        </Message>
        <Message v-else-if="detail.status === 'EXPIRED'" severity="warn" :closable="false" data-testid="confirmation-expired">
          {{ t('confirmable.receiver.expired_message') }}
        </Message>
        <Message v-else-if="detail.status === 'COMPLETED'" severity="secondary" :closable="false" data-testid="confirmation-completed">
          {{ t('confirmable.receiver.completed_message') }}
        </Message>
        <Button
          v-if="canConfirm"
          :label="t('confirmable.confirm_button')"
          icon="pi pi-check"
          class="min-h-11"
          :loading="confirming"
          data-testid="confirmation-confirm-button"
          @click="onConfirm"
        />
      </div>
    </SectionCard>
  </div>
</template>
