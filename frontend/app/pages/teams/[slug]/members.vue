<script setup lang="ts">
import { providePageFlight } from '~/composables/useViewWriteOperations'
import { usePermissionGroupTarget, type MemberListSource, type PermissionGroupTarget } from '~/composables/usePermissionGroupTarget'
/**
 * チーム詳細「メンバー」タブ（永続シェル配下の子ルート）。
 * ヘッダ・タブは親 `pages/teams/[slug].vue`（ScopePageShell）が常駐描画する。
 *
 * # ネストルートとの共存
 *  `pages/teams/[slug]/members/[userId]/match-analytics.vue` が存在するため、本 `members.vue`
 *  は同時にそのネスト親レイアウトになる（Nuxt の同名ファイル+ディレクトリ規則）。
 *  そのため深いルート（/members/{userId}/…）では MemberTable ではなく <NuxtPage/> を
 *  描画してネスト子（match-analytics 等）へ委譲する。ちょうど `/members` のときだけ
 *  メンバー一覧を表示する。
 */
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import { useTeamShellContext } from '~/composables/useTeamShellContext'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const route = useRoute()
const router = useRouter()
const teamSlug = computed(() => String(route.params.slug))

const { permissionsLoading, team, isAdminOrDeputy, displayName, refresh, isAdmin, canManagePermissionGroups, canGrantAdminOnlyPermissions } = useTeamShellContext()

/** 権限グループ割当ダイアログ（F01.2.1 8-D。チーム ADMIN・管理レンズ ON のときだけ入口を出す）。 */
/** このページの単一進行（割当ダイアログの保存中は、ほかの割当を始めさせない）。 */
const permissionGroupFlight = providePageFlight()
/** クリックした行。開いている間の対象は、この ID で一覧の今の行を引く。 */
const clickedTarget = ref<PermissionGroupTarget | null>(null)
const memberTable = ref<MemberListSource | null>(null)
const { target: permissionGroupTarget, missing: permissionGroupTargetMissing, sourceFailed: permissionGroupSourceFailed }
  = usePermissionGroupTarget(memberTable, clickedTarget)
const showPermissionGroups = ref(false)
const dismiss = useDialogDismissal()
// 操作できなくなるとダイアログは外れるので、黙って消さずに理由を知らせる。
watch(canManagePermissionGroups, (now) => {
  if (!now) dismiss('forbidden', showPermissionGroups.value, () => { showPermissionGroups.value = false })
})

function openPermissionGroups(member: PermissionGroupTarget) {
  if (permissionGroupFlight.busy) return
  clickedTarget.value = member
  showPermissionGroups.value = true
}

/**
 * オーナー委譲オファーの承諾/辞退カードを表示するための offerId（`?offerId=` クエリ由来）。
 * 打診通知の actionUrl がこのディープリンク形式
 * （`/teams/{slug}/members?offerId=...`）を指す。
 */
const offerIdFromQuery = computed<string | null>(() => {
  const v = route.query.offerId
  return typeof v === 'string' && v.length > 0 ? v : null
})
/** ちょうど `/teams/{slug}/members`（ネスト子なし）か。 */
const isMembersRoot = computed<boolean>(() => {
  const last = route.path.replace(/\/+$/, '').split('/').pop() ?? ''
  return last === 'members'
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
  <div>
    <div v-if="isMembersRoot" class="mt-4">
      <TransferOwnershipOfferCard
        v-if="offerIdFromQuery"
        class="mb-4"
        scope-type="team"
        :slug="teamSlug"
        :offer-id="offerIdFromQuery"
        :scope-name="displayName"
        @resolved="onOfferResolved"
      />
      <MemberTable
        ref="memberTable"
        scope-type="team"
        :scope-id="teamSlug"
        :profile-scope-id="team?.numericId"
        :can-change-role="isAdminOrDeputy"
        :can-remove="isAdminOrDeputy"
        :can-assign-permission-groups="canManagePermissionGroups"
        :can-manage-assigned-members="canGrantAdminOnlyPermissions"
        :permission-groups-busy="permissionGroupFlight.busy" @assign-permission-groups="openPermissionGroups"
      />
      <TeamMemberPermissionGroupsDialog
        v-if="canManagePermissionGroups"
        v-model:visible="showPermissionGroups"
        :team-slug="teamSlug"
        :scope-id="team?.numericId ?? null"
        :member="permissionGroupTarget"
        :target-missing="permissionGroupTargetMissing"
        :source-failed="permissionGroupSourceFailed"
        :can-grant-admin-only="canGrantAdminOnlyPermissions"
        :source-reloading="!!(memberTable?.loading || permissionsLoading)"
        @reload-target="memberTable?.refresh()"
        @assigned="(userId: number) => memberTable?.refreshAfterWrite(userId)"
      />
      <!-- オーナー委譲の打診は ADMIN 本人のみ。権限変更は相手の承諾時に行う。 -->
      <TransferOwnershipPanel
        v-if="isAdmin"
        class="mt-6"
        scope-type="team"
        :scope-slug="teamSlug"
        :scope-name="displayName"
        @offered="refresh"
      />
    </div>
    <!-- ネスト子（/members/{userId}/match-analytics 等）へ委譲 -->
    <NuxtPage v-else />
  </div>
</template>
