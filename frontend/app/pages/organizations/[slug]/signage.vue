<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: ['auth', 'org-role-guard'] })

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug ?? ''))
</script>

<template>
  <div>
    <!-- pageTransition(out-in) は単一要素ルートを要求するため、コンポーネント単体ルートを <div> で包む。 -->
    <SignageScopePage scope-type="ORGANIZATION" :slug="orgSlug" />
  </div>
</template>
