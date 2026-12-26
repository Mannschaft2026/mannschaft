<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth' })

const route = useRoute()
const router = useRouter()
const orgSlug = String(route.params.slug)
const { isAdminOrDeputy, isMember, loadPermissions } = useRoleAccess('organization', orgSlug)
const { resolveOrganizationNumericId } = useOrganizationNumericId()

const scopeId = ref<string | null>(null)
const scopeLoading = ref(true)
const scopeLoadFailed = ref(false)
const showCreateDialog = ref(false)
const showEditDialog = ref(false)
const showCategoryManager = ref(false)
const editId = ref<number | undefined>(undefined)
const listRef = ref<{ refresh: () => void } | null>(null)
const detailRef = ref<{ refresh: () => void } | null>(null)

const selectedIncidentId = computed(() => parseIncidentId(route.query.incidentId))

function parseIncidentId(value: unknown): number | null {
  if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return null
  const incidentId = Number(value)
  return Number.isSafeInteger(incidentId) ? incidentId : null
}

async function resolveScopeId() {
  scopeLoading.value = true
  scopeLoadFailed.value = false
  try {
    scopeId.value = await resolveOrganizationNumericId(orgSlug)
  } catch {
    scopeLoadFailed.value = true
  } finally {
    scopeLoading.value = false
  }
}

function onSaved() {
  listRef.value?.refresh()
}

// 「戻る/進む」で表示中の件が変わったら、前の件の編集ダイアログを残さない
watch(selectedIncidentId, () => {
  showEditDialog.value = false
})

function onEdit() {
  editId.value = selectedIncidentId.value ?? undefined
  showEditDialog.value = true
}

function onEdited() {
  listRef.value?.refresh()
  detailRef.value?.refresh()
}

async function onSelect(incidentId: number) {
  await router.push({ path: route.path, query: { ...route.query, incidentId: String(incidentId) } })
}

async function onBack() {
  // 次のページの準備中はこのページがまだ残っている。移った先から引き戻さない
  if (router.currentRoute.value.path !== route.path) return
  const query = { ...route.query }
  delete query.incidentId
  await router.replace({ path: route.path, query })
  listRef.value?.refresh()
}

onMounted(async () => {
  await Promise.all([loadPermissions(), resolveScopeId()])
})
</script>

<template>
  <div>
    <PageHeader :title="$t('incident.page.title')" />

    <div v-if="scopeLoading" class="flex justify-center py-12">
      <LoadingBounce />
    </div>

    <div v-else-if="scopeLoadFailed" class="py-12 text-center text-surface-500">
      <p class="mb-4">{{ $t('incident.page.org_load_failed') }}</p>
      <Button :label="$t('incident.page.retry')" @click="resolveScopeId" />
    </div>

    <template v-else-if="scopeId">
      <div v-if="selectedIncidentId" class="mx-auto max-w-3xl">
        <IncidentDetail
          :key="selectedIncidentId"
          ref="detailRef"
          :incident-id="selectedIncidentId"
          :can-manage="isAdminOrDeputy"
          @back="onBack"
          @updated="onSaved"
          @edit="onEdit"
        />
      </div>

      <div v-else>
        <IncidentList
          ref="listRef"
          scope-type="ORGANIZATION"
          :scope-id="scopeId"
          :can-manage="isAdminOrDeputy"
          :can-report="isMember"
          @select="onSelect($event.id)"
          @create="showCreateDialog = true"
          @manage-categories="showCategoryManager = true"
        />
      </div>

      <IncidentForm
        v-model:visible="showCreateDialog"
        scope-type="ORGANIZATION"
        :scope-id="scopeId"
        @saved="onSaved"
      />

      <IncidentForm
        v-model:visible="showEditDialog"
        scope-type="ORGANIZATION"
        :scope-id="scopeId"
        :edit-id="editId"
        @saved="onEdited"
      />

      <IncidentCategoryManager
        v-model:visible="showCategoryManager"
        scope-type="ORGANIZATION"
        :scope-id="scopeId"
      />
    </template>
  </div>
</template>
