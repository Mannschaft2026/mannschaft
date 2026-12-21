<script setup lang="ts">
definePageMeta({ middleware: ['auth', 'system-admin'] })
const route = useRoute()
const endpoint = computed(() => `/api/v1/admin/audit-logs/recruitment-waivers/${encodeURIComponent(String(route.params.operationId))}`)
</script>
<template><RecruitmentWaiverDetail :endpoint="endpoint" mode="system" /></template>
