<script setup lang="ts">
const bodyLines = ['journey', 'purpose', 'focus', 'growth', 'thinking', 'ownership']
</script>

<template>
  <section aria-labelledby="lp-vision-heading" class="lp-vision bg-surface-50 py-20 dark:bg-surface-950 md:py-28">
    <div class="mx-auto max-w-3xl px-6 text-center">
      <p class="text-sm font-bold tracking-widest text-primary">
        {{ $t('landing.vision.name') }}
      </p>
      <h2 id="lp-vision-heading" class="mt-5 whitespace-break-spaces text-balance text-3xl font-black leading-snug text-surface-900 dark:text-white md:text-4xl">
        <LpWrapText path="landing.vision.motto_segments" />
      </h2>
      <div class="mt-10 space-y-5 text-base leading-loose text-surface-600 dark:text-surface-300 md:text-lg">
        <p v-for="line in bodyLines" :key="line" class="text-balance">
          {{ $t(`landing.vision.${line}`) }}
        </p>
      </div>
      <p class="mt-12 whitespace-break-spaces text-balance text-2xl font-bold leading-relaxed text-primary md:text-3xl">
        <LpWrapText path="landing.vision.connection_segments" />
      </p>
      <p class="mt-4 text-base text-surface-600 dark:text-surface-300">
        {{ $t('landing.vision.closing') }}
      </p>
    </div>
  </section>
</template>

<style scoped>
.lp-vision {
  line-break: strict;
  overflow-wrap: anywhere;
}
</style>
