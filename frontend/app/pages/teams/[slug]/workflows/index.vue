<script setup lang="ts">
definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)

const showCreateDialog = ref(false)
const listRef = ref<{ refresh: () => void } | null>(null)

function onSelect(requestId: number) {
  navigateTo(`/teams/${teamSlug}/workflows/${requestId}`)
}

function onSaved() {
  listRef.value?.refresh()
}

onGateOk(() => loadPermissions())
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
        <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
          <PageHeader :title="$t('workflow.list.heading')" />
          <div class="flex gap-2">
            <NuxtLink v-if="isAdminOrDeputy" :to="`/teams/${teamSlug}/workflows/templates`">
              <Button :label="$t('workflow.list.manage_templates')" icon="pi pi-cog" outlined />
            </NuxtLink>
            <Button :label="$t('workflow.common.new_request')" icon="pi pi-plus" @click="showCreateDialog = true" />
          </div>
        </div>

        <WorkflowRequestList ref="listRef" scope-type="team" :scope-id="teamSlug" @select="onSelect" />

        <WorkflowRequestForm
          v-model:visible="showCreateDialog"
          scope-type="team"
          :scope-id="teamSlug"
          @saved="onSaved"
        />
      </div>
    </template>
  </div>
</template>
