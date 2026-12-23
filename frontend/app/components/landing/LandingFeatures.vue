<script setup lang="ts">
const { t } = useI18n()

const features = [
  { icon: 'pi pi-users', key: 0, slug: 'team' },
  { icon: 'pi pi-calendar', key: 1, slug: 'calendar' },
  { icon: 'pi pi-comments', key: 2, slug: 'chat' },
  { icon: 'pi pi-clock', key: 3, slug: 'shift' },
  { icon: 'pi pi-file-edit', key: 4, slug: 'forms' },
  { icon: 'pi pi-images', key: 5, slug: 'gallery' },
  { icon: 'pi pi-credit-card', key: 6, slug: 'billing' },
  { icon: 'pi pi-trophy', key: 7, slug: 'matching' },
]

// /features/{slug} のうち閉じているもの（shift・forms・billing・matching）は、閉鎖中・未取得のあいだ
// カードを隠さず「工事中」の札付きの div で出す（リンクにしない。A4-5 T10）。
const { isRouteAvailable } = useRouteAvailability()
</script>

<template>
  <section id="features" aria-labelledby="features-heading" class="py-24">
    <div class="mx-auto max-w-6xl px-4">
      <div class="mb-14 text-center">
        <h2 id="features-heading" class="text-3xl font-bold text-surface-900 dark:text-white md:text-4xl">
          {{ t('landing.features.heading_main') }}<span class="text-lg font-normal text-surface-400 md:text-2xl">{{ t('landing.features.heading_kamo') }}</span>
        </h2>
        <p class="mt-4 text-surface-500">{{ t('landing.features.subheading') }}</p>
      </div>

      <div class="grid grid-cols-2 gap-4 md:grid-cols-4">
        <template v-for="f in features" :key="f.key">
          <NuxtLink
            v-if="isRouteAvailable(`/features/${f.slug}`)"
            :to="`/features/${f.slug}`"
            class="rounded-xl border border-surface-200 bg-white p-5 transition-all duration-200 hover:-translate-y-0.5 hover:border-primary/50 hover:shadow-md dark:border-surface-700 dark:bg-surface-800"
          >
            <i :class="[f.icon, 'mb-3 block text-2xl text-primary']" />
            <div class="mb-1 font-semibold text-surface-800 dark:text-white">
              {{ t(`landing.features.items.${f.key}.title`) }}
            </div>
            <div class="text-sm leading-relaxed text-surface-500">
              {{ t(`landing.features.items.${f.key}.desc`) }}
            </div>
          </NuxtLink>
          <!-- 工事中: リンクにせず（a[href] を出さない）、フォーカスも受けない -->
          <div
            v-else
            aria-disabled="true"
            class="cursor-not-allowed rounded-xl border border-dashed border-surface-300 bg-surface-50 p-5 dark:border-surface-600 dark:bg-surface-800/60"
          >
            <i :class="[f.icon, 'mb-3 block text-2xl text-surface-400']" />
            <div class="mb-1 flex flex-wrap items-center gap-1.5 font-semibold text-surface-500 dark:text-surface-400">
              {{ t(`landing.features.items.${f.key}.title`) }}
              <UnderConstructionBadge />
            </div>
            <div class="text-sm leading-relaxed text-surface-400">
              {{ t(`landing.features.items.${f.key}.desc`) }}
            </div>
          </div>
        </template>
      </div>
    </div>
  </section>
</template>
