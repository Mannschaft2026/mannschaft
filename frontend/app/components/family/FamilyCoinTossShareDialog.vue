<script setup lang="ts">
import type { ChatChannelResponse } from '~/types/chat'
import { resolveChannelDisplayName } from '~/utils/chat/channelDisplayName'
import { parseApiError } from '~/utils/apiError'

const props = defineProps<{
  teamSlug: string
  /** チームの数値 ID。ページのアクセスゲートが取得した値を渡す（coin-toss は親シェル外のルート） */
  teamId?: number
  /** 共有するコイントスの ID */
  tossId: number
}>()

const emit = defineEmits<{
  close: []
  /** 共有できた */
  shared: [channelId: number]
  /** 既に共有されていた（投稿先は分からない） */
  alreadyShared: []
}>()

const { t } = useI18n()
const { getChannels } = useChatApi()
const { shareToChat } = useCoinTossApi()
const { showError, showSuccess, showWarn } = useNotification()
const errorReport = useErrorReport()

const channels = ref<ChatChannelResponse[]>([])
const status = ref<'loading' | 'ready' | 'error'>('loading')
const channelId = ref<number | null>(null)
const sending = ref(false)
let seq = 0

async function loadChannels() {
  const teamId = props.teamId
  const current = ++seq
  status.value = 'loading'
  channelId.value = null
  if (teamId === undefined) {
    // 待っても値は届かないので、読み込み中のままにせず失敗として示す
    errorReport.captureQuiet(new Error('team numericId is missing'), { context: 'coin-toss-share-channels' })
    status.value = 'error'
    return
  }
  try {
    // BE の一覧は本人が参加している全スコープを返すので、このチームの投稿できる部屋に絞る
    const res = await getChannels({ teamId })
    if (current !== seq) return
    channels.value = res.data.filter(
      (ch) =>
        ch.identity.teamId === teamId
        && (ch.identity.channelType === 'TEAM_PUBLIC' || ch.identity.channelType === 'TEAM_PRIVATE')
        && !ch.settings.isArchived
        && !ch.settings.isInquiryChannel,
    )
    if (channels.value.length === 1) channelId.value = channels.value[0]!.id
    status.value = 'ready'
  } catch (error) {
    if (current !== seq) return
    errorReport.captureQuiet(error, { context: 'coin-toss-share-channels' })
    status.value = 'error'
  }
}

loadChannels()

async function submit() {
  const target = channelId.value
  if (sending.value || target === null) return
  sending.value = true
  try {
    await shareToChat(props.teamSlug, props.tossId, target)
    showSuccess(t('familyTeam.coin_toss.share_succeeded'))
    emit('shared', target)
  } catch (error) {
    const { status: httpStatus, code } = parseApiError(error)
    errorReport.captureQuiet(error, { context: 'coin-toss-share' })
    if (httpStatus === 409 && code === 'FAMILY_009') {
      showWarn(t('familyTeam.coin_toss.share_already'))
      emit('alreadyShared')
    } else if (httpStatus === 404 && code === 'FAMILY_034') {
      showWarn(t('familyTeam.coin_toss.share_channel_not_found'))
      await loadChannels()
    } else {
      showError(t('familyTeam.coin_toss.share_failed'))
    }
  } finally {
    sending.value = false
  }
}

function close() {
  if (!sending.value) emit('close')
}
</script>

<template>
  <Dialog
    :visible="true"
    :header="$t('familyTeam.coin_toss.share_dialog_title')"
    :closable="!sending"
    modal
    class="w-full max-w-md"
    @update:visible="close"
  >
    <p v-if="status === 'loading'" class="text-sm text-surface-500" data-testid="coin-share-loading">
      {{ $t('familyTeam.coin_toss.share_channels_loading') }}
    </p>
    <div v-else-if="status === 'error'" class="flex flex-wrap items-center gap-2" data-testid="coin-share-error">
      <span class="text-sm text-red-600 dark:text-red-400">{{ $t('familyTeam.coin_toss.share_channels_load_failed') }}</span>
      <Button
        :label="$t('familyTeam.common.retry')"
        icon="pi pi-refresh"
        text
        class="!min-h-11"
        data-testid="coin-share-retry"
        @click="loadChannels"
      />
    </div>
    <div v-else-if="channels.length === 0" data-testid="coin-share-empty">
      <p class="text-sm text-surface-500">{{ $t('familyTeam.coin_toss.share_no_channel') }}</p>
      <NuxtLink :to="`/teams/${teamSlug}/chat`" class="inline-flex min-h-11 items-center text-sm text-primary underline">
        {{ $t('familyTeam.coin_toss.share_open_chat') }}
      </NuxtLink>
    </div>
    <fieldset v-else class="flex flex-col gap-1">
      <legend class="mb-1 text-sm font-medium">{{ $t('familyTeam.coin_toss.share_channel_label') }}</legend>
      <label
        v-for="ch in channels"
        :key="ch.id"
        class="flex min-h-11 cursor-pointer items-center gap-2"
      >
        <input v-model="channelId" type="radio" name="coin-share-channel" :value="ch.id" :disabled="sending">
        <span class="min-w-0 break-words text-sm" data-testid="coin-share-channel">{{ resolveChannelDisplayName(ch, $t('chat.unnamedChannel')) }}</span>
      </label>
    </fieldset>
    <template #footer>
      <Button :label="$t('button.cancel')" text :disabled="sending" @click="close" />
      <Button
        :label="$t('familyTeam.coin_toss.share_submit')"
        :loading="sending"
        :disabled="status !== 'ready' || channelId === null"
        data-testid="coin-share-submit"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
