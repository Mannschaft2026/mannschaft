<script setup lang="ts">
import type { ContactInvitePreviewResponse } from '~/types/contact'

definePageMeta({
  layout: 'default',
})

const route = useRoute()
const contactApi = useContactApi()
const authStore = useAuthStore()
const { captureQuiet } = useErrorReport()
const notification = useNotification()
const { t } = useI18n()
const { formatLongDate } = useDatetime()

const token = computed(() => route.params.token as string)
const preview = ref<ContactInvitePreviewResponse | null>(null)
const loading = ref(true)
const accepting = ref(false)
const accepted = ref(false)
const error = ref<'invalid' | 'expired' | null>(null)

async function fetchPreview() {
  loading.value = true
  try {
    const result = await contactApi.getInvitePreview(token.value)
    if (!result.data.isValid) {
      error.value = 'invalid'
    } else if (result.data.expiresAt && new Date(result.data.expiresAt) < new Date()) {
      error.value = 'expired'
    } else {
      preview.value = result.data
    }
  } catch (e) {
    captureQuiet(e, { context: 'ContactInvite: プレビュー取得' })
    error.value = 'invalid'
  } finally {
    loading.value = false
  }
}

async function acceptInvite() {
  if (!authStore.isAuthenticated) {
    await navigateTo(`/login?redirect=${encodeURIComponent(route.fullPath)}`)
    return
  }
  accepting.value = true
  try {
    await contactApi.acceptInvite(token.value)
    accepted.value = true
    notification.success(t('contact_pages.requests.added'))
  } catch (e) {
    captureQuiet(e, { context: 'ContactInvite: 招待承認' })
    notification.error(t('contact_pages.invite.add_failed'))
  } finally {
    accepting.value = false
  }
}

const expiryLabel = computed(() => {
  const expiresAt = preview.value?.expiresAt
  if (!expiresAt) return t('contact_pages.invite.no_expiry')
  return t('contact_pages.invite.expires', { date: formatLongDate(expiresAt) })
})

onMounted(fetchPreview)
</script>

<template>
  <div class="mx-auto max-w-sm px-4 py-16">
    <PageLoading v-if="loading" />

    <div v-else-if="error" class="rounded-xl border border-dashed border-gray-300 p-8 text-center">
      <i class="pi pi-exclamation-circle mb-3 text-5xl text-gray-300" />
      <h2 class="mb-1 text-lg font-semibold text-gray-700">
        {{ $t('contact_pages.invite.invalid_title') }}
      </h2>
      <p class="text-sm text-gray-500">
        {{
          error === 'expired'
            ? $t('contact_pages.invite.expired')
            : $t('contact_pages.invite.unusable')
        }}
      </p>
    </div>

    <template v-else-if="accepted">
      <div class="rounded-xl border border-green-200 bg-green-50 p-8 text-center">
        <i class="pi pi-check-circle mb-3 text-5xl text-green-500" />
        <h2 class="mb-1 text-lg font-semibold">{{ $t('contact_pages.requests.added') }}</h2>
        <p class="mb-4 text-sm text-gray-500">
          {{ $t('contact_pages.invite.added_detail', { name: preview?.issuer.fullName }) }}
        </p>
        <Button :label="$t('event.chatOpen')" icon="pi pi-comments" @click="navigateTo('/chat')" />
      </div>
    </template>

    <template v-else-if="preview">
      <div
        class="flex flex-col items-center gap-6 rounded-xl border border-surface-300 p-8 text-center"
      >
        <div>
          <div class="mb-1 text-sm text-gray-400">{{ $t('contact_pages.invite.heading') }}</div>
          <h2 class="text-xl font-bold">{{ preview.issuer.fullName }}</h2>
          <div v-if="preview.issuer.contactHandle" class="mt-0.5 text-sm text-gray-400">
            @{{ preview.issuer.contactHandle }}
          </div>
        </div>

        <div class="text-xs text-gray-400">
          <i class="pi pi-calendar mr-1" />
          {{ expiryLabel }}
        </div>

        <div class="w-full flex flex-col gap-2">
          <Button
            :label="
              authStore.isAuthenticated
                ? $t('contact_pages.invite.accept')
                : $t('contact_pages.invite.login_accept')
            "
            icon="pi pi-user-plus"
            class="w-full"
            :loading="accepting"
            @click="acceptInvite"
          />
          <p class="text-xs text-gray-400">
            {{ $t('contact_pages.invite.note', { name: preview.issuer.fullName }) }}
          </p>
        </div>
      </div>
    </template>
  </div>
</template>
