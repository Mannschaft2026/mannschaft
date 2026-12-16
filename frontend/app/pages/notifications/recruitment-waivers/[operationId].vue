<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const endpoint = computed(() => `/api/v1/notifications/recruitment-waivers/${encodeURIComponent(String(route.params.operationId))}`)
</script>
<template><RecruitmentWaiverDetail :endpoint="endpoint" mode="target" /></template>
