<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)

const activeTab = ref(0)
const showTicketForm = ref(false)

function onTicketIssued(_ticket: { ticketNumber: string }) {
  // リロードはQueueStatusBoardのポーリングで自動反映
}

onGateOk(() => loadPermissions())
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
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('queue.title')" />
      <Button :label="$t('queue.take_ticket')" icon="pi pi-ticket" @click="showTicketForm = true" />
    </div>

    <Tabs v-model:value="activeTab">
      <TabList>
        <Tab :value="0">{{ $t('queue.tab_status') }}</Tab>
        <Tab :value="1">{{ $t('queue.counter_control') }}</Tab>
      </TabList>
      <TabPanels>
        <TabPanel :value="0">
          <QueueStatusBoard :team-id="teamSlug" />
        </TabPanel>
        <TabPanel v-if="isAdminOrDeputy" :value="1">
          <QueueAdminPanel :team-id="teamSlug" />
        </TabPanel>
      </TabPanels>
    </Tabs>

    <QueueTicketForm v-model:visible="showTicketForm" :team-id="teamSlug" @issued="onTicketIssued" />
  </div>
    </template>
  </div>
</template>
