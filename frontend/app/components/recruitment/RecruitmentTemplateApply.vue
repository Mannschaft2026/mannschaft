<script setup lang="ts">
import type { RecruitmentCategoryResponse, RecruitmentManagementScope } from '~/types/recruitment'
import { isScopeNotFound } from '~/utils/loadError'

const props = defineProps<{ scope: RecruitmentManagementScope; slug: string; categories: RecruitmentCategoryResponse[] }>()
const emit = defineEmits<{ 'update:saving': [saving: boolean] }>()
const teamApi = useTeamApi()
const { resolveOrganizationNumericId } = useOrganizationNumericId()
const numericId = ref<string>()
const loadError = shallowRef<unknown>(null)

async function load() {
  loadError.value = null
  numericId.value = undefined
  try {
    if (props.scope === 'TEAM') {
      const response = await teamApi.getTeam(props.slug)
      const id = response.data.numericId
      if (!id) throw new Error('Team numericId missing')
      numericId.value = String(id)
    } else {
      numericId.value = await resolveOrganizationNumericId(props.slug)
    }
  } catch (e) {
    loadError.value = e
  }
}
onMounted(load)
</script>

<template>
  <ScopeNotFound v-if="loadError && isScopeNotFound(loadError)" />
  <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
  <RecruitmentTemplateApplyForm v-else-if="numericId" :scope="scope" :scope-id="numericId" :slug="slug" :categories="categories" @update:saving="emit('update:saving', $event)" />
  <PageLoading v-else />
</template>
