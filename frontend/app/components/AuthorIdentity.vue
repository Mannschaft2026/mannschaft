<script setup lang="ts">
/**
 * 投稿者の名前とアバター（CMP-261222-2300 名無しさん第1弾）。
 *
 * 名無しの行（サーバーが `anonymous: true` を返す）は、受け取った名前・画像を使わず、
 * 文言 `common.anonymousAuthor` と匿名の絵を出す。プロフィールへのリンクは張らない。
 *
 * - `suffix` スロット: 名前の右に並べる情報（投稿時刻・バッジなど）
 * - 既定スロット: 名前の下に置く内容（本文など）
 */
const props = withDefaults(defineProps<{
  anonymous?: boolean
  name?: string | null
  avatarUrl?: string | null
  /** 画像が無いときに頭文字の代わりに出すアイコン（システム投稿など） */
  icon?: string
  size?: 'small' | 'normal'
  /** false なら名前だけを出す */
  showAvatar?: boolean
  alignStart?: boolean
  nameClass?: string
  nameTestid?: string
  avatarClass?: string
  avatarTestid?: string
}>(), {
  anonymous: false,
  name: '',
  avatarUrl: null,
  icon: undefined,
  size: 'normal',
  showAvatar: true,
  alignStart: false,
  nameClass: 'text-sm font-semibold',
  nameTestid: undefined,
  avatarClass: undefined,
  avatarTestid: undefined,
})

const { t } = useI18n()

const displayName = computed(() => (props.anonymous ? t('common.anonymousAuthor') : props.name ?? ''))
const image = computed(() => (props.anonymous ? undefined : props.avatarUrl || undefined))
const initial = computed(() => (image.value || props.icon ? undefined : displayName.value.charAt(0)))
const avatarPx = computed(() => (props.size === 'small' ? 24 : 32))
</script>

<template>
  <span v-if="!showAvatar" :class="nameClass" :data-testid="nameTestid">{{ displayName }}</span>
  <div v-else class="flex min-w-0 gap-3" :class="alignStart ? 'items-start' : 'items-center'">
    <AnonymousAvatar v-if="anonymous" :size="avatarPx" :alt="displayName" :data-testid="avatarTestid" />
    <Avatar
      v-else
      :image="image"
      :icon="image ? undefined : icon"
      :label="initial"
      shape="circle"
      :size="size === 'small' ? undefined : 'normal'"
      class="shrink-0"
      :class="avatarClass"
      :data-testid="avatarTestid"
    />
    <div class="min-w-0 flex-1">
      <div class="flex flex-wrap items-center gap-x-2">
        <span class="min-w-0 break-words [overflow-wrap:anywhere]" :class="nameClass" :data-testid="nameTestid">{{ displayName }}</span>
        <slot name="suffix" />
      </div>
      <slot />
    </div>
  </div>
</template>
