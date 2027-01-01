<script setup lang="ts">
/** 狭い幅（768px 未満）でチャンネルが0件のとき、一覧の代わりに出す作成導線つきの空状態。 */
const emit = defineEmits<{
  create: []
}>()
</script>

<template>
  <div class="flex flex-1 flex-col items-center justify-center gap-3 p-6 text-center">
    <i class="pi pi-comments text-4xl text-surface-400" aria-hidden="true" />
    <p class="text-sm text-surface-500">{{ $t('chat.mobile.noChannels') }}</p>
    <Button
      :label="$t('chat.mobile.createChannel')"
      icon="pi pi-plus"
      size="small"
      outlined
      @click="emit('create')"
    />
  </div>
</template>
