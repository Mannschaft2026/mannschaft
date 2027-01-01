<script setup lang="ts">
import type { HandleSearchResult } from '~/types/contact'

defineProps<{
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  added: []
}>()

const contactApi = useContactApi()
const { captureQuiet } = useErrorReport()
const notification = useNotification()
const { t } = useI18n()

const handle = ref('')
const searching = ref(false)
const sending = ref(false)
const result = ref<HandleSearchResult | null>(null)
const notFound = ref(false)
const message = ref('')

let searchTimer: ReturnType<typeof setTimeout> | null = null

async function search() {
  const trimmed = handle.value.trim().replace(/^@/, '')
  if (!trimmed || trimmed.length < 3) {
    result.value = null
    notFound.value = false
    return
  }
  searching.value = true
  notFound.value = false
  result.value = null
  try {
    const res = await contactApi.searchByHandle(trimmed)
    // BE は見つからないとき 200 で { found:false, fullName:null, ... } を返す
    if (res.data?.found) {
      result.value = res.data
    } else {
      notFound.value = true
    }
  } catch (e) {
    captureQuiet(e, { context: 'ContactSearchDialog: ハンドル検索' })
    notFound.value = true
  } finally {
    searching.value = false
  }
}

watch(handle, () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(search, 500)
})

async function sendRequest() {
  if (!result.value) return
  sending.value = true
  try {
    await contactApi.sendRequest({
      targetUserId: result.value.userId,
      message: message.value || undefined,
      sourceType: 'HANDLE_SEARCH',
    })
    notification.success(t('contact_pages.requests.send_success'))
    emit('update:visible', false)
    emit('added')
  } catch (e) {
    captureQuiet(e, { context: 'ContactSearchDialog: 申請送信' })
    notification.error(t('contact_pages.requests.send_failed'))
  } finally {
    sending.value = false
  }
}

function onHide() {
  handle.value = ''
  result.value = null
  notFound.value = false
  message.value = ''
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="$t('contact_pages.search.title')"
    :style="{ width: 'min(400px, calc(100vw - 2rem))' }"
    modal
    @update:visible="emit('update:visible', $event)"
    @hide="onHide"
  >
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('contact_pages.search.label') }}</label>
        <div class="relative flex items-center">
          <span class="pointer-events-none absolute left-3 text-gray-400">@</span>
          <InputText v-model="handle" class="w-full pl-7" placeholder="handle_name" autofocus />
          <i v-if="searching" class="pi pi-spin pi-spinner absolute right-3 text-gray-400" />
        </div>
      </div>

      <div
        v-if="notFound"
        class="rounded-lg border border-dashed border-gray-200 p-4 text-center text-sm text-gray-400"
      >
        {{ $t('contact_handle_search.not_found') }}
      </div>

      <template v-if="result">
        <div class="flex items-center gap-3 rounded-lg border border-surface-300 p-3">
          <Avatar
            :image="result.avatarUrl ?? undefined"
            :label="result.avatarUrl ? undefined : result.fullName.charAt(0)"
            shape="circle"
          />
          <div class="min-w-0 flex-1">
            <div class="font-medium">{{ result.fullName }}</div>
            <div class="text-xs text-gray-400">@{{ result.contactHandle }}</div>
          </div>
          <Tag
            v-if="result.isContact"
            :value="$t('contact_pages.search.contact_tag')"
            severity="success"
          />
          <Tag
            v-else-if="result.hasPendingRequest"
            :value="$t('contact_pages.requests.pending')"
            severity="info"
          />
        </div>

        <template v-if="!result.isContact && !result.hasPendingRequest">
          <div>
            <label class="mb-1 block text-sm font-medium">{{
              $t('contact_pages.search.message_label')
            }}</label>
            <Textarea
              v-model="message"
              rows="2"
              maxlength="200"
              :placeholder="$t('contact_pages.search.message_placeholder')"
              class="w-full"
              auto-resize
            />
            <small class="text-gray-400">{{ message.length }}/200</small>
          </div>
          <div v-if="result.contactApprovalRequired" class="text-xs text-gray-400">
            <i class="pi pi-info-circle mr-1" />{{ $t('contact_pages.search.approval_note') }}
          </div>
          <Button
            :label="$t('contact_pages.search.add')"
            icon="pi pi-user-plus"
            class="w-full"
            :loading="sending"
            @click="sendRequest"
          />
        </template>
      </template>
    </div>
  </Dialog>
</template>
