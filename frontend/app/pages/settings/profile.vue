<script setup lang="ts">
definePageMeta({
  middleware: 'auth',
})

const api = useApi()
const notification = useNotification()
const { t } = useI18n()
const contactApi = useContactApi()
const { captureQuiet } = useErrorReport()
const { uploadAndCommit } = useProfileMediaApi()

const loading = ref(true)
const saving = ref(false)

const handle = ref('')
const handleAvailable = ref<boolean | null>(null)
const savingHandle = ref(false)
const currentHandle = ref<string | null>(null)

async function fetchHandle() {
  try {
    const result = await contactApi.getMyHandle()
    currentHandle.value = result.data.contactHandle
    handle.value = result.data.contactHandle ?? ''
  } catch (e) {
    captureQuiet(e, { context: 'ProfileSettings: ハンドル取得' })
  }
}

async function saveHandle() {
  if (!handle.value || handleAvailable.value === false) return
  savingHandle.value = true
  try {
    const result = await contactApi.updateMyHandle(handle.value)
    currentHandle.value = result.data.contactHandle
    syncUnsavedBaseline()
    notification.success(t('settings_pages.profile.handle_saved'))
  } catch (e) {
    captureQuiet(e, { context: 'ProfileSettings: ハンドル保存' })
    notification.error(t('settings_pages.profile.handle_error'))
  } finally {
    savingHandle.value = false
  }
}

const profile = ref({
  nickname: '',
  email: '',
  phoneNumber: '',
  avatarUrl: null as string | null,
})

/** サーバーに保存済みの値（離脱ガードのスナップショット元）。Issue #2857 */
const savedProfile = ref({ nickname: '', phoneNumber: '' })

/**
 * 未保存の変更がある状態での離脱に警告を出す（Issue #2857）。
 * アバターは即時アップロードで確定するため対象外。
 */
const { isDirty: hasUnsavedChanges, resetBaseline } = useUnsavedChangesGuard(
  () => ({
    nickname: profile.value.nickname,
    phoneNumber: profile.value.phoneNumber,
    handle: handle.value,
  }),
  {
    // 初期値はサーバーから非同期に取るため、スナップショットを張るまで dirty 判定を止める。
    // これにより「loading を下ろす順序」に依存せず、無入力で警告が出る窓が構造的に消える。
    deferInitialSnapshot: true,
    enabled: () => !loading.value,
  },
)

/** 保存済みの値でスナップショットを張り直す（初期読込後・保存成功後に呼ぶ） */
function syncUnsavedBaseline() {
  resetBaseline({
    nickname: savedProfile.value.nickname,
    phoneNumber: savedProfile.value.phoneNumber,
    handle: currentHandle.value ?? '',
  })
}

onMounted(async () => {
  try {
    const res = await api<{ data: typeof profile.value }>('/api/v1/users/me')
    profile.value = res.data
    savedProfile.value = { nickname: res.data.nickname, phoneNumber: res.data.phoneNumber }
  } catch {
    notification.error(t('settings.password.load_error'))
  }
  await fetchHandle()
  // スナップショットを張り終えるまで loading を下ろさない。
  // 先に下ろすと離脱ガードが有効化され、ハンドル取得の通信待ちの間だけ
  // 「空の baseline vs サーバー値」で無入力なのに dirty と判定されてしまう。
  syncUnsavedBaseline()
  loading.value = false
})

async function saveProfile() {
  saving.value = true
  try {
    await api('/api/v1/users/me', {
      method: 'PUT',
      body: {
        nickname: profile.value.nickname,
        phoneNumber: profile.value.phoneNumber,
      },
    })
    savedProfile.value = {
      nickname: profile.value.nickname,
      phoneNumber: profile.value.phoneNumber,
    }
    syncUnsavedBaseline()
    notification.success(t('settings.profile.toast.save_success'))
  } catch {
    notification.error(t('settings.profile.toast.save_error'))
  } finally {
    saving.value = false
  }
}

async function uploadAvatar(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return

  if (file.size > 5 * 1024 * 1024) {
    notification.error(t('settings.profile.toast.avatar_size_error'))
    return
  }

  try {
    const result = await uploadAndCommit('user', null, 'icon', file)
    profile.value.avatarUrl = result.url
    notification.success(t('settings.profile.toast.avatar_success'))
  } catch (e) {
    captureQuiet(e, { context: 'ProfileSettings: アバターアップロード' })
    notification.error(t('settings.profile.toast.avatar_error'))
  } finally {
    input.value = ''
  }
}
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <PageHeader :title="$t('settings_pages.profile.title')" />

    <!-- 未保存の変更がある間だけ表示する注意書き（Issue #2857） -->
    <Message v-if="hasUnsavedChanges" severity="warn" :closable="false" class="mb-4">
      <span class="font-medium">{{ $t('common.unsavedChanges.title') }}</span>
      <span class="ml-2">{{ $t('common.unsavedChanges.confirmLeave') }}</span>
    </Message>

    <PageLoading v-if="loading" />

    <div v-else class="fade-in space-y-8">
      <SectionCard :title="$t('settings.profile.section_title')">
        <div class="space-y-4">
          <div class="flex items-center gap-4">
            <div class="relative">
              <img
                v-if="profile.avatarUrl"
                :src="profile.avatarUrl"
                :alt="$t('settings.profile.avatar_alt')"
                class="h-20 w-20 rounded-full object-cover"
              >
              <div
                v-else
                class="flex h-20 w-20 items-center justify-center rounded-full bg-primary/10 text-2xl text-primary"
              >
                <i class="pi pi-user" />
              </div>
            </div>
            <div>
              <label class="cursor-pointer">
                <input type="file" accept="image/*" class="hidden" @change="uploadAvatar" >
                <Button
                  :label="$t('settings.profile.change_image')"
                  icon="pi pi-upload"
                  severity="secondary"
                  size="small"
                  as="span"
                />
              </label>
              <p class="mt-1 text-xs text-surface-500">{{ $t('settings.profile.image_hint') }}</p>
            </div>
          </div>

          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('settings.profile.display_name') }}</label>
            <InputText v-model="profile.nickname" class="w-full" />
          </div>

          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('label.email') }}</label>
            <InputText :model-value="profile.email" class="w-full" disabled />
            <p class="mt-1 text-xs text-surface-500">
              {{ $t('settings_pages.profile.email_note') }}
            </p>
          </div>

          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('settings.profile.phone_number') }}</label>
            <InputText v-model="profile.phoneNumber" class="w-full" placeholder="090-0000-0000" />
          </div>

          <div class="flex justify-end">
            <Button :label="$t('button.save')" icon="pi pi-check" :loading="saving" @click="saveProfile" />
          </div>
        </div>
      </SectionCard>

      <SectionCard :title="$t('settings_pages.profile.handle_section')">
        <div class="space-y-3">
          <p class="text-sm text-gray-500">
            {{ $t('settings_pages.profile.handle_description') }}
          </p>
          <UserHandleInput v-model="handle" @availability-change="handleAvailable = $event" />
          <div class="flex justify-end">
            <Button
              :label="$t('button.save')"
              icon="pi pi-check"
              :loading="savingHandle"
              :disabled="!handle || handleAvailable === false"
              @click="saveHandle"
            />
          </div>
        </div>
      </SectionCard>

      <SettingsPasswordChange />

      <SettingsAccountDelete />
    </div>
  </div>
</template>
