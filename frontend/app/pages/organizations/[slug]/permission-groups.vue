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
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import { groupListScopes, providePageFlight } from '~/composables/useViewWriteOperations'
import { useOrgShellContext } from '~/composables/useOrgShellContext'
import { fetchGroupsWithGrant, usePermissionGroupList, type ScopeGrant } from '~/composables/usePermissionGroupList'
import { useDialogRetention, useRetainedRow } from '~/composables/useDialogRetention'

definePageMeta({
  middleware: ['auth', 'org-role-guard'],
  // 直リンク防御（org-role-guard）の閲覧基準を ADMIN 限定から「組織の ADMIN・DEPUTY_ADMIN」に広げる（このページだけ）。
  // SYSTEM_ADMIN 単独・MEMBER・部外者は従来どおり拒否（CMP-261211-1354 実機E2E）
  orgRoleGuardAllowsScopeDeputy: true,
  layout: 'default',
})

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { permissionsLoading, roleName, org, canGrantAdminOnlyPermissions, canViewPermissionGroups } = useOrgShellContext()
const { t } = useI18n()
const api = useOrganizationApi()
const rawApi = useApi()
type GroupRow = Awaited<ReturnType<typeof api.getPermissionGroupsWithView>>['data']['data'][number]
const { groups, extra, view, loading, reloading, loadFailed, generation, loadError, losses, load, reloadSince } = usePermissionGroupList<GroupRow, ScopeGrant>(
  (_, onLost) => fetchGroupsWithGrant(rawApi, 'organizations', orgSlug.value, () => api.getPermissionGroupsWithView(orgSlug.value), onLost),
  () => canViewPermissionGroups.value,
  () => groupListScopes('organization', org.value?.numericId, orgSlug.value),
)
/** 主 API(一覧)の 403/404 は、ほかの子ページと同じく「見つかりません」に寄せる(操作可否の確認は補助取得なので対象外)。 */
const { markIfDenied } = useScopeNotFound()
watch(loadError, (error) => {
  if (error) markIfDenied(error)
})

/** 表示中の一覧と同じ取得で確かめた操作可否（確認前・別の組織の値は使わない）。 */
const grant = computed(() => extra.value?.slug === orgSlug.value ? extra.value.state : undefined)
/** 作成・編集を出してよいか（組織 ADMIN 本人。SYSTEM_ADMIN 兼任者は読み取り専用）。外枠の値は取り直されないので両方で判定する。 */
const editable = computed(() => canGrantAdminOnlyPermissions.value && grant.value === 'editable')
/** このページの単一進行（書き込むのは作成・編集ダイアログ）。 */
const flight = providePageFlight()
const showForm = ref(false)
const editingId = ref<number | null>(null)

function closeForm() {
  showForm.value = false
  editingId.value = null
}
function openCreate() {
  if (!editable.value || flight.busy) return
  editingId.value = null
  showForm.value = true
}
function openEdit(group: { id: number }) {
  if (!editable.value || flight.busy) return
  editingId.value = group.id
  if (editingGroup.value) showForm.value = true
}
const dismiss = useDialogDismissal()
// 閉じるのは、操作できなくなった・対象が削除されたと確定したときだけ。取得の一時的な失敗の間は、隠して入力を保つ。
const interrupted = useDialogRetention({
  loadFailed,
  loadError,
  losses,
  grant: () => grant.value,
  revoked: () => !canGrantAdminOnlyPermissions.value,
  generation,
  onLost: (explained) => {
    if (explained) closeForm()
    else dismiss('forbidden', showForm.value, closeForm)
  },
  onConfirmed: () => {
    if (editingId.value !== null && !groups.value.some(row => row.id === editingId.value)) dismiss('gone', showForm.value, closeForm)
  },
})
const editingGroup = useRetainedRow(() => groups.value, editingId, interrupted)

watch(orgSlug, () => closeForm(), { flush: 'sync' })
watch([orgSlug, canViewPermissionGroups], () => { dismiss('forbidden', showForm.value, closeForm); void load() }, { immediate: true, flush: 'sync' })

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
    <div v-if="grant === 'failed'" class="space-y-2">
      <Message severity="error" data-testid="permission-groups-editable-error">{{ t('adminConsole.permissionGroups.editableLoadError') }}</Message>
      <Button :label="t('adminConsole.permissionGroups.editableRetry')" size="small" outlined data-testid="permission-groups-editable-retry" @click="load" />
    </div>
    <Message v-else-if="!canGrantAdminOnlyPermissions || grant === 'readonly'" severity="info" data-testid="permission-groups-admin-only-notice">{{ t('teamAffiliations.permission_groups.org_admin_only_notice') }}</Message>
    <Button v-if="editable" :label="t('teamAffiliations.permission_groups.create')" :disabled="flight.busy" data-testid="permission-group-create" @click="openCreate" />
    <Message v-if="loadFailed" severity="error" data-testid="permission-groups-load-error">{{ t('teamAffiliations.permission_groups.load_error') }} <Button :label="t('loadErrorState.retry')" @click="load" /></Message>
    <LoadingBounce v-else-if="loading" />
    <OrgPermissionGroupList v-else :groups="groups" :editable="editable" :busy="flight.busy" @edit="openEdit" />
    <TeamPermissionGroupFormDialog v-if="editable || interrupted" v-model:visible="showForm" :interrupted="interrupted" scope-type="organization" :team-slug="orgSlug" :team-id="org?.numericId ?? null" :group="editingGroup" :groups="groups" :can-grant-admin-only="editable" :groups-view="view" :groups-loading="loading" :groups-reloading="!!(reloading || permissionsLoading)" :generation="generation" :reload-since="reloadSince" @saved="load" @reload="load" />
  </div>
</template>
