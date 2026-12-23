<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)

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
    <template v-else>
      <div>
        <div class="mb-4 flex items-center gap-3">
          <PageHeader title="Webhook / 外部API管理" />
        </div>

        <Tabs v-model:value="activeTab">
          <TabList>
            <Tab :value="0">送信Webhook</Tab>
            <Tab :value="1">受信Webhook</Tab>
            <Tab :value="2">APIキー</Tab>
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
