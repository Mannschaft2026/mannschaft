<script setup lang="ts">
import { ref } from 'vue'
import type { RecruitmentListingSummaryResponse } from '~/types/recruitment'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
const api = useRecruitmentApi()
const { error } = useNotification()

const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { canCreate, access: { canManageScope, loadPermissions } } = useRecruitmentCreateAccess('team', teamSlug)
const listings = ref<RecruitmentListingSummaryResponse[]>([])
const loading = ref(false)
const status = ref<string | undefined>(undefined)

async function load() {
  loading.value = true
  try {
    const result = await api.listTeamListings(teamSlug.value, { status: status.value })
    listings.value = result.data
  } catch (e) {
    error(String(e))
  } finally {
    loading.value = false
  }
}

function goToCreate() {
  router.push(`/teams/${teamSlug.value}/recruitment-listings/new`)
}

function goToDetail(id: number) {
  router.push(`/recruitment-listings/${id}`)
}

onGateOk(() => {
  void load()
  void loadPermissions()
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
  <div class="container mx-auto max-w-4xl p-4">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="t('recruitment.page.teamRecruitmentListings')" />
      <Button v-if="canCreate" :label="t('recruitment.action.create')" icon="pi pi-plus" @click="goToCreate" />
    </div>

    <!--
      テンプレートの管理は募集の管理と同じ門（canCreate = BE の canManageRecruitments。CMP-261217-1436）。
      キャンセルポリシーの管理は引き続き ADMIN・DEPUTY_ADMIN のロールで認可する（F03.11 §13。別件で見直す）。
    -->
    <nav v-if="canCreate || canManageScope" :aria-label="t('recruitment.management.manage')" class="mb-4 flex flex-wrap gap-x-4 gap-y-1">
      <NuxtLink v-if="canCreate" :to="`/teams/${teamSlug}/recruitment-templates`" data-testid="recruitment-nav-templates" class="inline-flex min-h-11 items-center text-primary hover:underline">
        {{ t('recruitment.management.templates') }}
      </NuxtLink>
      <NuxtLink v-if="canManageScope" :to="`/teams/${teamSlug}/cancellation-policies`" data-testid="recruitment-nav-policies" class="inline-flex min-h-11 items-center text-primary hover:underline">
        {{ t('recruitment.management.policies') }}
      </NuxtLink>
    </nav>

    <div v-if="loading" class="flex justify-center p-8">
      <LoadingBounce />
    </div>

    <DashboardEmptyState
      v-else-if="listings.length === 0"
      icon="pi pi-users"
      :message="t('recruitment.label.noListings')"
    />

    <div v-else class="flex flex-col gap-3">
      <div
        v-for="listing in listings"
        :key="listing.id"
        class="cursor-pointer"
        @click="goToDetail(listing.id)"
      >
        <RecruitmentListingCard :listing="listing" />
      </div>
    </div>
  </div>
    </template>
  </div>
</template>
