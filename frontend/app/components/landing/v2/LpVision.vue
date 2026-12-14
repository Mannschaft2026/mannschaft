<script setup lang="ts">
const { locale } = useI18n()
const introLines = ['journey', 'purpose']
const aspirationLines = ['focus', 'growth', 'thinking']
</script>

<template>
  <section aria-labelledby="lp-vision-heading" class="lp-vision bg-surface-50 py-20 dark:bg-surface-950 md:py-28">
    <div class="mx-auto max-w-6xl px-6 lg:grid lg:grid-cols-[38fr_62fr] lg:gap-16">
      <div class="text-center lg:text-left">
        <p class="text-sm font-bold tracking-widest text-emerald-800 dark:text-emerald-300">
          {{ $t('landing.vision.name') }}
        </p>
        <h2 id="lp-vision-heading" :class="{ 'lp-vision-ja': locale === 'ja' }" class="mt-5 whitespace-break-spaces text-balance text-3xl font-black leading-snug text-surface-900 dark:text-white md:text-4xl lg:text-5xl lg:leading-[1.3]">
          <LpWrapText path="landing.vision.motto_segments" />
        </h2>
        <div class="mt-10 space-y-5 text-left text-base leading-loose text-surface-600 dark:text-surface-300 md:text-lg">
          <p v-for="line in introLines" :key="line" class="text-balance">
            {{ $t(`landing.vision.${line}`) }}
          </p>
        </div>
      </div>
      <div class="lg:pt-10">
        <div class="mt-8 space-y-5 border-l-2 border-emerald-700 pl-5 text-left text-base leading-loose text-surface-600 dark:border-emerald-400 dark:text-surface-300 md:text-lg lg:mt-0">
          <p v-for="line in aspirationLines" :key="line" class="text-balance">
            {{ $t(`landing.vision.${line}`) }}
          </p>
        </div>
        <p class="mt-7 text-balance text-left text-base leading-loose text-surface-600 dark:text-surface-300 md:text-lg">
          {{ $t('landing.vision.ownership') }}
        </p>
        <div class="mt-12 border-t border-surface-200 pt-8 text-center dark:border-surface-700 lg:text-left">
          <p class="whitespace-break-spaces text-balance text-2xl font-bold leading-relaxed text-green-800 dark:text-green-300 md:text-3xl">
            <LpWrapText path="landing.vision.connection_segments" />
          </p>
          <p class="mt-4 text-base text-surface-600 dark:text-surface-300">
            {{ $t('landing.vision.closing') }}
          </p>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.lp-vision {
  line-break: strict;
  overflow-wrap: anywhere;
}

@media (min-width: 1024px) {
  .lp-vision-ja :deep(span.inline-block) {
    display: block;
  }
}
</style>
