import type { PagedResponse } from '~/types/api'
import type { DwellingUnit, ResidentResponse, PropertyListing } from '~/types/resident'

export function useResidentApi() {
  const api = useApi()

  function buildBase(scopeType: 'team' | 'organization', scopeId: string) {
    return scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
  }

  // === Dwelling Units ===
  async function getUnits(
    scopeType: 'team' | 'organization',
    scopeId: string,
    params?: Record<string, unknown>,
  ) {
    const q = new URLSearchParams()
    if (params)
      for (const [k, v] of Object.entries(params)) {
        if (v != null) q.set(k, String(v))
      }
    return api<PagedResponse<DwellingUnit>>(`${buildBase(scopeType, scopeId)}/dwelling-units?${q}`)
  }

  async function getUnit(scopeType: 'team' | 'organization', scopeId: string, unitId: number) {
    return api<{ data: DwellingUnit }>(`${buildBase(scopeType, scopeId)}/dwelling-units/${unitId}`)
  }

  async function createUnit(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: Record<string, unknown>,
  ) {
    return api<{ data: DwellingUnit }>(`${buildBase(scopeType, scopeId)}/dwelling-units`, {
      method: 'POST',
      body,
    })
  }

  async function updateUnit(
    scopeType: 'team' | 'organization',
    scopeId: string,
    unitId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/dwelling-units/${unitId}`, { method: 'PUT', body })
  }

  async function deleteUnit(scopeType: 'team' | 'organization', scopeId: string, unitId: number) {
    return api(`${buildBase(scopeType, scopeId)}/dwelling-units/${unitId}`, { method: 'DELETE' })
  }

  async function batchCreateUnits(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: Array<Record<string, unknown>>,
  ) {
    return api<{ data: DwellingUnit[] }>(`${buildBase(scopeType, scopeId)}/dwelling-units/batch`, {
      method: 'POST',
      body,
    })
  }

  // === Residents ===
  async function getResidents(scopeType: 'team' | 'organization', scopeId: string, unitId: number) {
    return api<{ data: ResidentResponse[] }>(
      `${buildBase(scopeType, scopeId)}/dwelling-units/${unitId}/residents`,
    )
  }

  async function addResident(
    scopeType: 'team' | 'organization',
    scopeId: string,
    unitId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/dwelling-units/${unitId}/residents`, {
      method: 'POST',
      body,
    })
  }

  async function updateResident(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
    body: Record<string, unknown>,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}`, { method: 'PUT', body })
  }

  async function deleteResident(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}`, { method: 'DELETE' })
  }

  async function moveOutResident(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}/move-out`, {
      method: 'PATCH',
    })
  }

  async function verifyResident(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}/verify`, {
      method: 'PATCH',
    })
  }

  // === Documents ===
  async function getDocuments(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}/documents`)
  }

  async function addDocument(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
    body: FormData | Record<string, unknown>,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}/documents`, {
      method: 'POST',
      body,
    })
  }

  async function deleteDocument(
    scopeType: 'team' | 'organization',
    scopeId: string,
    residentId: number,
    docId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/residents/${residentId}/documents/${docId}`, {
      method: 'DELETE',
    })
  }

  // === My Resident Info ===
  async function getMyResidentInfo() {
    return api('/api/v1/users/me/resident-info')
  }

  // === Property Listings ===
  async function getListings(scopeType: 'team' | 'organization', scopeId: string) {
    return api<{ data: PropertyListing[] }>(`${buildBase(scopeType, scopeId)}/property-listings`)
  }

  async function createListing(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: Record<string, unknown>,
  ) {
    return api<{ data: PropertyListing }>(`${buildBase(scopeType, scopeId)}/property-listings`, {
      method: 'POST',
      body,
    })
  }

  async function getListing(scopeType: 'team' | 'organization', scopeId: string, id: number) {
    return api<{ data: PropertyListing }>(
      `${buildBase(scopeType, scopeId)}/property-listings/${id}`,
    )
  }

  async function updateListing(
    scopeType: 'team' | 'organization',
    scopeId: string,
    id: number,
    body: Record<string, unknown>,
  ) {
    return api<{ data: PropertyListing }>(
      `${buildBase(scopeType, scopeId)}/property-listings/${id}`,
      { method: 'PUT', body },
    )
  }

  async function deleteListing(scopeType: 'team' | 'organization', scopeId: string, id: number) {
    return api(`${buildBase(scopeType, scopeId)}/property-listings/${id}`, { method: 'DELETE' })
  }

  async function getListingInquiries(
    scopeType: 'team' | 'organization',
    scopeId: string,
    id: number,
  ) {
    return api<{ data: Array<Record<string, unknown>> }>(
      `${buildBase(scopeType, scopeId)}/property-listings/${id}/inquiries`,
    )
  }

  async function createListingInquiry(
    scopeType: 'team' | 'organization',
    scopeId: string,
    id: number,
    body: Record<string, unknown>,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/property-listings/${id}/inquiries`, {
      method: 'POST',
      body,
    })
  }

  return {
    getUnits,
    getUnit,
    createUnit,
    updateUnit,
    deleteUnit,
    batchCreateUnits,
    getResidents,
    addResident,
    updateResident,
    deleteResident,
    moveOutResident,
    verifyResident,
    getDocuments,
    addDocument,
    deleteDocument,
    getMyResidentInfo,
    getListings,
    createListing,
    getListing,
    updateListing,
    deleteListing,
    getListingInquiries,
    createListingInquiry,
  }
}
