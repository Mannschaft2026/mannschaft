<script setup lang="ts">
import type { TimelinePostResponse } from '~/types/timeline'

/**
 * F06.4.1 努力由来のタイムライン投稿カード（親設計 §2.2）。
 *
 * <p>判定は呼び出し側（TimelinePostCard）が `sourceType` で行い、ここでは本文（content）を一切使わない。
 * 表示する値はすべて BE が F00 を通して組み立てた `effortShare`（SharedRecord）だけから読む。
 * 通常の投稿と違い、いいね・みたよ・コメント・返信・引用・再投稿・ブックマーク・ピン留め・削除・編集の操作を
 * 一切出さない（BE は EFFORT_003 で拒否する）。共有をやめるときは記録の「共有を取り消す」から行う。</p>
 */
const props = defineProps<{ post: TimelinePostResponse }>()

const { t } = useI18n()
const route = useRoute()

/** リンクの slug。チームのタイムラインでは現在のルート、個人集約タイムラインでは投稿の scope.slug。 */
const teamSlug = computed<string | null>(() => {
  const fromRoute = route.params.slug
  if (route.path.startsWith('/teams/') && typeof fromRoute === 'string' && fromRoute !== '') return fromRoute
  const scope = props.post.scope
  if (scope?.scopeType === 'TEAM' && scope.slug) return scope.slug
  return null
})

const share = computed(() => props.post.effortShare ?? null)

/** 退会済みの共有は effortShare.author が匿名表現（退会者）になっているので、投稿者名もそちらを優先する。 */
/** 外側の投稿が名無しなら、共有内容の作者も名無し（CMP-261222-2300）。 */
const isAnonymousAuthor = computed(() => !!props.post.user?.anonymous)
const authorName = computed(() => share.value?.author?.displayName ?? props.post.user?.displayName ?? '')

const fields = computed(() => (share.value?.fields ?? []).filter((f) => !!f.fieldKey))
</script>

<template>
  <div
    class="rounded-xl border-2 border-surface-400 bg-surface-0 p-4 dark:bg-surface-800"
    data-testid="timeline-effort-card"
  >
    <div class="flex items-center gap-2 text-sm font-medium text-surface-700 dark:text-surface-100">
      <i class="pi pi-chart-line text-primary" aria-hidden="true" />
      <span>{{ isAnonymousAuthor ? t('effort.teamHistory.sharedByAnonymous', { name: t('common.anonymousAuthor') }) : t('effort.teamHistory.sharedBy', { name: authorName }) }}</span>
    </div>
    <div v-if="share?.templateName || share?.recordedOn" class="mt-1 text-xs text-surface-500 dark:text-surface-300" data-testid="timeline-effort-meta">
      <span v-if="share?.templateName">{{ share.templateName }}</span>
      <span v-if="share?.templateName && share?.recordedOn"> / </span>
      <span v-if="share?.recordedOn">{{ share.recordedOn }}</span>
    </div>
    <dl v-if="fields.length > 0" class="mt-2 grid grid-cols-1 gap-1 sm:grid-cols-2" data-testid="timeline-effort-fields">
      <div v-for="f in fields" :key="f.fieldKey" class="flex gap-2 text-sm">
        <dt class="text-surface-500 dark:text-surface-300">{{ f.label }}</dt>
        <dd class="break-words">{{ f.displayValue ?? f.value ?? '' }}</dd>
      </div>
    </dl>
    <div v-if="teamSlug" class="mt-2">
      <NuxtLink
        :to="`/teams/${teamSlug}/effort-records`"
        class="inline-flex min-h-11 items-center gap-1 text-sm font-medium text-primary hover:underline"
        data-testid="timeline-effort-link"
      >
        {{ t('effort.teamHistory.fromTimeline') }}
        <i class="pi pi-arrow-right text-xs" aria-hidden="true" />
      </NuxtLink>
    </div>
  </div>
</template>
