<script setup lang="ts">
definePageMeta({
  layout: 'organization',
  middleware: 'auth',
})

const route = useRoute()
const orgSlug = String(route.params.slug)
const requestId = Number(route.params.requestId)
</script>

<template>
  <div>
    <div class="mb-4">
      <BackButton :to="`/organizations/${orgSlug}/workflows`" :label="$t('workflow.common.back_to_list')" />
    </div>

    <WorkflowRequestDetail scope-type="organization" :scope-id="orgSlug" :request-id="requestId" />
  </div>
</template>
