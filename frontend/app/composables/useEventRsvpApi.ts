import { buildApiScopeBase as buildBase } from '~/utils/apiScope'
import type {
  EventRsvpResponseItem,
  EventRsvpSummary,
  SubmitRsvpRequest,
} from '~/types/event'

export function useEventRsvpApi() {
  const api = useApi()

  async function submitRsvp(
    scopeType: 'team' | 'organization',
    scopeId: string,
    eventId: number,
    body: SubmitRsvpRequest,
  ) {
    return api<{ data: EventRsvpResponseItem }>(
      `${buildBase(scopeType, scopeId)}/events/${eventId}/rsvp-responses`,
      { method: 'POST', body },
    )
  }

  async function updateRsvp(
    scopeType: 'team' | 'organization',
    scopeId: string,
    eventId: number,
    body: SubmitRsvpRequest,
  ) {
    return api<{ data: EventRsvpResponseItem }>(
      `${buildBase(scopeType, scopeId)}/events/${eventId}/rsvp-responses/me`,
      { method: 'PUT', body },
    )
  }

  async function fetchRsvpList(
    scopeType: 'team' | 'organization',
    scopeId: string,
    eventId: number,
  ) {
    return api<{ data: EventRsvpResponseItem[] }>(
      `${buildBase(scopeType, scopeId)}/events/${eventId}/rsvp-responses`,
    )
  }

  async function fetchRsvpSummary(
    scopeType: 'team' | 'organization',
    scopeId: string,
    eventId: number,
  ) {
    return api<{ data: EventRsvpSummary }>(
      `${buildBase(scopeType, scopeId)}/events/${eventId}/rsvp-responses/summary`,
    )
  }

  return {
    submitRsvp,
    updateRsvp,
    fetchRsvpList,
    fetchRsvpSummary,
  }
}
