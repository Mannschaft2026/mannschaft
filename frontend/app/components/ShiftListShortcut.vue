<script setup lang="ts">
import { useModuleApi } from '~/composables/useModuleApi'
import { useRouteAvailability } from '~/composables/useRouteAvailability'
import { useIsDesktop } from '~/composables/useIsDesktop'

const props = defineProps<{ slug?: string | null, role?: string | null, visible: boolean }>()
const { getTeamModules } = useModuleApi()
const { isRouteAvailable } = useRouteAvailability()
const { isDesktop } = useIsDesktop()
const enabled = ref(false)
const loadError = ref<{ error: unknown } | null>(null)
const path = computed(() => props.slug ? `/teams/${props.slug}/shifts` : '')
const eligible = computed(() => !isDesktop.value && !!props.slug && props.visible && ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(props.role ?? '') && isRouteAvailable(path.value))
let sequence = 0
async function load(slug: string | null | undefined, allowed: boolean) {
  const request = ++sequence
  enabled.value = false
  loadError.value = null
  if (!slug || !allowed) return
  try {
    const response = await getTeamModules(slug)
    if (request === sequence) enabled.value = response.data.some(module => module.moduleSlug === 'shift' && module.isEnabled)
  } catch (error) {
    if (request === sequence) loadError.value = { error }
  }
}
watch([() => props.slug, eligible], ([slug, allowed]) => { void load(slug, allowed) }, { immediate: true })
onUnmounted(() => { sequence++ })
</script>

<template>
  <DashboardErrorState v-if="eligible && loadError" :error="loadError.error" :show-retry="true" class="md:hidden" @retry="load(slug, eligible)" />
  <GuardedLink v-if="eligible && enabled" :to="path" class="inline-flex min-h-11 items-center rounded-lg px-4 md:hidden">
    {{ $t('teamSidebar.item.shifts') }}
  </GuardedLink>
</template>
