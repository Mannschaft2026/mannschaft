<script setup lang="ts">
import type { UserFollowState } from '~/composables/useSocialProfileApi'

/**
 * ユーザー（USER→USER）のフォロー／解除ボタン（CMP-261008-1704）。
 *
 * 表示は GET /api/v1/users/{userId}/follow-state に従う。
 * - SELF（自分自身）・PLATFORM_ACCOUNT（運営アカウント）: ボタンを出さない。
 * - UNAVAILABLE（相手が無効、またはブロック関係）: ボタンを消す（軍議 §2.4・AC-51⑤）。理由は画面でも出し分けない。
 * - フォロー可能: following に応じて「フォロー」／「フォロー中」（押すと解除）。
 * 送るのは followedType=USER だけ（SOCIAL_PROFILE は BE が受理しない）。操作に成功したら changed を通知するので、
 * 呼び出し側は記事一覧・詳細を取り直す（解除後にフォロワー限定記事が消える）。403・404 は通知し、状態を取り直す。
 */
const props = defineProps<{ userId: number }>()
const emit = defineEmits<{ changed: [following: boolean] }>()

const { t } = useI18n()
const socialApi = useSocialProfileApi()
const notification = useNotification()

const state = ref<UserFollowState | null>(null)
const busy = ref(false)

let sequence = 0
async function loadState() {
  const request = ++sequence
  try {
    const next = await socialApi.getUserFollowState(props.userId)
    if (request === sequence) state.value = next
  }
  catch {
    // 取得できないときはボタンを出さない（操作を出してよいか BE から確かめられないため）
    if (request === sequence) state.value = null
  }
}

// 操作を出してよい（canFollow）ときだけ出す。SELF・PLATFORM_ACCOUNT・UNAVAILABLE（理由は区別しない）はボタンを消す
const hidden = computed(() => state.value?.canFollow !== true)
const disabled = computed(() => state.value?.canFollow !== true)
const following = computed(() => state.value?.following === true)

async function toggle() {
  if (busy.value || disabled.value) return
  const next = !following.value
  busy.value = true
  try {
    const body = { followedType: 'USER' as const, followedId: props.userId }
    if (next) await socialApi.follow(body)
    else await socialApi.unfollow(body)
    state.value = { following: next, canFollow: true, reason: undefined }
    emit('changed', next)
  }
  catch {
    notification.error(t('label.followFailed'))
    await loadState()
  }
  finally {
    busy.value = false
  }
}

onMounted(loadState)
watch(() => props.userId, loadState)
</script>

<template>
  <Button
    v-if="!hidden"
    data-testid="user-follow-button"
    :label="following ? $t('label.following') : $t('label.follow')"
    :icon="following ? 'pi pi-check' : 'pi pi-user-plus'"
    :severity="following ? 'secondary' : 'primary'"
    :outlined="following"
    :loading="busy"
    :disabled="disabled"
    size="small"
    @click="toggle"
  />
</template>
