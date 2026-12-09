import type { ShiftSlotResponse, SlotAssignmentMoveRequest, SlotAssignmentMoveResponse } from '~/types/shift'

export function useShiftAssignmentApi() {
  const api = useApi()
  const BASE = '/api/v1/shifts'

  // === Slot Assignments (D&D) ===
  async function patchSlotAssignments(
    slotId: number,
    req: { addUserIds?: number[]; removeUserIds?: number[]; slotVersion: number },
  ) {
    return api<{ data: ShiftSlotResponse }>(`${BASE}/slots/${slotId}/assignments`, {
      method: 'PATCH',
      body: req,
    })
  }

  /** パスの slotId が移動元。1 トランザクションで移し、拒否時はどちらの枠も変わらない。 */
  async function moveSlotAssignment(slotId: number, req: SlotAssignmentMoveRequest) {
    return api<{ data: SlotAssignmentMoveResponse }>(`${BASE}/slots/${slotId}/assignments/move`, {
      method: 'POST',
      body: req,
    })
  }

  return {
    patchSlotAssignments,
    moveSlotAssignment,
  }
}
