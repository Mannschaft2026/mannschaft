<script setup lang="ts">
/**
 * 活動統計（F06.4 §15.6・CMP-261124-0159 PR-A2）。
 *
 * 親シェルの対象外セグメント（F00 §20.5.6）のため、ページ自身がチーム詳細を先に取る（useTeamAccessGate）。
 * 403 も 404 も共通の「見つかりません」（トーストなし）。通過したらチーム詳細の numericId を scope_id に使う（slug は使わない）。
 * 管理者 UI の可否は BE の isAdminOrAbove と同じ結果になる canManageScope（me/permissions の scopeAdminOrDeputy）で決める。
 */
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { team, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { canManageScope, loadPermissions } = useRoleAccess('team', teamSlug)

const teamNumericId = computed(() => team.value?.numericId ?? null)

onGateOk(() => {
  void loadPermissions()
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <div v-else class="p-4">
      <h1 class="mb-4 text-xl font-bold">{{ $t('activity.stats.title') }}</h1>
      <ActivityStatsPanel
        v-if="teamNumericId !== null"
        scope-type="TEAM"
        :scope-id="teamNumericId"
        :can-manage="canManageScope"
      />
      <p v-else class="py-12 text-center text-surface-500">{{ $t('activity.stats.fetchError') }}</p>
    </div>
  </div>
</template>
