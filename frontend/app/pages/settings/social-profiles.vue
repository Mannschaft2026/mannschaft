<script setup lang="ts">
import type { SocialProfile, CreateSocialProfileRequest, FollowListVisibility } from '~/types/social-profile'

definePageMeta({ middleware: 'auth' })

const socialApi = useSocialProfileApi()
const notification = useNotification()
const { t } = useI18n()

const profiles = ref<SocialProfile[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingProfile = ref<SocialProfile | null>(null)
const followListVisibility = ref<FollowListVisibility>('PUBLIC')
const savingVisibility = ref(false)

const form = ref<CreateSocialProfileRequest>({ handle: '', displayName: '', bio: '' })

const visibilityOptions = computed(() => [
  { label: t('label.visibilityPublic'), value: 'PUBLIC' as FollowListVisibility },
  { label: t('label.visibilityFriendsOnly'), value: 'FRIENDS_ONLY' as FollowListVisibility },
  { label: t('label.visibilityPrivate'), value: 'PRIVATE' as FollowListVisibility },
])

async function loadProfiles() {
  loading.value = true
  try {
    const profile = await socialApi.getMyProfile()
    profiles.value = profile ? [profile] : []
  } catch {
    notification.error(t('settings_pages.social_profiles.load_error'))
  } finally {
    loading.value = false
  }
}

async function loadFollowListVisibility() {
  try {
    followListVisibility.value = await socialApi.getFollowListVisibility()
  } catch {
    // 取得失敗時はデフォルト値のまま
  }
}

async function onVisibilityChange() {
  savingVisibility.value = true
  try {
    await socialApi.updateFollowListVisibility(followListVisibility.value)
    notification.success(t('settings_pages.social_profiles.visibility_saved'))
  } catch {
    notification.error(t('settings_pages.social_profiles.visibility_error'))
  } finally {
    savingVisibility.value = false
  }
}

function openCreate() {
  editingProfile.value = null
  form.value = { handle: '', displayName: '', bio: '' }
  showDialog.value = true
}

function openEdit(profile: SocialProfile) {
  editingProfile.value = profile
  form.value = { handle: profile.handle, displayName: profile.displayName, bio: profile.bio ?? '' }
  showDialog.value = true
}

async function save() {
  try {
    if (editingProfile.value) {
      await socialApi.updateMyProfile(form.value)
      notification.success(t('settings.social_profile.toast.update_success'))
    } else {
      await socialApi.create(form.value)
      notification.success(t('settings.social_profile.toast.create_success'))
    }
    showDialog.value = false
    await loadProfiles()
  } catch {
    notification.error(t('settings.social_profile.toast.save_error'))
  }
}

async function handleDelete(_id: number) {
  try {
    await socialApi.deleteMyProfile()
    notification.success(t('settings.social_profile.toast.delete_success'))
    await loadProfiles()
  } catch {
    notification.error(t('settings.social_profile.toast.delete_error'))
  }
}

onMounted(async () => {
  await Promise.all([loadProfiles(), loadFollowListVisibility()])
})
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader :title="$t('settings.social_profile.section_title')" />
      <Button v-if="profiles.length < 3" :label="$t('settings.social_profile.create_button')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <p class="mb-4 text-sm text-surface-500">
      {{ $t('settings.social_profile.count_description', { count: profiles.length }) }}
    </p>

    <!-- フォロー一覧公開設定 -->
    <SectionCard :title="$t('label.followListVisibility')" class="mb-6">
      <div class="space-y-3">
        <p class="text-sm text-surface-500">
          {{ $t('settings_pages.social_profiles.visibility_description') }}
        </p>
        <Select
          v-model="followListVisibility"
          :options="visibilityOptions"
          option-label="label"
          option-value="value"
          class="w-full"
          :loading="savingVisibility"
          @change="onVisibilityChange"
        />
      </div>
    </SectionCard>

    <PageLoading v-if="loading" />

    <div v-else class="fade-in space-y-4">
      <SocialProfileCard
        v-for="profile in profiles"
        :key="profile.id"
        :profile="profile"
        :show-actions="true"
        @edit="openEdit"
        @delete="handleDelete"
      />
      <DashboardEmptyState v-if="profiles.length === 0" icon="pi-user-plus" :message="$t('settings.social_profile.no_profiles')" />
    </div>

    <Dialog
      v-model:visible="showDialog"
      :header="editingProfile ? $t('settings.social_profile.dialog_title_edit') : $t('settings.social_profile.dialog_title_create')"
      :modal="true"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('settings.social_profile.handle_label') }}</label>
          <InputText
            v-model="form.handle"
            class="w-full"
            placeholder="my_handle"
            :disabled="!!editingProfile"
          />
          <p class="mt-1 text-xs text-surface-500">{{ $t('settings.social_profile.handle_hint') }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('settings.social_profile.display_name_label') }}</label>
          <InputText v-model="form.displayName" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('settings.social_profile.bio_label') }}</label>
          <Textarea v-model="form.bio" class="w-full" rows="3" :maxlength="300" />
          <p class="mt-1 text-right text-xs text-surface-400">{{ form.bio?.length ?? 0 }}/300</p>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
        <Button
          :label="editingProfile ? $t('settings.social_profile.update_button') : $t('settings.social_profile.create_submit_button')"
          icon="pi pi-check"
          :disabled="!form.handle || !form.displayName"
          @click="save"
        />
      </template>
    </Dialog>
  </div>
</template>
