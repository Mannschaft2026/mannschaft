<script setup lang="ts">
import type {
  PresenceStatusResponse,
  PresenceEventResponse,
  PresenceStatsResponse,
} from '~/types/presence'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { loadPermissions } = useRoleAccess('team', teamSlug)
const presenceApi = usePresenceApi()
const { showError } = useNotification()
const { formatDateTime } = useDatetime()

const statuses = ref<PresenceStatusResponse[]>([])
const historyList = ref<PresenceEventResponse[]>([])
const stats = ref<PresenceStatsResponse | null>(null)
const loading = ref(true)
const activeTab = ref(0)

// 外出フォーム
const showGoingOutDialog = ref(false)
const destination = ref('')
const expectedReturnAt = ref('')
const goingOutMessage = ref('')

// 帰宅フォーム
const homeMessage = ref('')

async function loadStatus() {
  loading.value = true
  try {
    const res = await presenceApi.getStatus(teamSlug)
    statuses.value = res.data
  } catch {
    showError(t('familyTeam.presence.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadHistory() {
  try {
    const res = await presenceApi.getHistory(teamSlug)
    historyList.value = res.data
  } catch {
    showError(t('familyTeam.common.history_load_failed'))
  }
}

async function loadStats() {
  try {
    const res = await presenceApi.getStats(teamSlug)
    stats.value = res.data
  } catch {
    showError(t('familyTeam.presence.stats_load_failed'))
  }
}

function openGoingOut() {
  destination.value = ''
  expectedReturnAt.value = ''
  goingOutMessage.value = ''
  showGoingOutDialog.value = true
}

async function submitGoingOut() {
  try {
    const body: Record<string, unknown> = {}
    if (destination.value) body.destination = destination.value
    if (expectedReturnAt.value) body.expectedReturnAt = expectedReturnAt.value
    if (goingOutMessage.value) body.message = goingOutMessage.value
    await presenceApi.goingOut(teamSlug, body as Record<string, unknown>)
    showGoingOutDialog.value = false
    await loadStatus()
  } catch {
    showError(t('familyTeam.presence.going_out_failed'))
  }
}

async function submitHome() {
  try {
    await presenceApi.goHome(teamSlug, homeMessage.value ? { message: homeMessage.value } : undefined)
    homeMessage.value = ''
    await loadStatus()
  } catch {
    showError(t('familyTeam.presence.home_failed'))
  }
}

function statusColor(status: string): string {
  switch (status) {
    case 'HOME':
      return 'text-green-500'
    case 'GOING_OUT':
      return 'text-orange-500'
    default:
      return 'text-surface-400'
  }
}

function statusLabel(status: string): string {
  switch (status) {
    case 'HOME':
      return t('familyTeam.presence.status.HOME')
    case 'GOING_OUT':
      return t('familyTeam.presence.status.GOING_OUT')
    case 'UNKNOWN':
      return t('familyTeam.presence.status.UNKNOWN')
    default:
      return status
  }
}

onGateOk(async () => {
  await loadPermissions()
  await loadStatus()
})

watch(activeTab, (tab) => {
  if (tab === 1) loadHistory()
  if (tab === 2) loadStats()
})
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
      <PageHeader :title="$t('familyTeam.presence.title')" />
      <div class="flex gap-2">
        <Button :label="$t('familyTeam.presence.go_out')" icon="pi pi-sign-out" severity="warn" class="shrink-0 whitespace-nowrap" @click="openGoingOut" />
        <Button :label="$t('familyTeam.presence.go_home')" icon="pi pi-home" severity="success" class="shrink-0 whitespace-nowrap" @click="submitHome" />
      </div>
    </div>

    <Tabs v-model:value="activeTab">
      <TabList>
        <Tab :value="0">{{ $t('familyTeam.presence.tab_status') }}</Tab>
        <Tab :value="1">{{ $t('familyTeam.presence.tab_history') }}</Tab>
        <Tab :value="2">{{ $t('familyTeam.presence.tab_stats') }}</Tab>
      </TabList>
      <TabPanels>
        <TabPanel :value="0">
          <PageLoading v-if="loading" size="40px" />
          <div v-else class="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
            <SectionCard
              v-for="s in statuses"
              :key="s.user.id"
            >
              <div class="flex items-center gap-3">
                <div
                  class="flex size-10 items-center justify-center rounded-full bg-surface-100 dark:bg-surface-700"
                >
                  <i class="pi pi-user text-surface-500" />
                </div>
                <div>
                  <p class="font-semibold">{{ s.user.displayName }}</p>
                  <p class="text-sm font-medium" :class="statusColor(s.status)">
                    {{ statusLabel(s.status) }}
                  </p>
                </div>
              </div>
              <div v-if="s.destination" class="mt-2 text-sm text-surface-500">
                <i class="pi pi-map-marker mr-1" />{{ s.destination }}
              </div>
              <div v-if="s.expectedReturnAt" class="mt-1 text-xs text-surface-400">
                {{ $t('familyTeam.presence.expected_return_value', { datetime: formatDateTime(s.expectedReturnAt) }) }}
              </div>
            </SectionCard>
            <DashboardEmptyState
              v-if="statuses.length === 0"
              icon="pi pi-users"
              :message="$t('familyTeam.presence.empty')"
              class="col-span-full"
            />
          </div>
        </TabPanel>

        <TabPanel :value="1">
          <div class="flex flex-col gap-2">
            <div
              v-for="event in historyList"
              :key="event.id"
              class="flex items-center justify-between rounded-lg border border-surface-100 p-3 dark:border-surface-600"
            >
              <div class="flex items-center gap-3">
                <Tag
                  :value="event.eventType === 'GOING_OUT' ? $t('familyTeam.presence.event.GOING_OUT') : $t('familyTeam.presence.event.HOME')"
                  :severity="event.eventType === 'GOING_OUT' ? 'warn' : 'success'"
                />
                <div>
                  <p class="font-medium">{{ event.user.displayName }}</p>
                  <p v-if="event.destination" class="text-sm text-surface-500">
                    {{ event.destination }}
                  </p>
                  <p v-if="event.message" class="text-sm text-surface-400">{{ event.message }}</p>
                </div>
              </div>
              <span class="text-xs text-surface-400">{{
                formatDateTime(event.createdAt)
              }}</span>
            </div>
            <div v-if="historyList.length === 0" class="py-8 text-center text-surface-400">
              {{ $t('familyTeam.common.history_empty') }}
            </div>
          </div>
        </TabPanel>

        <TabPanel :value="2">
          <div v-if="stats" class="space-y-4">
            <div class="grid gap-4 sm:grid-cols-4">
              <SectionCard>
                <p class="text-xs text-surface-400">{{ $t('familyTeam.presence.stats.total') }}</p>
                <p class="text-2xl font-bold">{{ stats.totalEvents }}</p>
              </SectionCard>
              <SectionCard>
                <p class="text-xs text-surface-400">{{ $t('familyTeam.presence.stats.going_out') }}</p>
                <p class="text-2xl font-bold text-orange-500">{{ stats.totalGoingOutEvents }}</p>
              </SectionCard>
              <SectionCard>
                <p class="text-xs text-surface-400">{{ $t('familyTeam.presence.stats.home') }}</p>
                <p class="text-2xl font-bold text-green-500">{{ stats.totalHomeEvents }}</p>
              </SectionCard>
              <SectionCard>
                <p class="text-xs text-surface-400">{{ $t('familyTeam.presence.stats.overdue') }}</p>
                <p class="text-2xl font-bold text-red-500">{{ stats.overdueCount }}</p>
              </SectionCard>
            </div>

            <div v-if="stats.memberStats.length > 0">
              <h3 class="mb-2 font-semibold">{{ $t('familyTeam.presence.stats.by_member') }}</h3>
              <DataTable :value="stats.memberStats" striped-rows>
                <Column field="userId" :header="$t('familyTeam.presence.stats.user_id')" />
                <Column field="goingOutCount" :header="$t('familyTeam.presence.stats.going_out_count')" />
                <Column field="homeCount" :header="$t('familyTeam.presence.stats.home_count')" />
                <Column field="overdueCount" :header="$t('familyTeam.presence.stats.overdue_count')" />
              </DataTable>
            </div>
          </div>
          <div v-else class="py-8 text-center text-surface-400">
            {{ $t('familyTeam.presence.stats.loading') }}
          </div>
        </TabPanel>
      </TabPanels>
    </Tabs>

    <!-- 外出ダイアログ -->
    <Dialog v-model:visible="showGoingOutDialog" :header="$t('familyTeam.presence.form.title')" modal class="w-full max-w-md">
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.presence.form.destination') }}</label>
          <InputText v-model="destination" class="w-full" :placeholder="$t('familyTeam.presence.form.destination_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.presence.form.expected_return') }}</label>
          <InputText v-model="expectedReturnAt" type="datetime-local" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.presence.form.message') }}</label>
          <InputText v-model="goingOutMessage" class="w-full" :placeholder="$t('familyTeam.presence.form.message_placeholder')" />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text @click="showGoingOutDialog = false" />
        <Button :label="$t('familyTeam.presence.go_out')" severity="warn" @click="submitGoingOut" />
      </template>
    </Dialog>
  </div>
    </template>
  </div>
</template>
