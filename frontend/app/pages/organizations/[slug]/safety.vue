<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth' })

const orgSlug = String(useRoute().params.slug)
</script>

<template>
  <SafetyCheckPanel scope-type="ORGANIZATION" :slug="orgSlug" />
</template>
