<script setup lang="ts">
import type { ChatChannelResponse } from '~/types/chat'
import { useChatCreatedChannel } from '~/composables/chat/useChatCreatedChannel'
import { useChatOpenCreatedChannel } from '~/composables/chat/useChatOpenCreatedChannel'

definePageMeta({
  middleware: 'auth',
})

const route = useRoute()
const orgSlug = String(route.params.slug)
const { isAdmin, isAdminOrDeputy, loadPermissions } = useRoleAccess('organization', orgSlug)
// 親シェル（pages/organizations/[slug].vue）が取得済みの組織。数値 ID はここから使う（詳細 API を取り直さない）。
const { org: shellOrg } = useOrgShellContext()
const organizationNumericId = computed(() => shellOrg.value?.numericId)

const selectedChannel = ref<ChatChannelResponse | null>(null)
const showCreateDialog = ref(false)
const listRef = ref<{
  refresh: () => Promise<void>
  refreshAndSelect: (id: number) => void
  selectIfPresent: (channelId: number) => boolean
} | null>(null)

function onSelectChannel(ch: ChatChannelResponse) {
  selectedChannel.value = ch
}

function onCreated() {
  listRef.value?.refresh()
}

/** 作成ダイアログが開始した DM・作成した Zimmer を右ペインに開く（CMP-261105-1507） */
const { openCreatedChannel } = useChatOpenCreatedChannel(listRef, (ch) => {
  selectedChannel.value = ch
})

const { resolveCreatedChannel } = useChatCreatedChannel()

/**
 * 作成系の応答（viewer を持たない）をそのまま表示中にせず、詳細 API で取り直してから表示する
 * （作成者が OWNER として操作できるように。CMP-261105-1507）。取り直しの失敗は通知される。
 */
async function onChannelCreated(ch: ChatChannelResponse) {
  await listRef.value?.refreshAndSelect(ch.id)
  const detail = await resolveCreatedChannel(ch)
  if (detail) selectedChannel.value = detail
}

onMounted(() => loadPermissions())
</script>

<template>
  <div>
    <div class="mb-4">
      <PageHeader :title="$t('orgSidebar.chat')" />
    </div>

    <div class="flex h-[calc(100vh-12rem)] overflow-hidden rounded-xl border-2 border-surface-400 dark:border-surface-500">
      <div class="w-64 shrink-0 border-r border-surface-200 dark:border-surface-700 bg-surface-50 dark:bg-surface-800">
        <ChatChannelList
          ref="listRef"
          :organization-id="orgSlug"
          :organization-numeric-id="organizationNumericId"
          @select="onSelectChannel"
          @create="showCreateDialog = true"
        />
      </div>

      <div class="flex-1 bg-surface-0 dark:bg-surface-900">
        <ChatMessagePanel
          v-if="selectedChannel"
          :channel="selectedChannel"
          :can-pin="isAdminOrDeputy"
          :can-delete="isAdmin"
          :organization-id="orgSlug"
          @channel-created="onChannelCreated"
        />
        <DashboardEmptyState v-else icon="pi pi-comments" :message="$t('teamChat.selectChannel')" />
      </div>
    </div>

    <ChatCreateDialog
      v-model:visible="showCreateDialog"
      :organization-id="orgSlug"
      @created="onCreated"
      @open-dm="openCreatedChannel"
      @open-channel="openCreatedChannel"
    />
  </div>
</template>
