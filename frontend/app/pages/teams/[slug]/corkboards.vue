<script setup lang="ts">
import { useTeamShellContext } from '~/composables/useTeamShellContext'
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const slug = computed(() => String(route.params.slug ?? ''))
const { team } = useTeamShellContext()
const scopeId = computed(() => {
  const id = team.value?.numericId
  return team.value?.slug === slug.value && id != null && Number.isSafeInteger(id) && id > 0
    ? id
    : null
})
</script>
<template><CorkboardScopePage scope-type="TEAM" :scope-id="scopeId" /></template>
