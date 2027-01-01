<script setup lang="ts">
import { useOrgShellContext } from '~/composables/useOrgShellContext'
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const slug = computed(() => String(route.params.slug ?? ''))
const { org } = useOrgShellContext()
const scopeId = computed(() => {
  const id = org.value?.numericId
  return org.value?.id === slug.value && id != null && Number.isSafeInteger(id) && id > 0
    ? id
    : null
})
</script>
<template><CorkboardScopePage scope-type="ORGANIZATION" :scope-id="scopeId" /></template>
