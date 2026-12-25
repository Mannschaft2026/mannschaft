<script setup lang="ts">
definePageMeta({
  middleware: 'auth',
})

const route = useRoute()
const orgSlug = String(route.params.slug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('organization', orgSlug)

const showCreateDialog = ref(false)
const listRef = ref<{ refresh: () => void } | null>(null)

function onSelect(requestId: number) {
  navigateTo(`/organizations/${orgSlug}/workflows/${requestId}`)
}

function onSaved() {
  listRef.value?.refresh()
}

onMounted(() => loadPermissions())
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('workflow.list.heading')" />
      <div class="flex gap-2">
        <NuxtLink v-if="isAdminOrDeputy" :to="`/organizations/${orgSlug}/workflows/templates`">
          <Button :label="$t('workflow.list.manage_templates')" icon="pi pi-cog" outlined />
        </NuxtLink>
        <Button :label="$t('workflow.common.new_request')" icon="pi pi-plus" @click="showCreateDialog = true" />
      </div>
    </div>

    <WorkflowRequestList
      ref="listRef"
      scope-type="organization"
      :scope-id="orgSlug"
      @select="onSelect"
    />

    <WorkflowRequestForm
      v-model:visible="showCreateDialog"
      scope-type="organization"
      :scope-id="orgSlug"
      @saved="onSaved"
    />
  </div>
</template>
