<script setup lang="ts">
definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)
const requestId = Number(route.params.requestId)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <div class="mb-4">
          <BackButton :to="`/teams/${teamSlug}/workflows`" :label="$t('workflow.common.back_to_list')" />
        </div>

        <WorkflowRequestDetail scope-type="team" :scope-id="teamSlug" :request-id="requestId" />
      </div>
    </template>
  </div>
</template>
