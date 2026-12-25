<script setup lang="ts">
import type { SpotlightItem } from '~/composables/useSpotlightApi'

withDefaults(defineProps<{ active?: boolean }>(), { active: true })

const authStore = useAuthStore()
const teamStore = useTeamStore()
const orgStore = useOrganizationStore()
const stopInitialActionSharing = provideInitialPersonalActionRequired()
const greeting = useGreeting()
const timedMessage = useTimedMessage()
const hasFamilyTeam = computed(() => teamStore.myTeams.some((team) => team.template === 'FAMILY'))
const hasAdminOrDeputyRole = computed(() =>
  teamStore.myTeams.some(
    (team) => team.role === 'ADMIN' || team.role === 'DEPUTY_ADMIN',
  ),
)

const showTeamCreateDialog = ref(false)
const showOrgCreateDialog = ref(false)
const showConfig = ref(false)
const mountedDialogs = reactive({ team: false, organization: false, config: false })
watch([showTeamCreateDialog, showOrgCreateDialog, showConfig], ([team, organization, config]) => {
  mountedDialogs.team ||= team
  mountedDialogs.organization ||= organization
  mountedDialogs.config ||= config
  if (config) stopInitialActionSharing?.()
})
const collapsedKeys = ref<Set<string>>(new Set())
const { sortedWidgets, visibleWidgets, isVisible, toggleWidget, reorder, ready } =
  useDashboardWidgets('personal')

const spotlightApi = useSpotlightApi()
// 広告枠は範囲外（先行リリース A4-5 T2）。閉鎖・未取得・取得失敗では描かず、取得もしない（fail-closed）。
const scopeOpen = useExtendedScopeOpen()
const spotlightItems = ref<SpotlightItem[]>([])
const spotlightPrimary = computed(() => spotlightItems.value[0])
const spotlightSecondary = computed(() => spotlightItems.value[1])

async function loadSpotlight() {
  if (!scopeOpen.value) {
    spotlightItems.value = []
    return
  }
  spotlightItems.value = await spotlightApi.fetchContent('DASHBOARD_TILE', 2, {
    scopeType: 'PERSONAL',
  })
}

