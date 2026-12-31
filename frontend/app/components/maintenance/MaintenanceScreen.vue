<script setup lang="ts">
/** 完全メンテナンス中の案内画面。運営者が復旧へ進む導線（管理画面・ログイン）を持つ。 */
const props = defineProps<{
  endsAt?: string
  externalLinks?: boolean
}>()

const authStore = useAuthStore()
const { formatDateTime } = useDatetime()
const { t } = useI18n()

// SSR はログイン状態を知らないため、マウントまでは未ログインと同じ表示にする（ハイドレーションを崩さない）
const mounted = ref(false)
onMounted(() => {
  mounted.value = true
})

// 過ぎた終了予定は、遅れていることが分かるだけなので出さない
const ended = useHasPassed(() => props.endsAt)
const endsAtLabel = computed(() => (ended.value ? '' : formatDateTime(props.endsAt)))

const overlay = ref<HTMLElement | null>(null)
const heading = ref<HTMLElement | null>(null)
useBlockBehindOverlay(overlay, heading)
/** 案内画面からの導線。ログイン済みの運営者以外（一般の利用者・組織の管理者）には出さない。 */
function recoveryLink() {
  if (!mounted.value || !authStore.isAuthenticated) {
    return { to: '/login', label: t('maintenance_mode.screen.operator_login') }
  }
  return authStore.isSystemAdmin
    ? { to: '/admin/maintenance', label: t('maintenance_mode.screen.admin_link') }
    : null
}
const link = computed(recoveryLink)
</script>

<template>
  <div
    ref="overlay"
    data-testid="maintenance-screen"
    class="fixed inset-x-0 bottom-0 top-[var(--app-top-inset)] z-[3000] overflow-y-auto bg-surface-100 dark:bg-surface-900"
  >
    <main class="flex min-h-full items-center justify-center p-4">
      <SectionCard class="w-full max-w-md">
        <div class="flex flex-col items-center gap-4 py-4 text-center [overflow-wrap:anywhere]">
          <i class="pi pi-wrench text-4xl text-amber-500" aria-hidden="true" />
          <div role="alert" class="flex flex-col items-center gap-4">
            <h1 ref="heading" tabindex="-1" class="outline-none text-xl font-bold text-surface-900 dark:text-surface-100">
              {{ $t('maintenance_mode.screen.title') }}
            </h1>
            <p class="text-sm text-surface-600 dark:text-surface-300">
              {{ $t('maintenance_mode.screen.description') }}
            </p>
          </div>
          <p
            v-if="endsAtLabel"
            data-testid="maintenance-screen-ends-at"
            data-allow-mismatch="text"
            class="text-sm font-semibold text-surface-800 dark:text-surface-100"
          >
            {{ $t('maintenance_mode.screen.ends_at', { time: endsAtLabel }) }}
          </p>
          <NuxtLink
            v-if="link"
            :to="link.to"
            :external="externalLinks"
            class="inline-flex min-h-11 items-center text-sm text-primary underline"
          >
            {{ link.label }}
          </NuxtLink>
        </div>
      </SectionCard>
    </main>
  </div>
</template>
