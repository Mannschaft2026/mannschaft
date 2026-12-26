/**
 * ws-chat-subscribe-authz.spec.ts の探査状態（window.__wsProbe）の型と Window 拡張。
 *
 * declare global は .d.ts に置く（CMP-261224-2242）。型検査は分割して別プロセスで流すため、
 * .ts の中の declare global は同じ分割にしか効かない。.d.ts は全分割に入る。
 */

/** ブラウザ内 STOMP フレーム */
export interface StompFrame {
  command: string
  headers: Record<string, string>
  body: string
}

/** window に保持する探査状態 */
export interface WsProbeState {
  socket: WebSocket
  frames: StompFrame[]
  connected: boolean
  closed: boolean
}

declare global {
  interface Window {
    __wsProbe?: WsProbeState
  }
}