function toggleCollapse(key: string) {
  const next = new Set(collapsedKeys.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  collapsedKeys.value = next
}

function onTeamCreated() {
  teamStore.fetchMyTeams()
}
function onOrgCreated() {
  orgStore.fetchMyOrganizations()
}

// 閉鎖状態が後から確定したとき（未取得→開／開→閉）に追従する
watch(scopeOpen, () => {
  void loadSpotlight()
})

onMounted(() => {
  void loadSpotlight()
  nextTick(() => {
    if (window.innerWidth < 768)
      collapsedKeys.value = new Set(visibleWidgets.value.map((widget) => widget.key))
  })
})
</script>

<template>
  <div>
    <div class="mb-6 flex items-start justify-between gap-4">
      <div>
        <h1 class="text-2xl font-bold text-surface-800 dark:text-surface-100">
          {{ $t('dashboardPersonal.greetingNamed', { greeting, name: authStore.currentUser?.fullName ?? $t('dashboardPersonal.defaultUserName') }) }}
        </h1>
        <p class="mt-1 text-sm text-surface-500">{{ timedMessage }}</p>
      </div>
    </div>
    <div class="mb-2 flex flex-wrap items-center justify-end gap-2">
      <NuxtLink
        to="/settings/contact-invite-tokens"
        class="mr-auto inline-flex min-h-11 min-w-11 max-w-full items-center gap-2 rounded-lg px-3 py-2 text-sm font-medium leading-normal text-primary hover:bg-primary-50 dark:hover:bg-primary-950"
      >
        <i class="pi pi-qrcode shrink-0" aria-hidden="true" />
        <span class="min-w-0 break-words">{{ $t('contact_invite.my_qr') }}</span>
      </NuxtLink>
      <Button
        :label="$t('dashboard.widget_settings.config_button')"
        class="!min-h-11 !min-w-11 shrink-0"
        icon="pi pi-cog"
        text
        size="small"
        @click="showConfig = true"
      />
    </div>

    <WidgetCommandCenter />
    <div v-if="hasFamilyTeam" class="mb-4"><WidgetFamilyHub /></div>

    <div v-if="!ready" class="mb-8 space-y-3" aria-busy="true">
      <Skeleton height="7rem" /><Skeleton height="3.5rem" /><Skeleton height="3.5rem" />
    </div>
    <template v-else>
      <DashboardPersonalAccordion
        :widgets="visibleWidgets"
        :active="active"
        :collapsed-keys="collapsedKeys"
        class="mb-8"
        @toggle-collapse="toggleCollapse"
        @configure="showConfig = true"
      />
    </template>

    <div v-if="hasAdminOrDeputyRole" class="mb-4"><WidgetAdminBusinessAlert /></div>
    <WidgetSpotlightPrimary v-if="scopeOpen && spotlightPrimary" class="mb-4" :item="spotlightPrimary" />
    <WidgetSpotlightSecondary v-if="scopeOpen && spotlightSecondary" class="mb-4" :item="spotlightSecondary" />

    <div class="mt-8 grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3">
      <div
        class="rounded-xl border border-dashed border-surface-300 bg-surface-50 p-6 dark:border-surface-600 dark:bg-surface-800"
      >
        <div class="mb-3 flex items-center gap-2">
          <i class="pi pi-search text-primary" />
          <h2 class="text-lg font-semibold">{{ $t('dashboard.personal.find_team_title') }}</h2>
        </div>
        <p class="mb-4 text-sm text-surface-500">
          {{
            $t(scopeOpen
              ? 'dashboard.personal.find_team_description'
              : 'dashboard.personal.find_team_description_closed')
          }}
        </p>
        <div class="flex flex-wrap gap-3">
          <Button
            :label="$t('dashboard.personal.find_team_button')"
            icon="pi pi-users"
            outlined
            @click="navigateTo('/teams')"
          /><Button
            :label="$t('dashboard.personal.find_org_button')"
            icon="pi pi-building"
            outlined
            @click="navigateTo('/organizations')"
          />
        </div>
      </div>
      <div
        class="rounded-xl border border-dashed border-surface-300 bg-surface-50 p-6 dark:border-surface-600 dark:bg-surface-800"
      >
        <div class="mb-3 flex items-center gap-2">
          <i class="pi pi-plus-circle text-primary" />
          <h2 class="text-lg font-semibold">{{ $t('dashboard.personal.create_team_title') }}</h2>
        </div>
        <p class="mb-4 text-sm text-surface-500">
          {{ $t('dashboard.personal.create_team_description') }}
        </p>
        <div class="flex flex-wrap gap-3">
          <Button
            :label="$t('dashboard.personal.create_team_button')"
            icon="pi pi-users"
            outlined
            @click="showTeamCreateDialog = true"
          /><Button
            :label="$t('dashboard.personal.create_org_button')"
            icon="pi pi-building"
            outlined
            @click="showOrgCreateDialog = true"
          />
        </div>
      </div>
    </div>

    <LazyEntityCreateDialog
      v-if="mountedDialogs.team"
      entity-type="team"
      :visible="showTeamCreateDialog"
      @update:visible="showTeamCreateDialog = $event"
      @created="onTeamCreated"
    />
    <LazyEntityCreateDialog
      v-if="mountedDialogs.organization"
      entity-type="organization"
      :visible="showOrgCreateDialog"
      @update:visible="showOrgCreateDialog = $event"
      @created="onOrgCreated"
    />
    <LazyDashboardConfigDialog
      v-if="mountedDialogs.config"
      v-model:visible="showConfig"
      :widgets="sortedWidgets"
      :is-visible="isVisible"
      @toggle="toggleWidget"
      @reorder="reorder"
    />
  </div>
</template>
