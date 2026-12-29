<script setup lang="ts">
import type { CorkboardResponse } from '~/types/corkboard'
const props = defineProps<{ scopeType: 'TEAM' | 'ORGANIZATION'; scopeId: number | null }>()
const { t } = useI18n()
const { markIfDenied } = useScopeNotFound()
const { getTeamBoards, getOrgBoards } = useCorkboardApi()
const boards = ref<CorkboardResponse[]>([])
const loading = ref(false)
const error = ref(false)
let generation = 0
async function load() {
  const id = props.scopeId
  const current = ++generation
  boards.value = []
  error.value = false
  if (id === null) {
    loading.value = false
    return
  }
  loading.value = true
  try {
    const result =
      props.scopeType === 'TEAM' ? await getTeamBoards(String(id)) : await getOrgBoards(String(id))
    if (current === generation) boards.value = result.data
  } catch (e) {
    if (current === generation && !markIfDenied(e)) error.value = true
  } finally {
    if (current === generation) loading.value = false
  }
}
watch(
  () => props.scopeId,
  () => {
    void load()
  },
  { immediate: true, flush: 'sync' },
)
onScopeDispose(() => {
  generation++
})
</script>
<template>
  <div>
    <h1 class="mb-4 text-2xl font-bold">{{ t('corkboard.listTitle') }}</h1>
    <PageLoading v-if="scopeId === null || loading" />
    <div v-else-if="error" role="alert">
      {{ t('corkboard.loadError') }} <button @click="load">{{ t('corkboard.retryList') }}</button>
    </div>
    <p v-else-if="!boards.length">{{ t('corkboard.emptyBoards') }}</p>
    <ul v-else>
      <li v-for="board in boards" :key="board.id">
        <NuxtLink :to="`/corkboard/${board.id}`">{{ board.name }}</NuxtLink>
      </li>
    </ul>
  </div>
</template>
