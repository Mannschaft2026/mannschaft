<script setup lang="ts">
definePageMeta({ middleware: 'auth' })

// NEIGHBORHOOD/CONDO チームの ADMIN / DEPUTY_ADMIN のみ（導線の出し分けと同じ）。直リンク防御（CMP-261121-2127）。
const { ready } = useAdminAnyScopeGuard('proxy-desk-team')

const { t } = useI18n()
const proxyDeskStore = useProxyDeskStore()

onMounted(() => {
  proxyDeskStore.restoreFromStorage()
})
</script>

<template>
  <div v-if="ready">
    <h1 class="mb-4 text-2xl font-bold">
      {{ t('proxy.title') }}
    </h1>
    <p class="mb-6 text-surface-500">
      {{ t('proxy.description') }}
    </p>
    <ProxyInputDeskPanel />
  </div>
</template>
