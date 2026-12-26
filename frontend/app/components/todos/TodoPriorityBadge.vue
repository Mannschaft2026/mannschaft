<script setup lang="ts">
defineProps<{
  priority: string
}>()

const config: Record<string, { severity: string; icon: string }> = {
  LOW: { severity: 'secondary', icon: 'pi pi-chevron-down' },
  MEDIUM: { severity: 'info', icon: 'pi pi-minus' },
  HIGH: { severity: 'warn', icon: 'pi pi-chevron-up' },
  URGENT: { severity: 'danger', icon: 'pi pi-exclamation-triangle' },
}
</script>

<template>
  <Tag
    class="whitespace-nowrap"
    :value="config[priority] ? $t(`todo.priorityValue.${priority}`) : priority"
    :severity="config[priority]?.severity ?? 'secondary'"
    :icon="config[priority]?.icon"
    rounded
  />
</template>
