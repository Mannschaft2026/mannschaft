<script setup lang="ts">
import type { BlogPreviewToken } from '~/composables/useBlogApi'

/**
 * ブログ編集画面の「プレビュー用リンク」操作（CMP-261202-1736）。
 *
 * 外部レビュワー（アカウントを持たない人）に下書きを見せるためのリンクを発行・コピー・無効化する。
 * 下書き（DRAFT）と審査待ち（PENDING_REVIEW）のときだけ表示する（BE の閲覧 API が通す状態と同じ。
 * 審査待ちでも発行済みリンクを無効化できなければならない）。平文トークンは発行応答の1回だけ返るため、発行直後にしか
 * リンクを表示できない（画面を離れると再表示できない。必要なら再発行する。再発行で旧リンクは失効する）。
 */
const props = defineProps<{
  postId: number
  status: string
  /**
   * 発行・無効化の送信処理。どちらも記事の version を進めるので、編集画面が保存・自動保存と直列化し、応答の version を
   * 取り込むために差し替える（CMP-261230-1201）。省略時は直接 API を呼ぶ。
   */
  submitIssue?: () => Promise<{ data: BlogPreviewToken }>
  submitRevoke?: () => Promise<unknown>
}>()

const { t } = useI18n()
const { createPreviewToken, deletePreviewToken } = useBlogApi()
const { formatDateTime } = useDatetime()
const { success, error: showError } = useNotification()

const visible = computed(() => props.status === 'DRAFT' || props.status === 'PENDING_REVIEW')

const previewUrl = ref<string | null>(null)
const expiresAt = ref<string | null>(null)
const issuing = ref(false)
const revoking = ref(false)

async function issue() {
  issuing.value = true
  try {
    const res = await (props.submitIssue ? props.submitIssue() : createPreviewToken(props.postId))
    previewUrl.value = res.data.previewUrl ?? null
    expiresAt.value = res.data.expiresAt ?? null
  }
  catch {
    showError(t('blog.preview.issueFailed'))
  }
  finally {
    issuing.value = false
  }
}

async function copy() {
  if (!previewUrl.value) return
  try {
    await navigator.clipboard.writeText(previewUrl.value)
    success(t('blog.preview.copied'))
  }
  catch {
    showError(t('blog.preview.copyFailed'))
  }
}

async function revoke() {
  revoking.value = true
  try {
    await (props.submitRevoke ? props.submitRevoke() : deletePreviewToken(props.postId))
    previewUrl.value = null
    expiresAt.value = null
    success(t('blog.preview.revoked'))
  }
  catch {
    showError(t('blog.preview.revokeFailed'))
  }
  finally {
    revoking.value = false
  }
}
</script>

<template>
  <div
    v-if="visible"
    class="rounded-lg border border-surface-200 p-3 dark:border-surface-700"
    data-testid="blog-preview-panel"
  >
    <p class="mb-1 text-sm font-medium">{{ t('blog.preview.title') }}</p>
    <p class="mb-3 text-xs text-surface-500">{{ t('blog.preview.description') }}</p>

    <div class="flex flex-wrap gap-2">
      <Button
        :label="t('blog.preview.issue')"
        icon="pi pi-link"
        size="small"
        outlined
        :loading="issuing"
        data-testid="blog-preview-issue"
        @click="issue"
      />
      <Button
        :label="t('blog.preview.revoke')"
        icon="pi pi-ban"
        size="small"
        severity="danger"
        outlined
        :loading="revoking"
        data-testid="blog-preview-revoke"
        @click="revoke"
      />
    </div>

    <div v-if="previewUrl" class="mt-3 flex flex-col gap-2" data-testid="blog-preview-link-area">
      <div class="flex items-center gap-2">
        <InputText
          :model-value="previewUrl"
          readonly
          class="w-full"
          data-testid="blog-preview-url"
          @focus="($event.target as HTMLInputElement).select()"
        />
        <Button
          :label="t('blog.preview.copy')"
          icon="pi pi-copy"
          size="small"
          data-testid="blog-preview-copy"
          @click="copy"
        />
      </div>
      <p v-if="expiresAt" class="text-xs text-surface-500">
        {{ t('blog.preview.expiresAt', { time: formatDateTime(expiresAt) }) }}
      </p>
      <p class="text-xs text-surface-500">{{ t('blog.preview.onceNotice') }}</p>
    </div>
  </div>
</template>
