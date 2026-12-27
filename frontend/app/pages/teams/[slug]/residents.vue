<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
// 管理者・副管理者と確定するまで、居室の一覧を読み込まない
const { accessState, accessError, loadAccess, units, unitsLoading, unitsError, loadUnits } = useDwellingUnitRegistry('team', teamSlug)
const createDialogVisible = ref(false)

onGateOk(loadAccess)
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
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="t('property.residents.title')" />
      <Button
        v-if="accessState === 'allowed'"
        :label="t('property.residents.create')"
        icon="pi pi-plus"
        data-testid="dwelling-unit-create-button"
        @click="createDialogVisible = true"
      />
    </div>
    <PageLoading
      v-if="accessState === 'loading' || accessState === 'outsider' || unitsLoading"
      size="40px"
      data-testid="residents-loading"
    />
    <DashboardErrorState
      v-else-if="accessState === 'error'"
      :error="accessError ?? undefined"
      testid="residents-access-error"
      @retry="loadAccess"
    />
    <DashboardErrorState
      v-else-if="accessState === 'denied'"
      kind="forbidden"
      testid="residents-access-denied"
    />
    <DashboardErrorState
      v-else-if="unitsError"
      :error="unitsError"
      testid="dwelling-units-error-state"
      @retry="loadUnits"
    />
    <div v-else-if="units.length > 0" class="flex flex-col gap-2">
      <SectionCard v-for="u in units" :key="u.id" class="flex items-center gap-4">
        <div
          class="flex h-10 w-10 items-center justify-center rounded-lg bg-surface-100 text-sm font-bold"
        >
          {{ u.unitNumber }}
        </div>
        <div class="flex-1">
          <p class="text-sm font-medium">{{ u.unitNumber }}</p>
          <p class="text-xs text-surface-400">
            {{
              (u.residentCount ?? 0) === 0
                ? t('property.residents.vacant')
                : t('property.residents.residentCount', { count: u.residentCount ?? 0 })
            }}
          </p>
        </div>
        <Badge
          :value="
            (u.residentCount ?? 0) === 0
              ? t('property.residents.vacant')
              : t('property.residents.occupied')
          "
          :severity="(u.residentCount ?? 0) === 0 ? 'warning' : 'success'"
        />
      </SectionCard>
    </div>
    <DashboardEmptyState v-else icon="pi pi-building" :message="t('property.residents.empty')" />
    <DwellingUnitCreateDialog
      v-if="accessState === 'allowed'"
      v-model:visible="createDialogVisible"
      scope-type="team"
      :scope-id="teamSlug"
      @created="loadUnits"
    />
  </div>
    </template>
  </div>
</template>
