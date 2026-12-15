<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const endpoint = computed(() => `/api/v1/scopes/${encodeURIComponent(String(route.params.scopeType))}/${encodeURIComponent(String(route.params.scopeId))}/audit-logs/recruitment-waivers/${encodeURIComponent(String(route.params.operationId))}`)
</script>
<template><RecruitmentWaiverDetail :endpoint="endpoint" mode="scope" /></template>
