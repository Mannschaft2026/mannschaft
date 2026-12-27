import { buildApiQuery } from '~/utils/apiQuery'
import type { TicketProductResponse, TicketBookResponse, TicketStats } from '~/types/ticket'

export function useTicketApi() {
  const api = useApi()
  const b = (teamId: string) => `/api/v1/teams/${teamId}`

  // === Products ===
  async function getProducts(teamId: string) {
    return api<{ data: TicketProductResponse[] }>(`${b(teamId)}/ticket-products`)
  }
  async function createProduct(teamId: string, body: Record<string, unknown>) {
    return api<{ data: TicketProductResponse }>(`${b(teamId)}/ticket-products`, {
      method: 'POST',
      body,
    })
  }
  async function updateProduct(teamId: string, productId: number, body: Record<string, unknown>) {
    return api(`${b(teamId)}/ticket-products/${productId}`, { method: 'PUT', body })
  }
  async function deleteProduct(teamId: string, productId: number) {
    return api(`${b(teamId)}/ticket-products/${productId}`, { method: 'DELETE' })
  }
  async function checkoutProduct(teamId: string, productId: number) {
    return api<{ data: { checkoutUrl: string } }>(
      `${b(teamId)}/ticket-products/${productId}/checkout`,
      { method: 'POST' },
    )
  }

  // === Books ===
  async function getBooks(teamId: string, params?: Record<string, unknown>) {
    const qs = buildApiQuery(params ?? {})
    return api<{ data: TicketBookResponse[] }>(`${b(teamId)}/ticket-books?${qs}`)
  }
  async function getBook(teamId: string, bookId: number) {
    return api<{ data: TicketBookResponse }>(`${b(teamId)}/ticket-books/${bookId}`)
  }
  async function issueBook(teamId: string, body: Record<string, unknown>) {
    return api<{ data: TicketBookResponse }>(`${b(teamId)}/ticket-books/issue`, {
      method: 'POST',
      body,
    })
  }
  async function extendBook(teamId: string, bookId: number, body: Record<string, unknown>) {
    return api(`${b(teamId)}/ticket-books/${bookId}/extend`, { method: 'PATCH', body })
  }
  async function refundBook(teamId: string, bookId: number, body?: Record<string, unknown>) {
    return api(`${b(teamId)}/ticket-books/${bookId}/refund`, { method: 'POST', body })
  }

  // === Consumption ===
  async function consumeTicket(teamId: string, bookId: number, body?: Record<string, unknown>) {
    return api(`${b(teamId)}/ticket-books/${bookId}/consume`, { method: 'POST', body })
  }
  async function bulkConsume(teamId: string, body: Record<string, unknown>) {
    return api(`${b(teamId)}/ticket-books/bulk-consume`, { method: 'POST', body })
  }
  async function consumeByQr(teamId: string, body: Record<string, unknown>) {
    return api(`${b(teamId)}/ticket-books/consume-by-qr`, { method: 'POST', body })
  }
  async function voidConsumption(teamId: string, bookId: number, consumptionId: number) {
    return api(`${b(teamId)}/ticket-books/${bookId}/void/${consumptionId}`, { method: 'POST' })
  }

  // === Stats ===
  async function getStats(teamId: string) {
    return api<{ data: TicketStats }>(`${b(teamId)}/ticket-books/stats`)
  }
  async function exportStats(teamId: string, params?: Record<string, unknown>) {
    const qs = buildApiQuery(params ?? {})
    return api(`${b(teamId)}/ticket-books/stats/export?${qs}`)
  }
  async function getUserTicketSummary(teamId: string, userId: number) {
    return api(`${b(teamId)}/users/${userId}/ticket-summary`)
  }

  // === My Tickets ===
  async function getMyTickets(teamId: string) {
    return api<{ data: TicketBookResponse[] }>(`${b(teamId)}/my-tickets`)
  }
  async function getMyTicketsWidget(teamId: string) {
    return api(`${b(teamId)}/my-tickets/widget`)
  }
  async function getMyTicket(teamId: string, bookId: number) {
    return api<{ data: TicketBookResponse }>(`${b(teamId)}/my-tickets/${bookId}`)
  }
  async function getMyTicketQr(teamId: string, bookId: number) {
    return api(`${b(teamId)}/my-tickets/${bookId}/qr`)
  }
  async function getMyTicketReceipt(teamId: string, bookId: number) {
    return api(`${b(teamId)}/my-tickets/${bookId}/receipt`)
  }

  // === Event Tickets ===
  async function getEventTicketTypes(eventId: number) {
    return api(`/api/v1/events/${eventId}/ticket-types`)
  }
  async function createEventTicketType(eventId: number, body: Record<string, unknown>) {
    return api(`/api/v1/events/${eventId}/ticket-types`, { method: 'POST', body })
  }
  async function getEventTicketType(eventId: number, ticketTypeId: number) {
    return api(`/api/v1/events/${eventId}/ticket-types/${ticketTypeId}`)
  }
  async function updateEventTicketType(
    eventId: number,
    ticketTypeId: number,
    body: Record<string, unknown>,
  ) {
    return api(`/api/v1/events/${eventId}/ticket-types/${ticketTypeId}`, { method: 'PATCH', body })
  }
  async function getEventTickets(eventId: number, params?: Record<string, unknown>) {
    const qs = buildApiQuery(params ?? {})
    return api(`/api/v1/events/${eventId}/tickets?${qs}`)
  }
  async function getEventTicket(eventId: number, ticketId: number) {
    return api(`/api/v1/events/${eventId}/tickets/${ticketId}`)
  }
  async function getEventTicketByQr(eventId: number, params: Record<string, unknown>) {
    const qs = buildApiQuery(params ?? {})
    return api(`/api/v1/events/${eventId}/tickets/by-qr?${qs}`)
  }
  async function cancelEventTicket(eventId: number, ticketId: number) {
    return api(`/api/v1/events/${eventId}/tickets/${ticketId}/cancel`, { method: 'POST' })
  }

  return {
    getProducts,
    createProduct,
    updateProduct,
    deleteProduct,
    checkoutProduct,
    getBooks,
    getBook,
    issueBook,
    extendBook,
    refundBook,
    consumeTicket,
    bulkConsume,
    consumeByQr,
    voidConsumption,
    getStats,
    exportStats,
    getUserTicketSummary,
    getMyTickets,
    getMyTicketsWidget,
    getMyTicket,
    getMyTicketQr,
    getMyTicketReceipt,
    getEventTicketTypes,
    createEventTicketType,
    getEventTicketType,
    updateEventTicketType,
    getEventTickets,
    getEventTicket,
    getEventTicketByQr,
    cancelEventTicket,
  }
}
