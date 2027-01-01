<script setup lang="ts">
import type { CirculationDocumentListItem } from '~/types/circulation'
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const orgSlug = String(route.params.slug)
const { isAdminOrDeputy, canManageConfirmable, loadPermissions } = useRoleAccess('organization', orgSlug)

const loading = ref(true)
const listRef = ref<{ refresh: () => void, showDrafts: () => void } | null>(null)
const createVisible = ref(false)
const detailVisible = ref(false)
const selectedDocumentId = ref<number | null>(null)
const selectedScopeId = ref('')

function onSelect(item: CirculationDocumentListItem) {
  selectedDocumentId.value = item.id
  selectedScopeId.value = String(item.scopeId)
  detailVisible.value = true
}

onMounted(async () => {
  try {
    await loadPermissions()
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <PageLoading v-if="loading" />
  <div v-else>
    <div class="mb-4">
      <PageHeader :title="t('confirmable.guide.circulation.title')" />
    </div>
    <ConfirmableCirculationGuide
      v-if="canManageConfirmable"
      current-feature="circulation"
      :target-path="`/organizations/${orgSlug}/settings/confirmable-notifications`"
    />
    <CirculationList ref="listRef" scope-type="ORGANIZATION" :scope-id="orgSlug" :can-manage="isAdminOrDeputy" @select="onSelect" @create="createVisible = true" />
    <CirculationDetailModal
      v-model:visible="detailVisible"
      :document-id="selectedDocumentId"
      scope-type="organization"
      :scope-id="selectedScopeId"
      :scope-slug="orgSlug"
      :can-manage="isAdminOrDeputy"
      @stamped="listRef?.refresh()"
    />
    <CirculationCreateModal
      v-model:visible="createVisible"
      scope-type="organization"
      :scope-slug="orgSlug"
      @created="listRef?.refresh()"
      @draft-saved="listRef?.showDrafts()"
    />
  </div>
</template>
