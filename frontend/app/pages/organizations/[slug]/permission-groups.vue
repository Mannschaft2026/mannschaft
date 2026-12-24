<script setup lang="ts">
/**
 * 組織詳細「権限グループ」タブ（永続シェル配下の子ルート）。
 * ヘッダ・タブは親 `pages/organizations/[slug].vue`（ScopePageShell）が常駐描画する。
 * 閲覧はチーム画面と同じ基準（canViewPermissionGroups: 組織の ADMIN・DEPUTY_ADMIN 割当＋管理レンズ ON。SYSTEM_ADMIN 単独は
 * 一覧 API が 403 なので不可）。直リンク防御として、権限確定後に閲覧できない利用者はダッシュボードへ戻す（二重ガード）。
 *
 * 作成・編集は組織 ADMIN 本人だけ（CMP-261211-1354。BE は権限名を問わず checkScopeAdminOnly）。チーム画面
 * （pages/teams/[slug]/permission-groups.vue）と同じく canGrantAdminOnlyPermissions で出し分け、SYSTEM_ADMIN 兼任者には
 * 一覧を読み取り専用で出して理由を注記する。
 */
import { groupListScopes } from '~/composables/useViewWriteOperations'
import { useOrgShellContext } from '~/composables/useOrgShellContext'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'

definePageMeta({
  middleware: ['auth', 'org-role-guard'],
  // 直リンク防御（org-role-guard）の閲覧基準を ADMIN 限定から「組織の ADMIN・DEPUTY_ADMIN」に広げる（このページだけ）。
  // SYSTEM_ADMIN 単独・MEMBER・部外者は従来どおり拒否（CMP-261211-1354 実機E2E）
  orgRoleGuardAllowsScopeDeputy: true,
  layout: 'default',
})

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { roleName, org, canGrantAdminOnlyPermissions, canViewPermissionGroups } = useOrgShellContext()
const { t } = useI18n()
/** 作成・編集を出してよいか（組織 ADMIN 本人。SYSTEM_ADMIN 兼任者は読み取り専用）。 */
const editable = computed(() => canGrantAdminOnlyPermissions.value)
const api = useOrganizationApi()
const { groups, view, loading, loadFailed, generation, load, reloadSince } = usePermissionGroupList(
  () => api.getPermissionGroupsWithView(orgSlug.value),
  () => canViewPermissionGroups.value,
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
  if (!editable.value) return
  editingId.value = null
  showForm.value = true
}
function openEdit(group: { id: number }) {
  if (!editable.value) return
  editingId.value = group.id
  if (editingGroup.value) showForm.value = true
}
// 取り直しに失敗した・編集中のグループが消えたときは、ダイアログを閉じる（新規作成に化けさせない）。
watch([loadFailed, generation], () => {
  if (loadFailed.value || (editingId.value !== null && !editingGroup.value)) closeForm()
})
watch([orgSlug, canViewPermissionGroups], () => { closeForm(); void load() }, { immediate: true, flush: 'sync' })

watch(
  [roleName, canViewPermissionGroups],
  () => {
    if (roleName.value && !canViewPermissionGroups.value) {
      navigateTo(`/organizations/${orgSlug.value}`)
    }
  },
  { immediate: true },
)
</script>

<template>
  <div v-if="canViewPermissionGroups" class="mt-4 space-y-4">
    <Message v-if="!editable" severity="info" data-testid="permission-groups-admin-only-notice">{{ t('teamAffiliations.permission_groups.org_admin_only_notice') }}</Message>
    <Button v-if="editable" :label="t('teamAffiliations.permission_groups.create')" data-testid="permission-group-create" @click="openCreate" />
    <Message v-if="loadFailed" severity="error">{{ t('teamAffiliations.permission_groups.load_error') }} <Button :label="t('loadErrorState.retry')" @click="load" /></Message>
    <LoadingBounce v-else-if="loading" />
    <OrgPermissionGroupList v-else :groups="groups" :editable="editable" @edit="openEdit" />
    <TeamPermissionGroupFormDialog v-if="editable" v-model:visible="showForm" scope-type="organization" :team-slug="orgSlug" :team-id="org?.numericId ?? null" :group="editingGroup" :can-grant-admin-only="canGrantAdminOnlyPermissions" :groups-view="view" :groups-loading="loading" :generation="generation" :reload-since="reloadSince" @saved="load" @reload="load" />
  </div>
</template>
