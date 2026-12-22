<script setup lang="ts">
import { buildBlogVisibilityOptions } from '~/utils/blogVisibility'

/**
 * ブログ記事の公開範囲の選択（CMP-261008-1704）。個人ブログの記事だけに出す（チーム・組織は出さない）。
 * FOLLOWERS_ONLY は実名（identity=REAL_NAME）のときだけ選べる。
 */
const props = defineProps<{
  modelValue: string
  isPersonal: boolean
  /** 作者専用 API が返す名義（REAL_NAME / SOCIAL_PROFILE）。 */
  identity: string | null
  /** 匿名名義の FOLLOWERS_ONLY を PRIVATE に倒して表示しているか（AC-47）。 */
  downgraded?: boolean
  disabled?: boolean
  /** 保存・公開などの処理中。選択を無効にし、理由を示す。 */
  busy?: boolean
}>()

const emit = defineEmits<{ 'update:modelValue': [value: string] }>()

const { t } = useI18n()

const KNOWN = ['PUBLIC', 'FOLLOWERS_ONLY', 'PRIVATE', 'MEMBERS_ONLY']

const options = computed(() =>
  buildBlogVisibilityOptions({ isPersonal: props.isPersonal, identity: props.identity, current: props.modelValue })
    .map(value => ({
      value,
      label: t(`blog.visibility.option.${KNOWN.includes(value) ? value : 'OTHER'}`),
    })),
)
</script>

<template>
  <div v-if="isPersonal" class="rounded-lg border border-surface-200 p-3 dark:border-surface-700">
    <label for="blog-visibility-select" class="mb-2 block text-sm font-medium">
      {{ $t('blog.visibility.label') }}
    </label>
    <Select
      :model-value="modelValue"
      :options="options"
      option-label="label"
      option-value="value"
      input-id="blog-visibility-select"
      data-testid="blog-visibility-select"
      class="w-full sm:w-72"
      :disabled="disabled || busy"
      :aria-describedby="busy ? 'blog-visibility-busy-notice' : undefined"
      @update:model-value="(v: string) => emit('update:modelValue', v)"
    />
    <p
      v-if="busy"
      id="blog-visibility-busy-notice"
      class="mt-2 text-xs text-surface-500"
      data-testid="blog-visibility-busy-notice"
    >
      {{ $t('blog.visibility.lockedWhileBusy') }}
    </p>
    <p
      v-if="downgraded"
      class="mt-2 text-sm text-amber-600 dark:text-amber-400"
      data-testid="blog-visibility-downgraded-notice"
    >
      {{ $t('blog.visibility.downgradedNotice') }}
    </p>
    <p v-else-if="identity === 'SOCIAL_PROFILE'" class="mt-2 text-xs text-surface-500" data-testid="blog-visibility-anonymous-hint">
      {{ $t('blog.visibility.followersOnlyRealNameOnly') }}
    </p>
  </div>
</template>
