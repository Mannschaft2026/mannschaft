<script setup lang="ts">
import { providePageFlight } from '~/composables/useViewWriteOperations'
/**
 * 組織詳細「メンバー」タブ（永続シェル配下の子ルート）。
 * ヘッダ・タブは親 `pages/organizations/[slug].vue`（ScopePageShell）が常駐描画する。
 */
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import { useOrgShellContext } from '~/composables/useOrgShellContext'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const route = useRoute()
const router = useRouter()
const orgSlug = computed(() => String(route.params.slug))

const { permissionsLoading, org, isAdmin, isAdminOrDeputy, displayName, refresh, adminLens, canGrantAdminOnlyPermissions } = useOrgShellContext()
type PermissionGroupTarget = { userId: number, displayName: string, roleName: string, permissionGroups?: { id: number, name: string }[] | null, listPage?: { page: number, size: number } }
/** このページの単一進行（割当ダイアログの保存中は、ほかの割当を始めさせない）。 */
const permissionGroupFlight = providePageFlight()
/** クリックした行。開いている間の対象は、この ID で一覧の今の行を引く。 */
const clickedTarget = ref<PermissionGroupTarget | null>(null)
const memberTable = ref<{ readonly loading: boolean, refresh: () => Promise<void> , permissionGroupTargetOf: (userId: number) => PermissionGroupTarget | null } | null>(null)
const permissionGroupTarget = computed(() => {
  const clicked = clickedTarget.value
  if (!clicked) return null
  // 一覧から消えた行は、クリック時の古い値に戻さない。
  return memberTable.value?.permissionGroupTargetOf(clicked.userId) ?? null
})
const permissionGroupTargetMissing = computed(() => !!clickedTarget.value && !permissionGroupTarget.value)
const showPermissionGroups = ref(false)
const dismiss = useDialogDismissal()
// 操作できなくなるとダイアログは外れるので、黙って消さずに理由を知らせる。
watch(() => isAdmin.value && adminLens.value, (now) => {
  if (!now) dismiss('forbidden', showPermissionGroups.value, () => { showPermissionGroups.value = false })
})
function openPermissionGroups(member: PermissionGroupTarget) { if (permissionGroupFlight.busy) return; clickedTarget.value = member; showPermissionGroups.value = true }
watch(orgSlug, () => { showPermissionGroups.value = false; clickedTarget.value = null }, { flush: 'sync' })

/**
 * オーナー委譲オファーの承諾/辞退カードを表示するための offerId（`?offerId=` クエリ由来）。
 * 打診通知の actionUrl がこのディープリンク形式
 * （`/organizations/{slug}/members?offerId=...`）を指す。
 */
const offerIdFromQuery = computed<string | null>(() => {
  const v = route.query.offerId
  return typeof v === 'string' && v.length > 0 ? v : null
})

/** 承諾/辞退が確定したらクエリを除去し、ロール・権限を再取得して画面を最新化する。 */
async function onOfferResolved() {
  await refresh()
  const query = { ...route.query }
  delete query.offerId
  await router.replace({ query })
}

</script>

<template>
  <div class="mt-4">
    <TransferOwnershipOfferCard
      v-if="offerIdFromQuery"
      class="mb-4"
      scope-type="organization"
      :slug="orgSlug"
      :offer-id="offerIdFromQuery"
      :scope-name="displayName"
      @resolved="onOfferResolved"
    />
    <MemberTable
      ref="memberTable"
      scope-type="organization"
      :scope-id="orgSlug"
      :profile-scope-id="org?.numericId"
      :can-change-role="isAdminOrDeputy"
      :can-remove="isAdminOrDeputy"
      :can-assign-permission-groups="isAdmin && adminLens"
      :can-manage-assigned-members="canGrantAdminOnlyPermissions"
      :permission-groups-busy="permissionGroupFlight.busy" @assign-permission-groups="openPermissionGroups"
    />
    <TeamMemberPermissionGroupsDialog v-if="isAdmin && adminLens" v-model:visible="showPermissionGroups" scope-type="organization" :team-slug="orgSlug" :scope-id="org?.numericId ?? null" :member="permissionGroupTarget" :target-missing="permissionGroupTargetMissing" :source-reloading="!!(memberTable?.loading || permissionsLoading)" :can-grant-admin-only="canGrantAdminOnlyPermissions" @reload-target="memberTable?.refresh()" @assigned="memberTable?.refresh()" />
    <!-- オーナー委譲の打診は ADMIN 本人のみ。権限変更は相手の承諾時に行う。 -->
    <TransferOwnershipPanel
      v-if="isAdmin"
      class="mt-6"
      scope-type="organization"
      :scope-slug="orgSlug"
      :scope-name="displayName"
      @offered="refresh"
    />
  </div>
</template>
