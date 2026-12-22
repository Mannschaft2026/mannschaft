<script setup lang="ts">
definePageMeta({ middleware: 'auth' })

// 組織の ADMIN / DEPUTY_ADMIN のみ（BE は checkAdminOrAbove）。直リンク防御（CMP-261121-2127）。
const { ready } = useAdminAnyScopeGuard('organization')
const { t } = useI18n()
useHead({ title: () => t('proxy.record.title') })
</script>

<template>
  <ProxyAdminPage v-if="ready" mode="records" />
</template>
