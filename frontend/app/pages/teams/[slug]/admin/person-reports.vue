<script setup lang="ts">
import PersonReportAdmin from '~/components/person-report/PersonReportAdmin.vue'

definePageMeta({ layout: 'team', middleware: ['auth', 'admin-console'] })

const route = useRoute()
const slug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(slug)
</script>

<template>
  <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="slug" />
  <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
    <LoadingBounce />
  </div>
  <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
  <PersonReportAdmin v-else :key="slug" scope="teams" :slug="slug" />
</template>
