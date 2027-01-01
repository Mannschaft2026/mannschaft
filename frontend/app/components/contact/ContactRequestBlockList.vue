<script setup lang="ts">
import type { ContactRequestBlockResponse } from '~/types/contact'

const contactApi = useContactApi()
const { captureQuiet } = useErrorReport()
const notification = useNotification()
const { t } = useI18n()
const { formatDate } = useDatetime()

const blocks = ref<ContactRequestBlockResponse[]>([])
const loading = ref(false)

async function fetchBlocks() {
  loading.value = true
  try {
    const result = await contactApi.listRequestBlocks()
    blocks.value = result.data
  } catch (e) {
    captureQuiet(e, { context: 'ContactRequestBlockList: 一覧取得' })
  } finally {
    loading.value = false
  }
}

async function remove(blockedUserId: number) {
  try {
    await contactApi.removeRequestBlock(blockedUserId)
    blocks.value = blocks.value.filter((b) => b.blockedUser.id !== blockedUserId)
    notification.success(t('contact_pages.blocks.removed'))
  } catch (e) {
    captureQuiet(e, { context: 'ContactRequestBlockList: 拒否解除' })
    notification.error(t('contact_pages.blocks.remove_failed'))
  }
}

function formatBlockDate(iso: string): string {
  return formatDate(iso)
}

onMounted(fetchBlocks)
</script>

<template>
  <div class="flex flex-col gap-3">
    <p class="text-sm text-surface-500">
      {{ $t('contact_pages.blocks.description') }}
    </p>

    <PageLoading v-if="loading" />

    <DashboardEmptyState v-else-if="blocks.length === 0" :message="$t('contact_pages.blocks.empty')" />

    <div v-else class="flex flex-col gap-2">
      <div
        v-for="block in blocks"
        :key="block.id"
        class="flex items-center gap-3 rounded-lg border border-surface-300 p-3"
      >
        <Avatar
          :image="block.blockedUser.avatarUrl ?? undefined"
          :label="block.blockedUser.avatarUrl ? undefined : block.blockedUser.fullName.charAt(0)"
          shape="circle"
        />
        <div class="min-w-0 flex-1">
          <div class="font-medium">{{ block.blockedUser.fullName }}</div>
          <div v-if="block.blockedUser.contactHandle" class="text-xs text-surface-400">
            @{{ block.blockedUser.contactHandle }}
          </div>
          <div class="text-xs text-surface-400">{{ $t('contact_pages.blocks.set_on', { date: formatBlockDate(block.createdAt) }) }}</div>
        </div>
        <Button
          :label="$t('contact_pages.blocks.remove')"
          size="small"
          severity="secondary"
          outlined
          @click="remove(block.blockedUser.id)"
        />
      </div>
    </div>
  </div>
</template>
