<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth', key: route => route.path })
const route = useRoute()
const slug = computed(() => String(route.params.slug))
const { team, state, error, load } = useTeamAccessGate(slug)
</script>

<template>
  <div>
    <PageLoading v-if="state === 'loading'" />
    <ScopeDeniedEntry v-else-if="state === 'notFound'" scope-type="TEAM" :slug="slug" />
    <DashboardErrorState v-else-if="state === 'error'" :error="error" @retry="load" />
    <RecruitmentManagementPage
      v-else-if="team"
      scope="TEAM"
      :slug="slug"
      :team-numeric-id="team.numericId"
      kind="templates"
    />
  </div>
</template>
