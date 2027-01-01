<script setup lang="ts">
import { isTransientLoadError } from '~/utils/loadError'

/**
 * メニューを出すかの判定（me/permissions）に失敗したことを、枠に出すエラーと再試行（CMP-261226-0029 A-9）。
 * これが無いと、ハンバーガーごと黙って消える。
 *
 * 出すのは再試行で直りうる失敗（5xx・通信断など）だけ。403/404 では出さず、見えないスコープの存在を示さない。
 * 401 など認証の失敗は useApi 側の誘導に任せる。
 */
defineProps<{ failed: boolean, error?: unknown }>()
const emit = defineEmits<{ retry: [] }>()
</script>

<template>
  <div v-if="failed && isTransientLoadError(error)" role="alert" data-testid="scope-menu-load-error">
    <DashboardErrorState :error="error" :title="$t('common.menuLoadFailed')" class="!py-4" @retry="emit('retry')" />
  </div>
</template>
