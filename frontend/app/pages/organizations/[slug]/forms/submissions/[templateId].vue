<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth' })

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))
const templateParam = computed(() => String(route.params.templateId))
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
</script>

<template>
  <ScopeNotFound v-if="denied" />
  <PageLoading v-else-if="preparing" />
  <DashboardErrorState v-else-if="setupError" :error="setupError" @retry="prepare" />
  <DashboardErrorState v-else-if="!canManageScope" kind="forbidden" />
  <div v-else-if="scopeId">
    <PageHeader :title="$t('forms.templates_title')" :back-to="`/organizations/${orgSlug}/forms/templates`" :back-label="$t('forms.back_to_templates')" />
    <FormSubmissionReview
      :key="`${scopeId}-${templateParam}`"
      scope-type="organization"
      :scope-id="scopeId"
      :template-param="templateParam"
    />
  </div>
</template>
