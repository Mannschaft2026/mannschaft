<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth', key: route => route.path })
const route = useRoute()
const slug = computed(() => String(route.params.slug))
</script>

<template>
  <RecruitmentManagementPage scope="ORGANIZATION" :slug="slug" kind="templates" />
</template>
