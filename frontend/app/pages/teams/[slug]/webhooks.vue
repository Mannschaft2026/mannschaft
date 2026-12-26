<script setup lang="ts">
/**
 * Webhook / APIキー管理（チーム）。
 *
 * 管理者専用。判定は組織の画面（middleware/org-role-guard）と同じ isAdmin で、ADMIN 以外には権限を示唆しない
 * 共通の「見つかりません」を出し、タブを描かない（＝ Webhook の API を呼ばない）。
 * 権限の取得失敗（5xx・通信断）は権限なしに倒さず、再試行できるエラーにする。
 */
import { isScopeNotFound } from '~/utils/loadError'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdmin, loading: roleLoading, roleResolved, roleLoadFailed, loadPermissions } = useRoleAccess('team', teamSlug)
const roleError = shallowRef<unknown>()

async function loadRole() {
  roleError.value = undefined
  const result = await loadPermissions()
  if (!result.ok) roleError.value = result.error
}
onGateOk(loadRole)

// ===== タブ =====
const activeTab = ref(0)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <PageLoading v-else-if="roleLoading || !roleResolved" />
    <ScopeNotFound v-else-if="roleLoadFailed && isScopeNotFound(roleError)" />
    <DashboardErrorState v-else-if="roleLoadFailed" :error="roleError" @retry="loadRole" />
    <ScopeNotFound v-else-if="!isAdmin" />
    <template v-else>
      <div>
        <div class="mb-4 flex items-center gap-3">
          <PageHeader :title="$t('webhook.common.title')" />
        </div>

        <Tabs v-model:value="activeTab">
          <TabList>
            <Tab :value="0">{{ $t('webhook.common.tab_outgoing') }}</Tab>
            <Tab :value="1">{{ $t('webhook.common.tab_incoming') }}</Tab>
            <Tab :value="2">{{ $t('webhook.common.tab_api_keys') }}</Tab>
          </TabList>

          <TabPanels>
            <TabPanel :value="0">
              <WebhookOutgoingTab scope-type="TEAM" :scope-id="teamSlug" />
            </TabPanel>

            <TabPanel :value="1">
              <WebhookIncomingTab scope-type="TEAM" :scope-id="teamSlug" />
            </TabPanel>

            <TabPanel :value="2">
              <WebhookApiKeyTab scope-type="TEAM" :scope-id="teamSlug" />
            </TabPanel>
          </TabPanels>
        </Tabs>
      </div>
    </template>
  </div>
</template>
