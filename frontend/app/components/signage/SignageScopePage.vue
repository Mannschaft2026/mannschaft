<script setup lang="ts">
const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  slug: string
}>()

const { scopeId, resolving, failed, retry } = useSignageScopeId(props.scopeType, toRef(props, 'slug'))
</script>

<template>
  <div>
    <PageLoading v-if="resolving" />
    <DashboardErrorState v-else-if="failed" @retry="retry" />
    <SignageManager
      v-else-if="scopeId !== null"
      :key="`${scopeType}:${scopeId}`"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :scope-slug="slug"
    />
  </div>
</template>
