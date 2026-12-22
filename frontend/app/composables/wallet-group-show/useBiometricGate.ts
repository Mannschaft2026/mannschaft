/**
 * F18 個人ポイントカードウォレット — 提示モードの生体認証ゲート。
 *
 * <p>設定 {@code requireBiometricOnShow=true} のときに呼ぶ。サーバー側 5 分 TTL
 * 検証を含む 3 段フロー。</p>
 *
 * <ol>
 *   <li>{@code POST /reauthenticate-begin} でチャレンジ取得</li>
 *   <li>{@code navigator.credentials.get} で署名取得（OS 生体認証 / PIN ダイアログ）</li>
 *   <li>{@code POST /reauthenticate-complete} でサーバー検証 → 「再認証済みフラグ」が
 *       Valkey に 5 分 TTL で記録される</li>
 * </ol>
 *
 * <p>completeReauthenticate は AT/RT を再発行しない。フラグは提示モード起動 API が
 * 1 回限りで消費する（POINT_CARD_009 再生攻撃防止）。</p>
 *
 * <p>分割元: {@code frontend/app/pages/wallet/groups/[id]/show.vue}（リファクタリング第11弾）。
 * ロジック・呼び出し順序は元実装と完全同一であり、振る舞いの変更は含まれない。</p>
 */

import type { Ref } from 'vue'
import { ref } from 'vue'
import { usePasskeyReauth } from '../usePasskeyReauth'

export interface UseBiometricGate {
  /**
   * @returns 成功で true / ユーザーキャンセル or 失敗で false
   */
  verifyBiometric: () => Promise<boolean>
  uvUnavailable: Ref<boolean>
}

export function useBiometricGate(): UseBiometricGate {
  const { reauthenticateWithPasskey } = usePasskeyReauth()
  const uvUnavailable = ref(false)

  async function verifyBiometric(): Promise<boolean> {
    uvUnavailable.value = false
    const result = await reauthenticateWithPasskey('POINTCARD_PRESENT')
    uvUnavailable.value = result === 'uv_unavailable'
    return result === 'ok'
  }

  return { verifyBiometric, uvUnavailable }
}
