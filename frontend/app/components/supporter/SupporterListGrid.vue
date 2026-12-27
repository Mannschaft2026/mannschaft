<script setup lang="ts">
import type { SupporterItem } from '~/composables/useSupporterManagement'

defineProps<{
  supporters: SupporterItem[]
  loading: boolean
}>()

const { formatDate } = useDatetime()
</script>

<template>
  <div class="rounded-lg border p-4">
    <h3 class="mb-3 font-semibold">
      {{ $t('scope_detail.supporters.list_title') }}
      <span class="ml-1 text-sm font-normal text-gray-500">{{ $t('scope_detail.supporters.list_count', { count: supporters.length }) }}</span>
    </h3>
    <div v-if="loading" class="flex justify-center py-6">
      <LoadingBounce />
    </div>
    <div
      v-else-if="supporters.length === 0"
      class="rounded-lg border border-dashed border-gray-300 py-8 text-center text-sm text-gray-500"
    >
      <i class="pi pi-heart mb-2 text-2xl" />
      <p>{{ $t('scope_detail.supporters.list_empty') }}</p>
    </div>
    <div v-else class="grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-3">
      <div
        v-for="supporter in supporters"
        :key="supporter.userId"
        class="flex items-center gap-3 rounded-lg border p-3"
      >
        <Avatar
          :image="supporter.avatarUrl ?? undefined"
          :label="supporter.avatarUrl ? undefined : supporter.fullName.charAt(0)"
          shape="circle"
        />
        <div class="min-w-0 flex-1">
          <p class="truncate font-medium">{{ supporter.fullName }}</p>
          <p class="text-xs text-gray-400">{{ $t('scope_detail.supporters.since', { date: formatDate(supporter.followedAt) }) }}</p>
        </div>
      </div>
    </div>
  </div>
</template>
