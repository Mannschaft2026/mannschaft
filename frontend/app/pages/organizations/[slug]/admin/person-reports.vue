<script setup lang="ts">
import PersonReportAdmin from '~/components/person-report/PersonReportAdmin.vue'
definePageMeta({ layout: 'organization', middleware: ['auth', 'admin-console'] })
const route = useRoute()
</script>
<template><PersonReportAdmin :key="String(route.params.slug)" scope="organizations" :slug="String(route.params.slug)" /></template>
