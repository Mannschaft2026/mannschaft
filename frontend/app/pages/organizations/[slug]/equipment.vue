<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth' })
const route = useRoute()
const orgSlug = String(route.params.slug)
const { canManageScope, loadPermissions } = useRoleAccess('organization', orgSlug)

const selectedEquipmentId = ref<number | null>(null)
const listRef = ref<{ refresh: () => void } | null>(null)
const loading = ref(true)

onMounted(async () => {
  try {
    await loadPermissions()
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <PageLoading v-if="loading" />
  <div v-else>
    <EquipmentList
      ref="listRef"
      scope-type="organization"
      :scope-id="orgSlug"
      :can-manage="canManageScope"
      scope-not-found-on-denied
      @select="selectedEquipmentId = $event.id"
    />
    <EquipmentDetail v-if="selectedEquipmentId !== null" scope-type="organization" :scope-id="orgSlug" :equipment-id="selectedEquipmentId" :can-manage="canManageScope" @changed="listRef?.refresh()" @close="selectedEquipmentId = null; listRef?.refresh()" />
  </div>
</template>
