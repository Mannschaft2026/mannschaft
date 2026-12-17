<script setup lang="ts">
/**
 * LP v2: Mannschaft の想い（ビジョンステートメント全文）のモーダル。
 * LpUseCaseDialog を金型に踏襲。ページ遷移はさせない。
 */
const props = defineProps<{
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
}>()

const { t, tm, rt } = useI18n()

const visibleProxy = computed({
  get: () => props.visible,
  set: (v: boolean) => emit('update:visible', v),
})

// 配列ロケールは tm() + rt() で解決する（t() は文字列しか返せない）
function resolveList(path: string): string[] {
  const raw: unknown = tm(path)
  if (Array.isArray(raw)) return raw.map((item) => rt(item as Parameters<typeof rt>[0]))
  return []
}

const intro = computed(() => resolveList('landing.v2.vision.intro'))
const wishes = computed(() => resolveList('landing.v2.vision.wishes'))
</script>

<template>
  <Dialog
    v-model:visible="visibleProxy"
    modal
    dismissable-mask
    :dismissable-mask-on-tab="false"
    :header="t('landing.v2.vision.dialog_title')"
    :style="{ width: '36rem' }"
    class="mx-4"
  >
    <article class="flex flex-col gap-5 text-left text-[0.95rem] leading-relaxed md:leading-loose text-surface-700 dark:text-surface-300">
      <p class="text-center text-2xl font-black tracking-tight text-surface-900 dark:text-white">
        {{ t('landing.v2.vision.heading') }}
      </p>

      <p v-for="(para, idx) in intro" :key="`intro-${idx}`">
        {{ para }}
      </p>

      <ul class="flex flex-col gap-2 border-l-2 border-primary/60 pl-4">
        <li v-for="(wish, idx) in wishes" :key="`wish-${idx}`">
          {{ wish }}
        </li>
      </ul>

      <p>{{ t('landing.v2.vision.outro') }}</p>

      <div class="rounded-xl bg-primary/5 px-4 py-5 text-center">
        <p class="text-lg font-bold text-primary">
          <LpWrapText path="landing.v2.vision.closing_segments" />
        </p>
        <p class="mt-1 font-semibold text-surface-800 dark:text-surface-100">
          {{ t('landing.v2.vision.signature') }}
        </p>
      </div>
    </article>

    <template #footer>
      <div class="flex w-full items-center justify-between gap-2">
        <Button
          :label="t('landing.v2.vision.close')"
          severity="secondary"
          outlined
          size="small"
          @click="visibleProxy = false"
        />
        <NuxtLink to="/register">
          <Button
            :label="t('landing.v2.hero.cta_register')"
            icon="pi pi-arrow-right"
            icon-pos="right"
            size="small"
          />
        </NuxtLink>
      </div>
    </template>
  </Dialog>
</template>
