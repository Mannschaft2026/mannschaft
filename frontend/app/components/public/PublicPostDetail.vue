<script setup lang="ts">
import type { PublicPostDetail } from '~/types/public'
import { htmlToPlainText, sanitizeHtml } from '~/utils/sanitizeHtml'

/**
 * F19.1 公開投稿詳細表示。
 *
 * タイトル / 本文 HTML / 投稿者識別 / 投稿日 を表示。
 * bodyHtml は BE で消毒されていないので、ここが唯一の防壁になる。
 * サーバーには DOM が無く安全に消毒できないため、SSR と hydration の間は素の文字列を補間で出し、
 * mount 後に {@link sanitizeHtml} を通した装飾付きの本文へ切り替える。
 *
 * 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §4.3 / §10.7
 */
const props = defineProps<{
  post: PublicPostDetail
}>()

const { t } = useI18n()
const { formatDate } = useDatetime()

const publishedDate = computed(() => {
  if (!props.post.publishedAt) return ''
  return formatDate(props.post.publishedAt)
})

const hydrated = useHydrated()
const plainBody = computed(() => htmlToPlainText(props.post.bodyHtml))
const sanitizedBody = computed(() => sanitizeHtml(props.post.bodyHtml))
</script>

<template>
  <article class="space-y-6">
    <header class="space-y-3 border-b border-surface-200 pb-4 dark:border-surface-700">
      <h1 class="text-3xl font-bold text-surface-900 dark:text-surface-50">
        {{ post.title }}
      </h1>
      <div class="flex flex-wrap items-center justify-between gap-3">
        <PublicAuthorIdentityBadge :author="post.author" :size="36" />
        <time
          v-if="publishedDate"
          :datetime="post.publishedAt"
          class="text-sm text-surface-500"
        >
          {{ t('public.posts.publishedAt', { date: publishedDate }) }}
        </time>
      </div>
    </header>

    <!-- 本文。mount 前は素の文字列（改行は CSS で保つ）、mount 後は消毒済み HTML -->
    <div
      v-if="!hydrated"
      key="plain"
      class="article-body whitespace-pre-wrap break-words text-surface-800 dark:text-surface-100"
      data-testid="public-post-body"
    >{{ plainBody }}</div>
    <!-- eslint-disable vue/no-v-html -- sanitizeHtml 済み -->
    <div
      v-else
      key="html"
      class="article-body user-html text-surface-800 dark:text-surface-100"
      data-testid="public-post-body"
      data-sanitized="true"
      v-html="sanitizedBody"
    />
    <!-- eslint-enable vue/no-v-html -->
  </article>
</template>
