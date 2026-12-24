<script setup lang="ts">
/**
 * 組織詳細「権限グループ」タブ（永続シェル配下の子ルート・管理者のみ）。
 * ヘッダ・タブは親 `pages/organizations/[slug].vue`（ScopePageShell）が常駐描画する。
 * 直リンク防御として、権限確定後に非管理者はダッシュボードへ戻す（二重ガード）。
 */
import { groupListScopes } from '~/composables/useViewWriteOperations'
import { useOrgShellContext } from '~/composables/useOrgShellContext'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'

definePageMeta({
  middleware: ['auth', 'org-role-guard'],
  layout: 'default',
})

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { isAdmin, roleName, org, adminLens, canGrantAdminOnlyPermissions } = useOrgShellContext()
const { t } = useI18n()
const api = useOrganizationApi()
const { groups, view, loading, loadFailed, generation, load, reloadSince } = usePermissionGroupList(
  () => api.getPermissionGroupsWithView(orgSlug.value),
  () => isAdmin.value && adminLens.value,
  () => groupListScopes('organization', org.value?.numericId, orgSlug.value),
)
const showForm = ref(false)
const editingId = ref<number | null>(null)
const editingGroup = computed(() => groups.value.find(item => item.id === editingId.value) ?? null)

function closeForm() {
  showForm.value = false
  editingId.value = null
}
function openCreate() {
  editingId.value = null
  showForm.value = true
}
function openEdit(group: { id: number }) {
  editingId.value = group.id
  if (editingGroup.value) showForm.value = true
}
// 取り直しに失敗した・編集中のグループが消えたときは、ダイアログを閉じる（新規作成に化けさせない）。
watch([loadFailed, generation], () => {
  if (loadFailed.value || (editingId.value !== null && !editingGroup.value)) closeForm()
})
watch([orgSlug, isAdmin, adminLens], () => { closeForm(); void load() }, { immediate: true, flush: 'sync' })

watch(
  [roleName, isAdmin],
  () => {
    if (roleName.value && !isAdmin.value) {
      navigateTo(`/organizations/${orgSlug.value}`)
    }
  },
  { immediate: true },
)
</script>

<template>
  <div v-if="isAdmin && adminLens" class="mt-4 space-y-4">
    <Button :label="t('teamAffiliations.permission_groups.create')" data-testid="permission-group-create" @click="openCreate" />
    <Message v-if="loadFailed" severity="error">{{ t('teamAffiliations.permission_groups.load_error') }} <Button :label="t('loadErrorState.retry')" @click="load" /></Message>
    <LoadingBounce v-else-if="loading" />
    <OrgPermissionGroupList v-else :groups="groups" editable @edit="openEdit" />
    <TeamPermissionGroupFormDialog v-model:visible="showForm" scope-type="organization" :team-slug="orgSlug" :team-id="org?.numericId ?? null" :group="editingGroup" :can-grant-admin-only="canGrantAdminOnlyPermissions" :groups-view="view" :groups-loading="loading" :generation="generation" :reload-since="reloadSince" @saved="load" @reload="load" />
  </div>
</template>
