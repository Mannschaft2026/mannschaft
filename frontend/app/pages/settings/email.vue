<script setup lang="ts">
definePageMeta({
  middleware: 'auth',
})

const notification = useNotification()
const { t } = useI18n()
const { getProfile, changeEmail } = useUserSettingsApi()

const loading = ref(true)
const submitting = ref(false)
const currentEmail = ref('')
const sent = ref(false)

const form = ref({
  newEmail: '',
  currentPassword: '',
})

onMounted(async () => {
  try {
    const res = await getProfile()
    currentEmail.value = res.data.email
  } catch {
    notification.error(t('settings.password.load_error'))
  } finally {
    loading.value = false
  }
})

const canSubmit = computed(() => {
  return (
    form.value.newEmail && form.value.currentPassword && form.value.newEmail !== currentEmail.value
  )
})

async function handleSubmit() {
  submitting.value = true
  try {
    await changeEmail({
      newEmail: form.value.newEmail,
      currentPassword: form.value.currentPassword,
    })
    sent.value = true
    notification.success(t('settings.email.toast.send_success'))
  } catch {
    notification.error(t('settings.email.toast.send_error'))
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <PageHeader :title="$t('settings.email.section_title')" />

    <PageLoading v-if="loading" />

    <SectionCard v-else class="fade-in">
      <template v-if="!sent">
        <div class="space-y-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('settings.email.current_email') }}</label>
            <InputText :model-value="currentEmail" class="w-full" disabled />
          </div>

          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('settings.email.new_email') }}</label>
            <InputText
              v-model="form.newEmail"
              type="email"
              class="w-full"
              placeholder="new@example.com"
            />
          </div>

          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('settings.email.current_password') }}</label>
            <Password
              v-model="form.currentPassword"
              :feedback="false"
              toggle-mask
              class="w-full"
              input-class="w-full"
            />
          </div>

          <div class="flex justify-end">
            <Button
              :label="$t('settings.email.send_confirmation')"
              icon="pi pi-envelope"
              :loading="submitting"
              :disabled="!canSubmit"
              @click="handleSubmit"
            />
          </div>
        </div>
      </template>

      <template v-else>
        <div class="py-8 text-center">
          <i class="pi pi-check-circle mb-4 text-5xl text-green-500" />
          <h2 class="mb-2 text-lg font-semibold">{{ $t('settings.email.sent_title') }}</h2>
          <p class="text-sm text-surface-500">
            {{ $t('settings_pages.email.sent_description', { email: form.newEmail }) }}
          </p>
        </div>
      </template>
    </SectionCard>
  </div>
</template>
