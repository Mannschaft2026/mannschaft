<script setup lang="ts">
import { isScopeNotFound } from '~/utils/loadError'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
/**
 * Webhook・API キーは、対象チームの ADMIN / DEPUTY_ADMIN だけが扱える（BE の checkAdminOrAbove と同じ基準）。
 * 一般メンバーと SYSTEM_ADMIN には、組織の画面と同じく「見つかりません」を出し、枠もボタンも描画しない。
 */
const { canManageScope, roleResolved, roleLoadError, loading: accessLoading, loadPermissions } = useRoleAccess('team', teamSlug)
// 403/404 は「見つかりません」。それ以外の取得失敗は権限なしと区別し、再試行できるようにする。
// ログイン利用者の切替では useRoleAccess が自分で取り直すので、結果は composable の状態から読む
const accessError = computed(() =>
  roleLoadError.value && !isScopeNotFound(roleLoadError.value) ? roleLoadError.value : null)
onGateOk(() => loadPermissions())

// ===== タブ =====
const activeTab = ref(0)
</script>

<template>
  <div>
    <ScopeNotFound v-if="gateState === 'notFound'" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <div v-else-if="!roleResolved || accessLoading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="accessError" :error="accessError" @retry="loadPermissions()" />
    <ScopeNotFound v-else-if="!canManageScope" />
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
