<script setup lang="ts">
// F02.9 お気に入り クイック編集ダイアログ（設計書 §5.3 B案）
// entityType に応じてフォームと保存先 API を切り替える。
// - TEAM / ORGANIZATION: 正準slugで詳細取得し、取得時versionと名称をPATCHする。
// - BLOG_AUTHOR:  PATCH /api/v1/social/profiles/me（useSocialProfileApi.updateMyProfile）
//   ※ ブログ著者プロフィールは社会プロファイル(SocialProfile)上で displayName/bio を保持するため
// - KB_PAGE:      フォーム表示せず即座に編集モード遷移（API 呼び出しなし）
// - VILLAGE:      F17.1 未実装のため保存ボタン disabled スタブ
import { ref, computed, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { navigateTo } from '#app'
import type { UserFavoriteItem } from '~/types/favorite'
import { useFavoriteNameEdit } from '~/composables/favorites/useFavoriteNameEdit'

interface Props {
  modelValue: UserFavoriteItem | null
}
const props = defineProps<Props>()
const emit = defineEmits<{
  'update:modelValue': [value: UserFavoriteItem | null]
  saved: []
}>()

const { t } = useI18n()
const { updateMyProfile: updateSocialProfile } = useSocialProfileApi()
const notification = useNotification()

const isOpen = computed({
  get: () => props.modelValue !== null,
  set: (v: boolean) => {
    if (!v) emit('update:modelValue', null)
  },
})

// === フォーム状態 ===
// TEAM / ORGANIZATION
const formName = ref('')
// BLOG_AUTHOR
const formDisplayName = ref('')
const formBio = ref('')
const nameEdit = useFavoriteNameEdit(formName)
const { ready: nameReady, error: nameLoadError } = nameEdit

const isSaving = ref(false)
const errorMessage = ref<string | null>(null)

// 必須項目バリデーション
const isValid = computed(() => {
  const item = props.modelValue
  if (!item) return false
  switch (item.entityType) {
    case 'TEAM':
    case 'ORGANIZATION':
      return nameReady.value && formName.value.trim().length > 0
    case 'BLOG_AUTHOR':
      return formDisplayName.value.trim().length > 0
    case 'VILLAGE':
      return false // F17.1 まで保存不可
    case 'KB_PAGE':
      return false // フォーム経由で保存することはない（mounted で navigateTo 済み）
    default:
      return false
  }
})

// 編集対象が変わったら値をプリフィル。KB_PAGE はその場で編集モードへ遷移してダイアログを閉じる。
watch(
  () => props.modelValue,
  (item) => {
    void nameEdit.load(item)
    if (!item) return
    formName.value = item.entity.name ?? ''
    formDisplayName.value = item.entity.name ?? ''
    formBio.value = item.entity.description ?? ''
    errorMessage.value = null

    if (item.entityType === 'KB_PAGE') {
      const url = item.entity.pageUrl ?? ''
      if (url) {
        const sep = url.includes('?') ? '&' : '?'
        navigateTo(`${url}${sep}mode=edit`)
      }
      emit('update:modelValue', null)
    }
  },
  { immediate: true, flush: 'sync' },
)

async function handleSave() {
  const item = props.modelValue
  if (!item || !isValid.value || isSaving.value) return
  isSaving.value = true
  errorMessage.value = null
  try {
    if ((await saveByType(item)) === false || props.modelValue !== item) return
    notification.success(t('favorites.addSuccess'))
    emit('saved')
    emit('update:modelValue', null)
  } catch (e: unknown) {
    errorMessage.value = e instanceof Error ? e.message : t('favorites.saveError')
  } finally {
    isSaving.value = false
  }
}

async function saveByType(item: UserFavoriteItem) {
  switch (item.entityType) {
    case 'TEAM':
    case 'ORGANIZATION':
      return nameEdit.save(item)
    case 'BLOG_AUTHOR': {
      // 自分の SocialProfile を更新する。handle は変更しない（既存値の維持はバックエンド側 PATCH 仕様に委ねる）。
      await updateSocialProfile({
        displayName: formDisplayName.value.trim(),
        bio: formBio.value || undefined,
      })
      return
    }
    case 'VILLAGE':
      // F17.1 未実装。設計書 §5.3 B案。
      throw new Error(t('personal_pages.favorite_edit.village_unsupported'))
    case 'KB_PAGE':
      // KB_PAGE は watch 内で navigateTo 済み。ここに到達することはない。
      return
  }
}

function close() {
  emit('update:modelValue', null)
}
</script>

<template>
  <div
    v-if="isOpen"
    class="fixed inset-0 z-50 flex items-center justify-center bg-black/50"
    role="dialog"
    aria-modal="true"
    @click.self="close"
  >
    <div class="w-full max-w-md rounded-lg bg-white p-6 shadow-xl dark:bg-gray-800">
      <h2 class="mb-4 text-lg font-bold text-gray-900 dark:text-gray-100">
        {{ t('favorites.quickEditTitle') }}
      </h2>

      <div
        v-if="errorMessage || nameLoadError"
        class="mb-4 rounded bg-red-100 p-2 text-sm text-red-700 dark:bg-red-900 dark:text-red-200"
        role="alert"
      >
        {{ errorMessage || nameLoadError }}
      </div>

      <!-- TEAM -->
      <template v-if="modelValue?.entityType === 'TEAM'">
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium"
            >{{ t('entity_create.name') }} <span class="text-red-500">*</span></span
          >
          <input
            v-model="formName"
            :disabled="!nameReady"
            type="text"
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
            required
          />
        </label>
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium">{{ t('entity_create.description') }}</span>
          <textarea
            :value="modelValue.entity.description ?? ''"
            readonly
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
            rows="3"
          />
        </label>
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium">{{ t('personal_pages.favorite_edit.icon_url') }}</span>
          <input
            :value="modelValue.entity.iconUrl ?? ''"
            readonly
            type="text"
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
          />
        </label>
      </template>

      <!-- ORGANIZATION -->
      <template v-else-if="modelValue?.entityType === 'ORGANIZATION'">
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium"
            >{{ t('entity_create.name') }} <span class="text-red-500">*</span></span
          >
          <input
            v-model="formName"
            :disabled="!nameReady"
            type="text"
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
            required
          />
        </label>
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium">{{ t('entity_create.description') }}</span>
          <textarea
            :value="modelValue.entity.description ?? ''"
            readonly
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
            rows="3"
          />
        </label>
      </template>

      <!-- BLOG_AUTHOR（自分の SocialProfile を編集） -->
      <template v-else-if="modelValue?.entityType === 'BLOG_AUTHOR'">
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium"
            >{{ t('settings.profile.display_name') }} <span class="text-red-500">*</span></span
          >
          <input
            v-model="formDisplayName"
            type="text"
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
            required
          />
        </label>
        <label class="mb-3 block">
          <span class="mb-1 block text-sm font-medium">{{ t('settings.social_profile.bio_label') }}</span>
          <textarea
            v-model="formBio"
            class="w-full rounded border border-gray-300 px-3 py-2 dark:border-gray-600 dark:bg-gray-700"
            rows="3"
          />
        </label>
      </template>

      <!-- VILLAGE スタブ（F17.1 待ち） -->
      <template v-else-if="modelValue?.entityType === 'VILLAGE'">
        <p class="mb-4 text-sm text-gray-600 dark:text-gray-300">
          {{ t('personal_pages.favorite_edit.village_wait') }}
        </p>
      </template>

      <div class="mt-4 flex justify-end gap-2">
        <button
          type="button"
          class="rounded border border-gray-300 px-4 py-2 text-gray-700 hover:bg-gray-100 dark:border-gray-600 dark:text-gray-200 dark:hover:bg-gray-700"
          @click="close"
        >
          {{ t('favorites.cancel') }}
        </button>
        <button
          type="button"
          class="rounded bg-blue-600 px-4 py-2 text-white hover:bg-blue-700 disabled:cursor-not-allowed disabled:opacity-50"
          :disabled="isSaving || !isValid"
          @click="handleSave"
        >
          {{ isSaving ? '...' : t('favorites.save') }}
        </button>
      </div>
    </div>
  </div>
</template>
