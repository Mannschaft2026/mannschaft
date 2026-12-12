<script setup lang="ts">
import type { MemberProfile } from '~/types/member-profile'

const props = withDefaults(defineProps<{
  profile: MemberProfile
  editable?: boolean
  canDelete?: boolean
  canSelfEdit?: boolean
  currentUserId?: number | null
  /** F08.10 §G.9: 指定時、userId を持つメンバー行に試合分析リンクを表示する */
  teamId?: string
}>(), { canDelete: undefined, currentUserId: null, teamId: undefined })

const emit = defineEmits<{
  edit: [profile: MemberProfile]
  selfEdit: [profile: MemberProfile]
  delete: [id: number]
  select: [profile: MemberProfile]
}>()

const { t } = useI18n()
const memberProfileApi = useMemberProfileApi()
const authStore = useAuthStore()
const photoUrl = ref<string | null>(null)
const photoError = ref(false)
let photoGeneration = 0
watch(() => [props.profile.id, props.profile.isVisible, props.profile.photoS3Key, props.teamId, authStore.user?.id] as const, async ([id, visible, photoKey, teamId], _old, onCleanup) => {
  const generation = ++photoGeneration
  onCleanup(() => { photoGeneration++ })
  photoUrl.value = null
  photoError.value = false
  if (!teamId || !visible || !photoKey) return
  try {
    const photo = await memberProfileApi.getPhoto(id)
    if (generation === photoGeneration) photoUrl.value = photo.signedUrl
  } catch {
    if (generation === photoGeneration) photoError.value = true
  }
}, { immediate: true, flush: 'sync' })

/**
 * バックエンドの customFieldValues は JSON 文字列（{"fieldId": "value"}）。
 * パース失敗を空オブジェクトへ握りつぶすと「カスタム項目が無い」という偽の0件表示になり、
 * 直前の戦役で修正した「404を空状態に偽装する」欠陥と同じ穴になる。
 * そのためパース失敗はエラー状態として保持し、画面に読み込み失敗を明示する。
 */
const customFieldsResult = computed<{ error: boolean, data: Record<string, string> }>(() => {
  if (!props.profile.customFieldValues) return { error: false, data: {} }
  try {
    const parsed = JSON.parse(props.profile.customFieldValues)
    if (parsed && typeof parsed === 'object') return { error: false, data: parsed }
    console.error('customFieldValues is not a JSON object', props.profile.id, props.profile.customFieldValues)
    return { error: true, data: {} }
  } catch (e) {
    console.error('customFieldValues JSON parse failed', props.profile.id, e)
    return { error: true, data: {} }
  }
})
const customFields = computed(() => customFieldsResult.value.data)
const customFieldsError = computed(() => customFieldsResult.value.error)
</script>

<template>
  <Card class="min-w-0 w-full">
    <template #content>
      <div class="grid grid-cols-[auto_minmax(0,1fr)] items-center gap-3 sm:grid-cols-[auto_minmax(0,1fr)_auto] sm:gap-4">
        <img v-if="photoUrl" :data-testid="`member-profile-photo-${profile.id}`" :src="photoUrl" :alt="t('memberProfile.selfEdit.photoAlt', { name: profile.displayName })" class="h-16 w-16 rounded-full object-cover" @error="photoUrl = null; photoError = true">
        <div v-else class="flex h-16 w-16 items-center justify-center rounded-full bg-primary/10 text-xl text-primary" :title="photoError ? t('memberProfile.selfEdit.photoLoadFailed') : undefined">
          {{ profile.displayName.charAt(0) }}
        </div>
        <button type="button" :disabled="profile.isVisible !== true" class="min-w-0 rounded text-left focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary" :data-testid="`member-profile-card-open-${profile.id}`" @click="emit('select', profile)">
          <div class="flex flex-wrap items-center gap-2">
            <p class="min-w-0 font-semibold [overflow-wrap:anywhere]">{{ profile.displayName }}</p>
            <Badge v-if="profile.memberNumber" :value="profile.memberNumber" severity="secondary" />
          </div>
          <p v-if="profile.position" class="text-sm text-surface-500 [overflow-wrap:anywhere]">{{ profile.position }}</p>
          <p v-if="profile.bio" class="mt-1 line-clamp-2 text-sm text-surface-600 [overflow-wrap:anywhere] dark:text-surface-400">{{ profile.bio }}</p>
          <p v-if="customFieldsError" class="mt-2 text-xs text-red-500">
            {{ t('memberProfile.members.customFieldsError') }}
          </p>
          <div v-else-if="Object.keys(customFields).length > 0" class="mt-2 flex flex-wrap gap-2">
            <span
              v-for="(value, key) in customFields"
              :key="key"
              class="min-w-0 max-w-full rounded-full bg-surface-100 px-2 py-0.5 text-xs [overflow-wrap:anywhere] dark:bg-surface-700"
            >
              {{ key }}: {{ value }}
            </span>
          </div>
        </button>
        <div class="col-span-2 flex flex-wrap items-center justify-end gap-1 empty:hidden sm:col-span-1">
          <!-- F08.10 §G.9: メンバー別 試合分析への導線（userId を持つ行のみ） -->
          <GuardedLink
            v-if="teamId && profile.userId"
            :to="`/teams/${teamId}/members/${profile.userId}/match-analytics`"
            :aria-label="t('match.analytics.member_title')"
          >
            <Button icon="pi pi-chart-bar" size="small" text severity="secondary" />
          </GuardedLink>
          <template v-if="editable">
            <Button
              icon="pi pi-pencil"
              size="small"
              text
              severity="secondary"
              :aria-label="t('memberProfile.members.edit')"
              @click="emit('edit', profile)"
            />
          </template>
          <Button
            v-if="canSelfEdit && currentUserId != null && profile.userId === currentUserId && profile.isVisible"
            :data-testid="`member-profile-self-edit-${profile.id}`"
            :label="t('memberProfile.selfEdit.open')"
            size="small" text @click="emit('selfEdit', profile)"
          />
          <template v-if="canDelete ?? editable">
            <Button
              icon="pi pi-trash"
              size="small"
              text
              severity="danger"
              :data-testid="`member-card-delete-${profile.id}`"
              @click="emit('delete', profile.id)"
            />
          </template>
        </div>
      </div>
    </template>
  </Card>
</template>
