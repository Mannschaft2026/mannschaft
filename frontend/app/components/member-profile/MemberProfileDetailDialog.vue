<script setup lang="ts">
import type { MemberProfile } from '~/types/member-profile'

const props = defineProps<{ visible: boolean, profile: MemberProfile | null }>()
const emit = defineEmits<{ 'update:visible': [value: boolean] }>()
const { t } = useI18n()
const fieldResult = computed<{ error: boolean, data: Record<string, string> }>(() => {
  if (!props.profile?.customFieldValues) return { error: false, data: {} }
  try {
    const value: unknown = JSON.parse(props.profile.customFieldValues)
    return value && typeof value === 'object' && !Array.isArray(value)
      ? { error: false, data: value as Record<string, string> }
      : { error: true, data: {} }
  } catch {
    return { error: true, data: {} }
  }
})
</script>

<template>
  <Dialog :visible="visible" :header="t('memberProfile.detail.title')" modal closable :style="{ width: 'min(36rem, 95vw)' }" @update:visible="emit('update:visible', $event)">
    <div v-if="profile" data-testid="member-profile-detail" class="space-y-3">
      <h2 class="text-lg font-semibold">{{ profile.displayName }}</h2>
      <p v-if="profile.memberNumber">{{ profile.memberNumber }}</p>
      <p v-if="profile.position">{{ profile.position }}</p>
      <p v-if="profile.bio" class="whitespace-pre-wrap">{{ profile.bio }}</p>
      <p v-if="fieldResult.error" class="text-sm text-red-500">{{ t('memberProfile.detail.fieldsError') }}</p>
      <dl v-else-if="Object.keys(fieldResult.data).length" class="grid gap-2">
        <div v-for="(value, key) in fieldResult.data" :key="key"><dt class="font-medium">{{ key }}</dt><dd>{{ value }}</dd></div>
      </dl>
    </div>
  </Dialog>
</template>
