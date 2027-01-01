<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth' })

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))
const { canManageScope, loadPermissions } = useRoleAccess('organization', orgSlug, { watchScope: false })
const { resolveOrgNumericId } = useScopeNumericId()
const { markIfDenied } = useScopeNotFound()

/** API には slug でなく番号を渡す。番号と権限がそろうまで本文を描かない。 */
const scopeId = ref<number | null>(null)
const denied = ref(false)
const setupError = shallowRef<unknown>(null)
const preparing = ref(true)
let generation = 0
onBeforeUnmount(() => { generation++ })

async function prepare() {
  const request = ++generation
  const slug = orgSlug.value
  preparing.value = true
  setupError.value = null
  denied.value = false
  scopeId.value = null
  try {
    const numericId = await resolveOrgNumericId(slug)
    const role = await loadPermissions()
    if (!role.ok) throw role.error
    if (request === generation) scopeId.value = numericId
  } catch (error) {
    if (request !== generation) return
    if (markIfDenied(error)) denied.value = true
    else setupError.value = error
  } finally {
    if (request === generation) preparing.value = false
  }
}
watch(orgSlug, () => { void prepare() })
onMounted(() => { void prepare() })

const showEditor = ref(false)
const editingId = ref<number | undefined>(undefined)
const listRef = ref<{ refresh: () => Promise<void> } | null>(null)

function openEditor(templateId?: number) {
  editingId.value = templateId
  showEditor.value = true
}

function viewSubmissions(templateId: number) {
  return navigateTo(`/organizations/${orgSlug.value}/forms/submissions/${templateId}`)
}
</script>

<template>
  <ScopeNotFound v-if="denied" />
  <PageLoading v-else-if="preparing" />
  <DashboardErrorState v-else-if="setupError" :error="setupError" @retry="prepare" />
  <DashboardErrorState v-else-if="!canManageScope" kind="forbidden" />
  <div v-else-if="scopeId" :key="scopeId">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('forms.templates_title')" :back-to="`/organizations/${orgSlug}/forms`" :back-label="$t('forms.back_to_forms')" />
      <Button
        :label="$t('forms.create_template')"
        icon="pi pi-plus"
        @click="openEditor()"
      />
    </div>

    <FormTemplateList
      ref="listRef"
      scope-type="organization"
      :scope-id="scopeId"
      :can-edit="canManageScope"
      @edit="openEditor"
      @view-submissions="viewSubmissions"
    />

    <FormTemplateEditor
      v-model:visible="showEditor"
      scope-type="organization"
      :scope-id="scopeId"
      :template-id="editingId"
      @saved="listRef?.refresh()"
    />
  </div>
</template>
