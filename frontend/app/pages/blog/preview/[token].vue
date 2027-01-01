<script setup lang="ts">
import type { PublicBlogPreview } from '~/composables/usePublicBlogPreviewApi'

/**
 * ブログ記事のプレビュー閲覧ページ（未認証・CMP-261202-1736）。
 *
 * 外部レビュワー（アカウントを持たない人）が、リンクだけで下書きを確認する。
 * このアプリは「middleware: 'auth' を付けたページのみログイン必須」の方式なので、本ページには付けない
 * （auth: false は意図的に公開であることの明示）。layout: false でアプリシェルを外し、素の画面で表示する。
 *
 * 描画方針（FRONTEND_CODING_CONVENTION §4a）: 公開ページは SSR が原則だが、本ページは SEO の対象外で、
 * トークンがサーバのログや CDN・キャッシュに残る経路を作らないため、<b>ブラウザ側（onMounted）で取得</b>する
 * （/shared/{token} と同じ流儀）。検索エンジンにはインデックスさせない（noindex）。
 */
definePageMeta({ auth: false, layout: false })

const route = useRoute()
const { getPreview } = usePublicBlogPreviewApi()
const { renderMarkdown } = useMarkdownRenderer()
const { formatDateTime } = useDatetime()
const { t } = useI18n()

const token = computed(() => String(route.params.token))

type ViewState = 'loading' | 'ready' | 'invalid'
const state = ref<ViewState>('loading')
const preview = ref<PublicBlogPreview | null>(null)

useHead(() => ({
  title: t('blog.preview.pageTitle'),
  meta: [
    { name: 'robots', content: 'noindex, nofollow' },
    // トークン入りの URL を、リンク先へ Referer として渡さない。
    { name: 'referrer', content: 'no-referrer' },
  ],
}))

/** 本文内の h1 を h2 に降格する（ページタイトルを h1 に保つ）。 */
function demoteH1(html: string): string {
  return html.replace(/<h1(?=[\s>])/gi, '<h2').replace(/<\/h1>/gi, '</h2>')
}

const renderedBody = computed(() => {
  const body = preview.value?.body
  return body ? demoteH1(renderMarkdown(body)) : ''
})

async function load() {
  state.value = 'loading'
  try {
    const res = await getPreview(token.value)
    preview.value = res.data
    state.value = 'ready'
  }
  catch {
    // 期限切れ・無効化・公開済み・削除済み・不正なトークンは BE が区別しない（すべて 404）。
    // 通信失敗も含め、レビュワーには同じ案内を出す。
    preview.value = null
    state.value = 'invalid'
  }
}

onMounted(() => load())
</script>

<template>
  <div class="min-h-screen bg-surface-50 px-4 py-10 dark:bg-surface-950">
    <div class="mx-auto w-full max-w-3xl">
      <div v-if="state === 'loading'" class="flex justify-center py-10" data-testid="blog-preview-loading">
        <LoadingBounce />
      </div>

      <div
        v-else-if="state === 'invalid'"
        class="flex flex-col items-center gap-3 py-10 text-center"
        data-testid="blog-preview-invalid"
      >
        <i class="pi pi-exclamation-triangle text-4xl text-surface-300" aria-hidden="true" />
        <p class="text-surface-600 dark:text-surface-300">{{ t('blog.preview.invalid') }}</p>
      </div>

      <SectionCard v-else-if="preview">
        <article class="flex flex-col gap-4" data-testid="blog-preview-content">
          <Message severity="info" :closable="false">
            {{ t('blog.preview.notice') }}
          </Message>
          <h1 class="text-3xl font-bold leading-tight text-surface-900 dark:text-surface-0">
            {{ preview.title }}
          </h1>
          <div class="flex flex-wrap items-center gap-x-4 gap-y-1 text-sm text-surface-500">
            <span v-if="preview.expiresAt">
              {{ t('blog.preview.expiresAt', { time: formatDateTime(preview.expiresAt) }) }}
            </span>
          </div>
          <!-- 本文（renderedBody は renderMarkdown でサニタイズ済み） -->
          <!-- eslint-disable vue/no-v-html -->
          <div class="article-body user-html max-w-none text-surface-800 dark:text-surface-100" v-html="renderedBody" />
          <!-- eslint-enable vue/no-v-html -->
        </article>
      </SectionCard>
    </div>
  </div>
</template>
