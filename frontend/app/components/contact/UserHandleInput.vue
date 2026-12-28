<script setup lang="ts">
defineProps<{
  modelValue: string
  disabled?: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: string]
  'availability-change': [available: boolean | null]
}>()

const contactApi = useContactApi()
const { captureQuiet } = useErrorReport()

const RESERVED = new Set([
  'admin',
  'system',
  'support',
  'mannschaft',
  'api',
  'help',
  'info',
  'null',
  'undefined',
  'me',
  'anonymous',
  'moderator',
  'bot',
  'official',
])
const HANDLE_RE = /^[a-z0-9_-]{3,30}$/

const checking = ref(false)
const available = ref<boolean | null>(null)
/** 入力エラーの文言キー（言語の切替に追従するよう、訳は表示のときに引く） */
const validationError = ref<string | null>(null)

let debounceTimer: ReturnType<typeof setTimeout> | null = null

function validate(val: string): string | null {
  if (!val) return null
  if (!HANDLE_RE.test(val)) return 'contact_pages.handle.invalid'
  if (RESERVED.has(val)) return 'contact_pages.handle.reserved'
  return null
}

/** 確認の世代。入力が変わったあとに届いた古い応答を捨てる */
let checkSeq = 0

async function checkAvailability(handle: string) {
  const seq = ++checkSeq
  validationError.value = validate(handle)
  if (validationError.value || !handle) {
    available.value = null
    emit('availability-change', null)
    return
  }
  checking.value = true
  try {
    const { data: result } = await contactApi.checkHandleAvailability(handle)
    if (seq !== checkSeq) return
    available.value = result.available
    emit('availability-change', result.available)
  } catch (e) {
    captureQuiet(e, { context: 'UserHandleInput: 重複チェック' })
    if (seq !== checkSeq) return
    available.value = null
    emit('availability-change', null)
  } finally {
    if (seq === checkSeq) checking.value = false
  }
}

function onInput(event: Event) {
  const raw = (event.target as HTMLInputElement).value.toLowerCase()
  emit('update:modelValue', raw)
  // 入力が変わった時点で前の結果は無効。親（保存ボタン）にも伝える
  checkSeq++
  checking.value = false
  available.value = null
  emit('availability-change', null)
  if (debounceTimer) clearTimeout(debounceTimer)
  debounceTimer = setTimeout(() => checkAvailability(raw), 500)
}

onUnmounted(() => {
  if (debounceTimer) clearTimeout(debounceTimer)
})
</script>

<template>
  <div class="flex flex-col gap-1">
    <div class="relative flex items-center">
      <span class="pointer-events-none absolute left-3 select-none text-gray-400">@</span>
      <InputText
        :value="modelValue"
        :disabled="disabled"
        class="w-full pl-7"
        placeholder="handle_name"
        maxlength="30"
        @input="onInput"
      />
      <span class="absolute right-3">
        <i v-if="checking" class="pi pi-spin pi-spinner text-gray-400" />
        <i v-else-if="available === true" class="pi pi-check-circle text-green-500" />
        <i v-else-if="available === false" class="pi pi-times-circle text-red-500" />
      </span>
    </div>
    <small v-if="validationError" class="text-red-500">{{ $t(validationError) }}</small>
    <small v-else-if="available === true" class="text-green-600">{{
      $t('contact_pages.handle.available')
    }}</small>
    <small v-else-if="available === false" class="text-red-500">{{
      $t('contact_pages.handle.taken')
    }}</small>
    <small v-else class="text-gray-400">{{ $t('contact_pages.handle.hint') }}</small>
  </div>
</template>
