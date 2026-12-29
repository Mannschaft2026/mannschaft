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

// レスポンシブ: デスクトップ(>=768px)=2ペイン / モバイル=単一ペイン（一覧 ⇄ 会話）
const { isDesktop } = useIsDesktop()

const selectedChannel = ref<ChatChannelResponse | null>(null)
const showCreateDialog = ref(false)
const listRef = ref<{
  refresh: () => Promise<void>
  refreshAndSelect: (id: number) => void
  selectIfPresent: (channelId: number) => boolean
} | null>(null)

// モバイル単一ペインで「一覧を出すか空状態を出すか」を決めるための件数（一覧の @loaded で更新）。
// null は未取得。読み込み中に「チャンネルがありません」を出さないため、0件と区別する。
const mobileChannelCount = ref<number | null>(null)

/** 取得に失敗したときは件数が分からないので、前の表示のままにする（失敗は一覧が通知する） */
function onChannelListLoaded(count: number, failed = false) {
  if (failed) return
  mobileChannelCount.value = count
}

/** モバイル: 会話ビューから一覧ビューへ戻る。一覧は作り直されて読み直すので、件数も未取得に戻す */
function onBackToList() {
  selectedChannel.value = null
  mobileChannelCount.value = null
}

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

    <!--
      モバイルは単一ペインを画面幅いっぱいに描画する（チームのチャットと同じ。
      `w-screen + ml-[calc(50%-50vw)]` は親の左右余白の量に依存しないフルブリード）。
    -->
    <div
      class="flex h-[calc(100vh-12rem)] overflow-hidden border-2 border-surface-400 dark:border-surface-500"
      :class="isDesktop ? 'rounded-xl' : 'w-screen ml-[calc(50%_-_50vw)]'"
    >
      <!-- ===== デスクトップ: 2ペイン ===== -->
      <template v-if="isDesktop">
        <div class="w-64 shrink-0 border-r border-surface-200 dark:border-surface-700 bg-surface-50 dark:bg-surface-800">
          <ChatChannelList
            ref="listRef"
            :organization-id="orgSlug"
            :organization-numeric-id="organizationNumericId"
            @select="onSelectChannel"
            @create="showCreateDialog = true"
            @loaded="onChannelListLoaded"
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
      </template>

      <!-- ===== モバイル: 単一ペイン（一覧 ⇄ 会話） ===== -->
      <template v-else>
        <!-- 会話ビュー（チャンネル選択中） -->
        <div
          v-if="selectedChannel"
          class="flex min-w-0 flex-1 flex-col overflow-hidden bg-surface-0 dark:bg-surface-900"
        >
          <ChatMobileConversationHeader :channel="selectedChannel" @back="onBackToList" />
          <div class="min-h-0 flex-1 overflow-hidden">
            <ChatMessagePanel
              :channel="selectedChannel"
              :can-pin="isAdminOrDeputy"
              :can-delete="isAdmin"
              :organization-id="orgSlug"
              @channel-created="onChannelCreated"
            />
          </div>
        </div>

        <!-- 一覧ビュー（チャンネル未選択） -->
        <template v-else>
          <!-- 0件と分かるまでは一覧（読み込み中の表示を含む）を全幅で出す -->
          <aside
            v-show="mobileChannelCount !== 0"
            class="flex min-w-0 flex-1 flex-col bg-surface-50 dark:bg-surface-800"
          >
            <ChatChannelList
              ref="listRef"
              :organization-id="orgSlug"
              :organization-numeric-id="organizationNumericId"
              @select="onSelectChannel"
              @create="showCreateDialog = true"
              @loaded="onChannelListLoaded"
            />
          </aside>

          <!-- 0件の場合は一覧を出さず、作成導線つきの空状態を表示 -->
          <ChatMobileEmptyChannels
            v-show="mobileChannelCount === 0"
            @create="showCreateDialog = true"
          />
        </template>
      </template>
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
