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
          <PageHeader :title="$t('forms.templates_title')" :back-to="`/teams/${teamSlug}/forms`" :back-label="$t('forms.back_to_forms')" />
          <Button
            v-if="isAdminOrDeputy"
            :label="$t('forms.create_template')"
            icon="pi pi-plus"
            @click="showCreateDialog = true"
          />
        </div>

        <FormTemplateList
          ref="listRef"
          scope-type="team"
          :scope-id="teamSlug"
          :can-edit="isAdminOrDeputy"
        />

        <FormTemplateEditor
          v-model:visible="showCreateDialog"
          scope-type="team"
          :scope-id="teamSlug"
          @saved="onSaved"
        />
      </div>
    </template>
  </div>
</template>
