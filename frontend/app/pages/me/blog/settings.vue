<script setup lang="ts">
definePageMeta({ middleware: 'auth' })

interface BlogSettings {
  displayName: string | null
  bio: string | null
  avatarUrl: string | null
  theme: string | null
}

interface SelfReviewSettings {
  enabled: boolean
  reviewHours: number
}

const { t } = useI18n()
const { getMyBlogSettings, updateMyBlogSettings } = useBlogApi()
const { handleError } = useErrorHandler()
const { success } = useNotification()

const settings = ref<BlogSettings>({
  displayName: null,
  bio: null,
  avatarUrl: null,
  theme: null,
})
const selfReview = ref<SelfReviewSettings>({ enabled: false, reviewHours: 24 })
const loading = ref(true)
const saving = ref(false)

async function loadSettings() {
  loading.value = true
  try {
    const res = await getMyBlogSettings()
    settings.value = { ...res.data }
  } catch (error) {
    handleError(error)
  } finally {
    loading.value = false
  }
}

async function save() {
  saving.value = true
  try {
    await updateMyBlogSettings(settings.value)
    success(t('blog.scopeSettings.saved'))
  } catch (error) {
    handleError(error)
  } finally {
    saving.value = false
  }
}

onMounted(() => loadSettings())
</script>

<template>
  <div class="mx-auto max-w-2xl px-4 py-8">
    <PageHeader :title="$t('blog.post.settings')" back-to="/blog" />

    <PageLoading v-if="loading" />

    <template v-else>
      <SectionCard class="mb-6">
        <template #title>{{ $t('blog.post.profileSettings') }}</template>

        <div class="space-y-4">
          <!-- 表示名 -->
          <div class="flex flex-col gap-1">
            <label class="text-sm font-medium text-surface-700 dark:text-surface-300">
              {{ $t('blog_pages.settings.display_name') }}
            </label>
            <InputText
              v-model="settings.displayName"
              class="w-full"
              :placeholder="$t('blog_pages.settings.display_name_placeholder')"
            />
          </div>

          <!-- 自己紹介 -->
          <div class="flex flex-col gap-1">
            <label class="text-sm font-medium text-surface-700 dark:text-surface-300">
              {{ $t('blog_pages.settings.bio') }}
            </label>
            <Textarea
              v-model="settings.bio"
              class="w-full"
              rows="3"
              :placeholder="$t('blog_pages.settings.bio_placeholder')"
            />
          </div>

          <!-- アバターURL -->
          <div class="flex flex-col gap-1">
            <label class="text-sm font-medium text-surface-700 dark:text-surface-300">
              {{ $t('blog_pages.settings.avatar_url') }}
            </label>
            <InputText
              v-model="settings.avatarUrl"
              class="w-full"
              placeholder="https://..."
            />
            <img
              v-if="settings.avatarUrl"
              :src="settings.avatarUrl"
              :alt="$t('blog_pages.settings.avatar_preview')"
              class="mt-2 h-16 w-16 rounded-full object-cover"
            >
          </div>
        </div>
      </SectionCard>

      <!-- セルフレビュー設定 -->
      <SectionCard class="mb-6">
        <template #title>{{ $t('blog.post.selfReview') }}</template>

        <p class="mb-4 text-sm text-surface-500">
          {{ $t('blog.post.selfReviewDesc') }}
        </p>

        <div class="space-y-4">
          <div class="flex items-center justify-between">
            <label class="text-sm font-medium text-surface-700 dark:text-surface-300">
              {{ $t('blog_pages.settings.self_review_enable') }}
            </label>
            <ToggleSwitch v-model="selfReview.enabled" />
          </div>

          <div v-if="selfReview.enabled" class="flex flex-col gap-1">
            <label class="text-sm font-medium text-surface-700 dark:text-surface-300">
              {{ $t('blog_pages.settings.review_hours') }}
            </label>
            <InputNumber
              v-model="selfReview.reviewHours"
              :min="1"
              :max="168"
              class="w-full"
              :suffix="` ${$t('blog_pages.settings.hours_unit')}`"
            />
            <p class="text-xs text-surface-400">
              {{ $t('blog_pages.settings.review_hours_note') }}
            </p>
          </div>
        </div>
      </SectionCard>

      <!-- 保存ボタン -->
      <div class="flex justify-end">
        <Button
          :label="$t('blog.post.saveSettings')"
          icon="pi pi-save"
          :loading="saving"
          @click="save"
        />
      </div>
    </template>
  </div>
</template>
