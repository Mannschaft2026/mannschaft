<script setup lang="ts">
import type { ContactResponse } from '~/types/contact'

const contactApi = useContactApi()
const { captureQuiet } = useErrorReport()
const notification = useNotification()
const { t } = useI18n()

const contacts = ref<ContactResponse[]>([])
const loading = ref(false)
const total = ref(0)
const searchQuery = ref('')

async function fetchContacts() {
  loading.value = true
  try {
    const result = await contactApi.listContacts({ q: searchQuery.value || undefined, limit: 50 })
    contacts.value = result.data
    // BE は meta を返さない（ページングなし）ので、無ければ件数を総数とする
    total.value = result.meta?.total ?? result.data.length
  } catch (e) {
    captureQuiet(e, { context: 'ContactList: 連絡先一覧取得' })
  } finally {
    loading.value = false
  }
}

async function removeContact(userId: number) {
  try {
    await contactApi.deleteContact(userId)
    contacts.value = contacts.value.filter((c) => c.user.id !== userId)
    total.value--
    notification.success(t('contact_pages.list.deleted'))
  } catch (e) {
    captureQuiet(e, { context: 'ContactList: 連絡先削除' })
    notification.error(t('contact_pages.list.delete_failed'))
  }
}

function openDm(userId: number) {
  navigateTo(`/chat?dm=${userId}`)
}

let searchTimer: ReturnType<typeof setTimeout> | null = null
watch(searchQuery, () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(fetchContacts, 300)
})

onMounted(fetchContacts)
</script>

<template>
  <div class="flex flex-col gap-3">
    <div class="flex flex-wrap items-center gap-2">
      <IconField class="min-w-44 flex-1">
        <InputIcon class="pi pi-search" />
        <InputText v-model="searchQuery" :placeholder="$t('contact_pages.list.search_placeholder')" class="w-full" />
      </IconField>
      <span class="shrink-0 text-sm text-gray-400">{{ $t('contact_pages.list.total', { count: total }, total) }}</span>
    </div>

    <PageLoading v-if="loading" />

    <div v-else-if="contacts.length === 0" class="py-8 text-center text-sm text-gray-400">
      <i class="pi pi-users mb-2 block text-3xl" />
      <p v-if="searchQuery">{{ $t('contact_pages.list.no_match', { query: searchQuery }) }}</p>
      <p v-else>{{ $t('contact_pages.list.empty') }}</p>
    </div>

    <div v-else class="flex flex-col">
      <ContactListItem
        v-for="contact in contacts"
        :key="contact.folderItemId"
        :contact="contact"
        @dm="openDm"
        @remove="removeContact"
      />
    </div>
  </div>
</template>
