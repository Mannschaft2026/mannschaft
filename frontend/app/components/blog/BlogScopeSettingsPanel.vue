<script setup lang="ts">
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'
import type { BlogScopeSettings, BlogSettingsScopeType } from '~/composables/useBlogScopeSettingsApi'

/**
 * チーム／組織のブログ設定（掲載申請の承認不要設定）の画面本体（CMP-261207-0833。F06.1 blog_scope_settings）。
 *
 * 取得・保存ともスコープ管理者（ADMIN、MANAGE_CONTENT の DEPUTY_ADMIN）だけが BE を通る。権限のない者・部外者は
 * BE が 403/404 を返すので、共通の「見つかりません」（useScopeNotFound）へ置き換える（URL 直打ちも同じ）。
 * 保存は取得した version を送り、他の管理者が先に変えていれば 409（CMS_009）→ 通知して読み直す。
 */
const props = defineProps<{
  scopeType: BlogSettingsScopeType
  scopeId: string
}>()

const { t } = useI18n()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { getBlogScopeSettings, updateBlogScopeSettings } = useBlogScopeSettingsApi()

const settings = ref<BlogScopeSettings | null>(null)
const publicationAutoApprove = ref(false)
const loading = ref(false)
const saving = ref(false)
const loadFailed = ref(false)

const dirty = computed(() =>
  settings.value !== null && publicationAutoApprove.value !== (settings.value.publicationAutoApprove === true),
)

function apply(res: BlogScopeSettings) {
  settings.value = res
  publicationAutoApprove.value = res.publicationAutoApprove === true
}

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    apply(await getBlogScopeSettings(props.scopeType, props.scopeId))
  }
  catch (e) {
    // 権限なし・部外者（403/404）は共通の「見つかりません」へ。トーストは出さない
    if (markIfDenied(e)) return
    loadFailed.value = true
    notification.error(t('blog.scopeSettings.loadError'))
  }
  finally {
    loading.value = false
  }
}

async function save() {
  if (!settings.value || saving.value) return
  saving.value = true
  try {
    apply(await updateBlogScopeSettings(props.scopeType, props.scopeId, {
      publicationAutoApprove: publicationAutoApprove.value,
      version: settings.value.version ?? 0,
    }))
    notification.success(t('blog.scopeSettings.saved'))
  }
  catch (e) {
    if (getLoadErrorHttpStatus(e) === 409 && getApiErrorCode(e) === 'CMS_009') {
      // 他の管理者が先に変えた。最新を読み直して利用者に選び直してもらう
      notification.warn(t('blog.scopeSettings.conflict'))
      await load()
      return
    }
    if (markIfDenied(e)) return
    notification.error(t('blog.scopeSettings.saveError'))
  }
  finally {
    saving.value = false
  }
}

watch(() => [props.scopeType, props.scopeId], () => {
  void load()
}, { immediate: true })
</script>

<template>
  <div data-testid="blog-scope-settings">
    <p class="mb-6 text-sm text-surface-500">
      {{ $t('blog.scopeSettings.description') }}
    </p>

    <div v-if="loading" class="flex justify-center p-8">
      <LoadingBounce />
    </div>

    <div
      v-else-if="settings"
      class="rounded-lg border border-surface-200 p-5 dark:border-surface-700"
    >
      <div class="flex items-start justify-between gap-4">
        <div class="min-w-0 flex-1">
          <label for="blog-publication-auto-approve" class="text-sm font-medium">
            {{ $t('blog.scopeSettings.autoApprove') }}
          </label>
          <p class="mt-1 text-xs text-surface-500">
            {{ $t('blog.scopeSettings.autoApproveHint') }}
          </p>
        </div>
        <ToggleSwitch
          v-model="publicationAutoApprove"
          input-id="blog-publication-auto-approve"
          class="shrink-0"
          data-testid="blog-publication-auto-approve-toggle"
          :disabled="saving"
        />
      </div>

      <div class="mt-6">
        <Button
          data-testid="blog-scope-settings-save-btn"
          :label="$t('button.save')"
          icon="pi pi-save"
          :loading="saving"
          :disabled="!dirty"
          @click="save"
        />
      </div>
    </div>

    <div v-else-if="loadFailed" class="text-sm text-surface-500" data-testid="blog-scope-settings-load-failed">
      <Button
        :label="$t('blog.scopeSettings.retry')"
        icon="pi pi-refresh"
        severity="secondary"
        size="small"
        @click="load"
      />
    </div>
  </div>
</template>
