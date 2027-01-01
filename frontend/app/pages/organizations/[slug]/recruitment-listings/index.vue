<script setup lang="ts">
import type { RecruitmentListingSummaryResponse } from '~/types/recruitment'

definePageMeta({ layout: 'organization', middleware: 'auth' })

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
const recruitmentApi = useRecruitmentApi()
const { resolveOrganizationNumericId } = useOrganizationNumericId()
const { error } = useNotification()

const orgSlug = computed(() => String(route.params.slug))
const { canCreate, access: { loadPermissions } } = useRecruitmentCreateAccess('organization', orgSlug)
const listings = ref<RecruitmentListingSummaryResponse[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const orgNumericId = await resolveOrganizationNumericId(orgSlug.value)
    const result = await recruitmentApi.listOrganizationListings(orgNumericId)
    listings.value = result.data
  } catch (e) {
    error(String(e))
  } finally {
    loading.value = false
  }
}

function goToCreate() {
  void router.push(`/organizations/${orgSlug.value}/recruitment-listings/new`)
}

function goToDetail(id: number) {
  void router.push(`/recruitment-listings/${id}`)
}

onMounted(() => {
  void load()
  void loadPermissions()
})
</script>

<template>
  <div class="container mx-auto max-w-4xl p-4">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="t('recruitment.page.teamRecruitmentListings')" />
      <Button v-if="canCreate" :label="t('recruitment.action.create')" icon="pi pi-plus" @click="goToCreate" />
    </div>

    <!-- テンプレートの管理は募集の管理と同じ門（canCreate = BE の canManageRecruitments。CMP-261217-1436） -->
    <nav v-if="canCreate" :aria-label="t('recruitment.management.manage')" class="mb-4 flex flex-wrap gap-x-4 gap-y-1">
      <NuxtLink :to="`/organizations/${orgSlug}/recruitment-templates`" data-testid="recruitment-nav-templates" class="inline-flex min-h-11 items-center text-primary hover:underline">
        {{ t('recruitment.management.templates') }}
      </NuxtLink>
    </nav>

    <div v-if="loading" class="flex justify-center p-8"><LoadingBounce /></div>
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
