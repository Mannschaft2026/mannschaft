<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { team, state: gateState, error: gateError, load: reloadGate, onOk } = useTeamAccessGate(teamSlug)
const { canManageScope, loadPermissions } = useRoleAccess('team', teamSlug, { watchScope: false })
const { resolveTeamNumericId } = useScopeNumericId()

/** API には slug でなく番号を渡す。番号と権限がそろうまで本文を描かない。 */
const scopeId = ref<number | null>(null)
const setupError = shallowRef<unknown>(null)
const preparing = ref(true)
let generation = 0
onBeforeUnmount(() => { generation++ })

async function prepare() {
  const request = ++generation
  const slug = teamSlug.value
  preparing.value = true
  setupError.value = null
  scopeId.value = null
  try {
    const numericId = team.value?.numericId ?? await resolveTeamNumericId(slug)
    const role = await loadPermissions()
    if (!role.ok) throw role.error
    if (request === generation) scopeId.value = numericId
  } catch (error) {
    if (request === generation) setupError.value = error
  } finally {
    if (request === generation) preparing.value = false
  }
}
watch(teamSlug, () => { generation++ })
onOk(() => prepare())

const showEditor = ref(false)
const editingId = ref<number | undefined>(undefined)
const listRef = ref<{ refresh: () => Promise<void> } | null>(null)

function openEditor(templateId?: number) {
  editingId.value = templateId
  showEditor.value = true
}

function viewSubmissions(templateId: number) {
  return navigateTo(`/teams/${teamSlug.value}/forms/submissions/${templateId}`)
}
</script>

<template>
  <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
  <PageLoading v-else-if="gateState === 'loading' || (gateState === 'ok' && preparing)" />
  <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
  <DashboardErrorState v-else-if="setupError" :error="setupError" @retry="prepare" />
  <DashboardErrorState v-else-if="!canManageScope" kind="forbidden" />
  <div v-else-if="scopeId" :key="scopeId">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('forms.templates_title')" :back-to="`/teams/${teamSlug}/forms`" :back-label="$t('forms.back_to_forms')" />
      <Button
        :label="$t('forms.create_template')"
        icon="pi pi-plus"
        @click="openEditor()"
      />
    </div>

    <FormTemplateList
      ref="listRef"
      scope-type="team"
      :scope-id="scopeId"
      :can-edit="canManageScope"
      @edit="openEditor"
      @view-submissions="viewSubmissions"
    />

    <FormTemplateEditor
      v-model:visible="showEditor"
      scope-type="team"
      :scope-id="scopeId"
      :template-id="editingId"
      @saved="listRef?.refresh()"
    />
  </div>
</template>
