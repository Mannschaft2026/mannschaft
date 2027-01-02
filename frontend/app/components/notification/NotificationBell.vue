<script setup lang="ts">
import { useChatUnreadSync } from '~/composables/chat/useChatUnreadSync'
import { getAuthSessionContext } from '~/composables/authSessionContext'

const { getUnreadCount } = useNotificationApi()
const { getChannels } = useChatApi()
const api = useApi()
const router = useRouter()
const popover = ref()

interface Mention {
  id: number
  isRead: boolean
}

const notifCount = useState('badge:notifCount', () => 0)
const chatCount = ref(0)
const mentionCount = ref(0)
const authStore = useAuthStore()
const session = getAuthSessionContext(authStore)
let generation = 0
let chatGeneration = 0
let disposed = false

const totalCount = computed(() => notifCount.value + chatCount.value + mentionCount.value)

/**
 * useApi() の onResponseError が投げる「認証フロー起源」のエラーかどうかを判定する。
 *
 * useApi.ts の 401 ハンドラは、refresh_token が無効な本物のセッション失効を検出すると
 * 自律的に authStore.logout({ reason: 'session_expired' }) を実行し `/login` へ誘導した上で
 * Error('token_refresh_failed') / Error('not_authenticated') を投げる。この 2 つは
 * 「握りつぶすと症状を隠すことになる」認証エラーなので、ここでは飲み込まず再送出し
 * useApi 側の処理（＝既に実行済みのログイン誘導）を阻害しない。
 *
 * 一方 Error('token_refresh_transient')（回線が遅いだけの一時的失敗。ログアウトはしていない）
 * や、その他のネットワークエラー・5xx（useApi() がトースト集約・エラー報告済み）は
 * 通知ベルの件数取得としては非クリティカルなので静かに無視する。
 */
function isAuthFlowFailure(error: unknown): boolean {
  return (
    error instanceof Error &&
    (error.message === 'token_refresh_failed' || error.message === 'not_authenticated')
  )
}

watch(
  () => authStore.user?.id ?? null,
  () => {
    ++generation
    ++chatGeneration
    notifCount.value = 0
    chatCount.value = 0
    mentionCount.value = 0
  },
  { flush: 'sync' },
)

/** 未読更新通知ではチャットだけを再取得し、通知・メンションの取得を増幅しない。 */
async function fetchChatCount(current: () => boolean = () => true) {
  const request = ++chatGeneration
  const snapshot = session.capture()
  const response = await getChannels()
  if (disposed || request !== chatGeneration || !session.current(snapshot) || !current()) return
  chatCount.value = response.data.reduce((sum, ch) => sum + (ch.viewer?.unreadCount ?? 0), 0)
}

async function refreshChatCount(current: () => boolean): Promise<void> {
  try {
    await fetchChatCount(current)
  } catch (error: unknown) {
    if (isAuthFlowFailure(error)) throw error
  }
}

async function fetchCounts() {
  const request = ++generation
  const snapshot = session.capture()
  const isCurrent = () => !disposed && request === generation && session.current(snapshot)
  // バッジ件数取得（60 秒ポーリング）。3 種は独立しており、1 つが失敗しても
  // 他の件数は表示すべきなので allSettled で個別に処理する。
  // ただし認証エラー（isAuthFlowFailure）は握りつぶさない（症状を隠さない）。
  await Promise.allSettled([
    getUnreadCount()
      .then((r) => {
        if (!isCurrent()) return
        notifCount.value = r.data.unreadCount
      })
      .catch((error: unknown) => {
        if (isAuthFlowFailure(error)) throw error
      }),
    refreshChatCount(() => true),
    api<{ data: Mention[] }>('/api/v1/mentions')
      .then((r) => {
        if (!isCurrent()) return
        mentionCount.value = r.data.filter((m: Mention) => !m.isRead).length
      })
      .catch((error: unknown) => {
        if (isAuthFlowFailure(error)) throw error
      }),
  ])
}

useChatUnreadSync(refreshChatCount)

function onPopoverShow() {
  fetchCounts()
}

function navigate(to: string) {
  popover.value?.hide()
  router.push(to)
}

let timer: ReturnType<typeof setInterval>
onMounted(() => {
  fetchCounts()
  timer = setInterval(() => fetchCounts(), 60000)
})
onUnmounted(() => {
  disposed = true
  clearInterval(timer)
})

defineExpose({ refresh: fetchCounts })
</script>

<template>
  <div class="relative">
    <Button
      v-tooltip.bottom="$t('notification.bell.notification')"
      :aria-label="$t('notification.bell.notification')"
      class="min-h-11 min-w-11"
      icon="pi pi-bell"
      text
      rounded
      severity="secondary"
      @click="popover?.toggle($event)"
    />
    <Badge
      v-if="totalCount > 0"
      :value="totalCount > 99 ? '99+' : totalCount"
      severity="danger"
      class="absolute -right-1 -top-1 pointer-events-none shadow-md ring-2 ring-white dark:ring-surface-900 !min-w-[1.1rem] !h-[1.1rem] !text-[0.6rem]"
    />

    <Popover ref="popover" @show="onPopoverShow">
      <div class="flex flex-col gap-1 py-1" style="min-width: 200px">
        <!-- 通知 -->
        <button class="notif-row" @click="navigate('/notifications')">
          <span class="notif-icon bg-amber-50 text-amber-500"
            ><i class="pi pi-bell text-xs"
          /></span>
          <span class="flex-1 text-left text-sm">{{ $t('notification.bell.notification') }}</span>
          <Badge v-if="notifCount > 0" :value="notifCount" severity="danger" />
          <span v-else class="text-xs text-surface-400">{{ $t('notification.bell.none') }}</span>
        </button>

        <!-- チャット -->
        <button class="notif-row" @click="navigate('/chat')">
          <span class="notif-icon bg-green-50 text-green-500"
            ><i class="pi pi-comment text-xs"
          /></span>
          <span class="flex-1 text-left text-sm">{{ $t('notification.bell.chat') }}</span>
          <Badge v-if="chatCount > 0" :value="chatCount" severity="danger" />
          <span v-else class="text-xs text-surface-400">{{ $t('notification.bell.none') }}</span>
        </button>

        <!-- メンション -->
        <button class="notif-row" @click="navigate('/notifications?tab=mention')">
          <span class="notif-icon bg-blue-50 text-blue-500"><i class="pi pi-at text-xs" /></span>
          <span class="flex-1 text-left text-sm">{{ $t('notification.bell.mention') }}</span>
          <Badge v-if="mentionCount > 0" :value="mentionCount" severity="danger" />
          <span v-else class="text-xs text-surface-400">{{ $t('notification.bell.none') }}</span>
        </button>
      </div>
    </Popover>
  </div>
</template>

<style scoped>
.notif-row {
  display: flex;
  align-items: center;
  gap: 0.625rem;
  padding: 0.5rem 0.75rem;
  border-radius: 0.5rem;
  transition: background 0.15s;
  cursor: pointer;
  background: transparent;
  border: none;
  width: 100%;
}
.notif-row:hover {
  background: var(--p-surface-100);
}
.notif-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1.75rem;
  height: 1.75rem;
  border-radius: 50%;
  flex-shrink: 0;
}
</style>
