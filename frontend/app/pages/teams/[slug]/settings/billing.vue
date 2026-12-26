<script setup lang="ts">
/**
 * F20.1 U-3: チーム課金管理タブ。
 * 閲覧はメンバー以上、操作（プラン変更・解約）は ADMIN のみ（BE 認可と一致）。
 */
import { isScopeNotFound } from '~/utils/loadError'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { t } = useI18n()
const { isAdmin, isMember, loading: roleLoading, roleResolved, loadPermissions } = useRoleAccess('team', teamSlug)
const roleFailure = shallowRef<{ error: unknown } | null>(null)
const showHelp = ref(false)

async function loadBillingRole() {
  roleFailure.value = null
  const result = await loadPermissions()
  if (!result.ok) roleFailure.value = { error: result.error }
}
onGateOk(loadBillingRole)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <PageLoading v-else-if="roleLoading || !roleResolved" />
    <ScopeNotFound v-else-if="roleFailure && isScopeNotFound(roleFailure.error)" />
    <DashboardErrorState v-else-if="roleFailure" :error="roleFailure.error" @retry="loadBillingRole" />
    <ScopeNotFound v-else-if="!isMember" />
    <template v-else>
      <div class="mx-auto max-w-3xl p-4">
        <PageHeader :title="t('billing.manage.teamTitle')" help @help="showHelp = true" />
        <BillingHelpDialog v-model:visible="showHelp" variant="manage" />

        <BillingManagePanel scope-kind="TEAM" :scope-id="teamSlug" :can-manage="isAdmin" />

        <div class="mt-6">
          <BetaPerkSection scope-kind="TEAM" :scope-id="teamSlug" />
        </div>
      </div>
    </template>
  </div>
</template>
