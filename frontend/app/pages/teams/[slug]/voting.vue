<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })
const route = useRoute()
const slug = computed(() => String(route.params.slug))
// チーム配下の全画面は共通ゲート（useTeamAccessGate）を先に通す。403/404/判定中/通信失敗の間は本文 API を呼ばない。
const { team, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(slug)
const voting = useVotingSessions('TEAM', slug, computed(() => team.value?.numericId))
onGateOk(() => voting.load())
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="slug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <VotingSessionList v-else scope-type="TEAM" :slug="slug" :controller="voting" />
  </div>
</template>
