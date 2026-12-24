<script setup lang="ts">
import { EXTENDED_SCOPE_PROFILE_COMPONENTS } from '~/utils/extendedScopeWidgets'
import type { SocialProfile } from '~/types/social-profile'

definePageMeta({ middleware: 'auth' })

const extendedScopeOpen = useExtendedScopeOpen()
const ExtendedPersonReportDialog = EXTENDED_SCOPE_PROFILE_COMPONENTS['person-report-dialog']
const route = useRoute()
const handle = computed(() => route.params.handle as string)
const socialApi = useSocialProfileApi()
const { handleError } = useErrorHandler()
const loadError = shallowRef<unknown>(null)

const profile = ref<SocialProfile | null>(null)
const loading = ref(true)
const activeTab = ref('0')

let profileRequest = 0
async function loadProfile() {
  const request = ++profileRequest
  profile.value = null
  loadError.value = null
  activeTab.value = '0'
  loading.value = true
  try {
    const result = await socialApi.getByHandle(handle.value)
    if (request === profileRequest) profile.value = result
  } catch (error) {
    if (request === profileRequest) {
      loadError.value = error
      handleError(error)
    }
  } finally {
    if (request === profileRequest) loading.value = false
  }
}

onMounted(loadProfile)
watch(handle, loadProfile)
onBeforeUnmount(() => { profileRequest++ })
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <ExtendedPersonReportDialog v-if="profile && extendedScopeOpen" :key="handle" target-type="SOCIAL_PROFILE" :target-key="handle" />
    <PageLoading v-if="loading" />

    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="loadProfile" />

    <template v-else-if="profile">
      <div class="mb-6 flex items-center gap-6">
        <img
          v-if="profile.avatarUrl"
          :src="profile.avatarUrl"
          alt=""
          class="h-24 w-24 rounded-full object-cover"
        >
        <div
          v-else
          class="flex h-24 w-24 items-center justify-center rounded-full bg-primary/10 text-3xl text-primary"
        >
          <i class="pi pi-user" />
        </div>
        <div class="flex-1">
          <h1 class="text-2xl font-bold">{{ profile.displayName }}</h1>
          <p class="text-surface-500">@{{ profile.handle }}</p>
          <p v-if="profile.bio" class="mt-2 text-sm">{{ profile.bio }}</p>
          <div v-if="profile.userId" class="mt-3 flex items-center gap-4">
            <GuardedLink
              :to="`/users/${profile.userId}/followers`"
              class="text-sm hover:underline"
            >
              <strong>{{ profile.followerCount }}</strong> {{ $t('label.followers') }}
            </GuardedLink>
            <GuardedLink
              :to="`/users/${profile.userId}/following`"
              class="text-sm hover:underline"
            >
              <strong>{{ profile.followingCount }}</strong> {{ $t('label.following') }}
            </GuardedLink>
          </div>
        </div>
      </div>

      <Tabs v-if="profile.userId" v-model:value="activeTab">
        <TabList>
          <Tab value="0">{{ $t('label.followers') }}</Tab>
          <Tab value="1">{{ $t('label.following') }}</Tab>
        </TabList>
        <TabPanels>
          <TabPanel value="0">
            <FollowerList :key="`${handle}-followers`" mode="followers" :user-id="profile.userId" />
          </TabPanel>
          <TabPanel value="1">
            <FollowerList :key="`${handle}-following`" mode="following" :user-id="profile.userId" />
          </TabPanel>
        </TabPanels>
      </Tabs>
    </template>

    <DashboardEmptyState v-else icon="pi pi-user" :message="$t('label.followTargetUnavailable')" />
  </div>
</template>
