<script setup lang="ts">
definePageMeta({
  middleware: 'auth',
})

const { t } = useI18n()
const title = computed(() => t('contact_pages.requests.title'))
useHead({ title })
</script>

<template>
  <div class="mx-auto max-w-2xl p-4 sm:p-6">
    <PageHeader :title="title" />
    <ContactRequestList />
  </div>
</template>
