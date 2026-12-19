<script setup lang="ts">
/**
 * LP v2: 立場（個人／チーム／組織）別の入り口セクション。
 * もとはヒーローの中にあったタブを独立したセクションに分け、見出しを付けて切れ目をはっきりさせる。
 */
const { t } = useI18n()
</script>

<template>
  <section id="lp-scope" aria-labelledby="lp-scope-heading" class="scroll-mt-16 py-14 dark:bg-surface-900">
    <div class="mx-auto max-w-5xl px-4 text-center">
      <LpSectionEyebrow :label="t('landing.v2.sections.scope')" />
      <h2 id="lp-scope-heading" class="text-2xl font-bold text-surface-900 dark:text-white md:text-3xl">
        {{ t('landing.v2.scope.heading') }}
      </h2>
      <p class="mt-3 text-surface-500">
        {{ t('landing.v2.scope.subheading') }}
      </p>
      <LpScopeTabs />
    </div>
  </section>
</template>
