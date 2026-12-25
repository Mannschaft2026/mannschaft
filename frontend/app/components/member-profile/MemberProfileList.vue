<script setup lang="ts">
import type { MemberProfile } from '~/types/member-profile'

withDefaults(defineProps<{
  profiles: MemberProfile[]
  editable?: boolean
  canDelete?: boolean
  canSelfEdit?: boolean
  photoRevisions?: Record<number, number>
  currentUserId?: number | null
  /** F08.10 §G.9: 各メンバー行に試合分析リンクを出すための teamId */
  teamId?: string
}>(), { canDelete: undefined, currentUserId: null, teamId: undefined, photoRevisions: () => ({}) })

const detailVisible = ref(false)
const selectedProfile = ref<MemberProfile | null>(null)
let returnFocus: HTMLElement | null = null
function openProfile(profile: MemberProfile) {
  returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  selectedProfile.value = profile
  detailVisible.value = true
}
function restoreFocus() { returnFocus?.focus({ preventScroll: true }) }

const emit = defineEmits<{
  edit: [profile: MemberProfile]
  selfEdit: [profile: MemberProfile]
  delete: [id: number]
  create: []
}>()
</script>

<template>
  <div>
    <div v-if="editable" class="mb-4 flex justify-end">
      <Button data-testid="member-profile-create" :label="$t('memberProfile.members.add')" icon="pi pi-plus" size="small" @click="emit('create')" />
    </div>

    <div v-if="profiles.length === 0" class="py-12 text-center text-surface-500">
      <i class="pi pi-users mb-2 text-4xl" />
      <p>{{ $t('memberProfile.members.empty') }}</p>
    </div>

    <div v-else class="grid min-w-0 grid-cols-1 gap-4 md:grid-cols-2">
      <MemberProfileCard
        v-for="profile in profiles"
        :key="`${profile.id}-${photoRevisions[profile.id] ?? 0}`"
        :profile="profile"
        :editable="editable"
        :can-delete="canDelete"
        :can-self-edit="canSelfEdit"
        :current-user-id="currentUserId"
        :team-id="teamId"
        @select="openProfile"
        @edit="emit('edit', $event)"
        @self-edit="emit('selfEdit', $event)"
        @delete="emit('delete', $event)"
      />
    </div>
    <MemberProfileDetailDialog v-model:visible="detailVisible" :profile="selectedProfile" @hide="restoreFocus" />
  </div>
</template>
