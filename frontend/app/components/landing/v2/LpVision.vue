<script setup lang="ts">
/**
 * LP v2: Mannschaft の想い（ビジョン）セクション。
 *
 * LP は「短く・段階開示」の方針（機能・業種もモーダル）なので、ここでは
 * 見出し「ゆりかごから墓場まで。」＋結びの一文＋人生のステージをつなぐ線だけを見せ、
 * ステートメント全文は「想いを読む」ボタンから LpVisionDialog で表示する。
 */
const { t } = useI18n()

// 人生のステージ（所属が移り変わっても記録が一本の線でつながる様子を表す装飾）
const stages = [
  { key: 'family', icon: 'pi pi-home' },
  { key: 'school', icon: 'pi pi-graduation-cap' },
  { key: 'club', icon: 'pi pi-flag' },
  { key: 'work', icon: 'pi pi-briefcase' },
  { key: 'community', icon: 'pi pi-users' },
]

const dialogVisible = ref(false)
</script>

<template>
  <section id="lp-vision" aria-labelledby="lp-vision-heading" class="py-16 dark:bg-surface-900">
    <div class="mx-auto max-w-4xl px-4 text-center">
      <p class="mb-3 text-xs font-semibold uppercase tracking-[0.2em] text-primary">
        {{ t('landing.v2.vision.label') }}
      </p>
      <h2
        id="lp-vision-heading"
        class="text-3xl font-black tracking-tight text-surface-900 dark:text-white md:text-4xl"
      >
        {{ t('landing.v2.vision.heading') }}
      </h2>
      <p class="mt-4 text-lg font-medium text-surface-600 dark:text-surface-300">
        <LpWrapText path="landing.v2.vision.tagline_segments" />
      </p>

      <!-- 人生のステージを一本の線でつなぐ -->
      <ol
        :aria-label="t('landing.v2.vision.lifeline_label')"
        class="relative mx-auto mt-10 grid max-w-2xl grid-cols-5 gap-1"
      >
        <span
          aria-hidden="true"
          class="absolute left-[10%] right-[10%] top-5 h-0.5 bg-gradient-to-r from-primary/20 via-primary to-primary/20"
        />
        <li v-for="s in stages" :key="s.key" class="relative flex flex-col items-center gap-2">
          <span
            class="flex h-10 w-10 items-center justify-center rounded-full border-2 border-primary bg-white text-primary shadow-sm dark:bg-surface-800"
          >
            <i :class="[s.icon, 'text-sm']" />
          </span>
          <span class="text-xs font-medium text-surface-600 dark:text-surface-300">
            {{ t(`landing.v2.vision.stages.${s.key}`) }}
          </span>
        </li>
      </ol>

      <Button
        :label="t('landing.v2.vision.read_more')"
        icon="pi pi-book"
        severity="secondary"
        outlined
        rounded
        class="mt-10"
        @click="dialogVisible = true"
      />
    </div>

    <LpVisionDialog v-model:visible="dialogVisible" />
  </section>
</template>
