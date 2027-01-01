<script setup lang="ts">
definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const showGuide = ref(false)
</script>

<template>
  <div class="mx-auto max-w-2xl p-6">
    <PageHeader :title="$t('settings.hub.contactRequestBlocks.label')" help @help="showGuide = true" />
    <p class="mb-6 mt-1 text-sm text-surface-500">
      {{ $t('contact_pages.blocks.page_description') }}
    </p>
    <ContactRequestBlockList />
    <ContactRequestBlockGuideModal v-model:visible="showGuide" />
  </div>
</template>
