<script setup lang="ts">
defineProps<{
  status: string
}>()

const config: Record<string, { severity: string; icon: string }> = {
  OPEN: { severity: 'secondary', icon: 'pi pi-circle' },
  IN_PROGRESS: { severity: 'info', icon: 'pi pi-spin pi-spinner' },
  COMPLETED: { severity: 'success', icon: 'pi pi-check-circle' },
}
</script>

<template>
  <Tag
    class="whitespace-nowrap"
    :value="config[status] ? $t(`todo_page.status.${status}`) : status"
    :severity="config[status]?.severity ?? 'secondary'"
    :icon="config[status]?.icon"
    rounded
  />
</template>
