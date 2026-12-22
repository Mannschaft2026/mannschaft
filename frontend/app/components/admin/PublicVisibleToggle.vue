<script setup lang="ts">
const props = defineProps<{
  postId: number
  publicVisible: boolean
  /**
   * 切替の送信処理。親が他の通信（保存・自動保存）と直列化し、応答の version を取り込むために差し替える。
   * 省略時は直接 PATCH する。
   */
  submit?: (value: boolean) => Promise<unknown>
}>()

const emit = defineEmits<{
  'update:publicVisible': [value: boolean]
  error: [message: string]
}>()

const { t } = useI18n()
const { patchPublicVisible } = useBlogApi()
const localVisible = ref(props.publicVisible)
const loading = ref(false)
const errorMessage = ref<string | null>(null)

watch(
  () => props.publicVisible,
  (newValue) => {
    localVisible.value = newValue
  },
)

async function handleToggle(newValue: boolean) {
  if (loading.value) return

  const previousValue = props.publicVisible
  localVisible.value = newValue
  errorMessage.value = null
  loading.value = true

  try {
    await (props.submit ? props.submit(newValue) : patchPublicVisible(props.postId, newValue))
    emit('update:publicVisible', newValue)
  } catch {
    localVisible.value = previousValue
    errorMessage.value = t('public.admin.publicVisible.saveFailed')
    emit('error', errorMessage.value)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="flex items-center gap-2">
    <span
      :class="[
        'text-sm font-medium',
        localVisible ? 'text-green-600' : 'text-gray-400',
      ]"
    >
      {{
        localVisible
          ? t('public.admin.publicVisible.enabledLabel')
          : t('public.admin.publicVisible.disabledLabel')
      }}
    </span>

    <InputSwitch
      v-model="localVisible"
      :disabled="loading"
      :aria-label="t('public.admin.publicVisible.toggleAriaLabel')"
      :input-id="`public-visible-toggle-${postId}`"
      @update:model-value="handleToggle"
    />

    <LoadingBounce v-if="loading" />
  </div>

  <p
    v-if="errorMessage"
    class="mt-1 text-xs text-red-500"
    role="alert"
  >
    {{ errorMessage }}
  </p>
</template>
