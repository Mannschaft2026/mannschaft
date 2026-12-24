<script setup lang="ts">
import type { DutyMemberCandidateStatus } from '~/composables/useDutyMemberCandidates'
import type { MemberResponse } from '~/types/member'

const props = defineProps<{
  /** 担当の userId（当番が回る順） */
  modelValue: number[]
  candidates: MemberResponse[]
  status: DutyMemberCandidateStatus
}>()

const emit = defineEmits<{
  'update:modelValue': [value: number[]]
  retry: []
}>()

const { t } = useI18n()

/** 選んだ人。候補に居なくても、取得が済むまでは担当にできないと断定せず ID だけを出す。 */
const selected = computed(() =>
  props.modelValue.map((id) => {
    const member = props.candidates.find((m) => m.userId === id)
    // 脱退した人のほか、サポーターに変わった人なども候補から外れる
    const unavailable = props.status === 'ready' && !member
    const name = member?.displayName
      ?? (unavailable ? t('familyTeam.duty.form.member_unavailable') : t('familyTeam.duty.assignee_id', { id }))
    return { id, name, unavailable }
  }),
)

const unselected = computed(() => props.candidates.filter((m) => !props.modelValue.includes(m.userId)))

function add(id: number) {
  emit('update:modelValue', [...props.modelValue, id])
}

function remove(id: number) {
  emit('update:modelValue', props.modelValue.filter((v) => v !== id))
}

function move(index: number, offset: -1 | 1) {
  const next = [...props.modelValue]
  const [id] = next.splice(index, 1)
  next.splice(index + offset, 0, id!)
  emit('update:modelValue', next)
}
</script>

<template>
  <div>
    <p class="mb-1 text-sm font-medium">{{ $t('familyTeam.duty.form.members') }}</p>

    <ol v-if="selected.length > 0" class="mb-2 flex flex-col gap-1">
      <li
        v-for="(item, index) in selected"
        :key="item.id"
        class="flex items-center gap-1 rounded-lg border border-surface-200 pl-2 dark:border-surface-600"
      >
        <span class="shrink-0 text-sm text-surface-500">{{ index + 1 }}.</span>
        <span
          class="min-w-0 flex-1 break-words text-sm"
          :class="item.unavailable ? 'text-red-600 dark:text-red-400' : ''"
          data-testid="duty-selected-name"
        >{{ item.name }}</span>
        <Button
          icon="pi pi-arrow-up"
          text
          rounded
          class="!min-h-11 !min-w-11 shrink-0"
          :disabled="index === 0"
          :aria-label="$t('familyTeam.duty.form.member_up', { name: item.name })"
          :data-testid="`duty-up-${item.id}`"
          @click="move(index, -1)"
        />
        <Button
          icon="pi pi-arrow-down"
          text
          rounded
          class="!min-h-11 !min-w-11 shrink-0"
          :disabled="index === selected.length - 1"
          :aria-label="$t('familyTeam.duty.form.member_down', { name: item.name })"
          :data-testid="`duty-down-${item.id}`"
          @click="move(index, 1)"
        />
        <Button
          icon="pi pi-times"
          text
          rounded
          severity="danger"
          class="!min-h-11 !min-w-11 shrink-0"
          :aria-label="$t('familyTeam.duty.form.member_remove', { name: item.name })"
          :data-testid="`duty-remove-${item.id}`"
          @click="remove(item.id)"
        />
      </li>
    </ol>

    <p v-if="status === 'loading'" class="text-sm text-surface-500" data-testid="duty-members-loading">
      {{ $t('familyTeam.duty.form.members_loading') }}
    </p>
    <div v-else-if="status === 'error'" class="flex flex-wrap items-center gap-2" data-testid="duty-members-error">
      <span class="text-sm text-red-600 dark:text-red-400">{{ $t('familyTeam.duty.form.members_load_failed') }}</span>
      <Button
        :label="$t('familyTeam.common.retry')"
        icon="pi pi-refresh"
        text
        class="!min-h-11"
        data-testid="duty-members-retry"
        @click="emit('retry')"
      />
    </div>
    <p v-else-if="candidates.length === 0" class="text-sm text-surface-500" data-testid="duty-members-empty">
      {{ $t('familyTeam.duty.form.members_empty') }}
    </p>
    <div v-else-if="unselected.length > 0" class="flex max-h-48 flex-wrap gap-2 overflow-y-auto">
      <Button
        v-for="member in unselected"
        :key="member.userId"
        :label="member.displayName"
        icon="pi pi-plus"
        outlined
        size="small"
        class="!min-h-11 max-w-full"
        :aria-label="$t('familyTeam.duty.form.member_add', { name: member.displayName })"
        :data-testid="`duty-add-${member.userId}`"
        @click="add(member.userId)"
      />
    </div>
  </div>
</template>
