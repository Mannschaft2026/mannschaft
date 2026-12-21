<script setup lang="ts">
definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="t('billing.packageNotice.title')" />
    <p class="mt-4">{{ t('billing.packageNotice.notice') }}</p>
    <ul class="mt-4 space-y-2">
      <li>
        <NuxtLink to="/system-admin/billing" class="text-primary-600 underline">
          {{ t('billing.packageNotice.billingLink') }}
        </NuxtLink>
      </li>
      <li>
        <NuxtLink to="/system-admin/price-revisions" class="text-primary-600 underline">
          {{ t('billing.packageNotice.priceRevisionsLink') }}
        </NuxtLink>
      </li>
    </ul>
  </div>
</template>
