export interface UserDto {
  id: string;
  name: string;
  age: number;
  avatarUrl?: string | null;
  formal: boolean;
}

export interface LoginResponse {
  token: string;
}

export type Intent = 'TRACKING' | 'CANCEL' | 'RETURN' | 'SUPPORT' | 'TICKETS' | 'FAQ' | 'CHATTY' | 'OTHER' | 'NONE'
  | 'JAILBREAK' | 'JAILBREAK_FINAL';

// Explicit user actions (card and button clicks) travel as structured fields, never as chat text.
export type UiAction = 'PICK_ORDER' | 'CONFIRM_CANCEL' | 'ABORT_CANCEL' | 'CONFIRM_RETURN' | 'ABORT_RETURN'
  | 'CONFIRM_TICKET' | 'ABORT_TICKET';

// Ticket actions point at the draft the card showed; every other one points at an order.
export function targetsDraft(action: UiAction): boolean {
  return action === 'CONFIRM_TICKET' || action === 'ABORT_TICKET';
}

export interface TicketPreview {
  subject: string;
  description: string;
  orderId?: number | null;
}

export interface ConfirmAction {
  orderId?: number | null;
  draftId?: number | null;
  ticket?: TicketPreview | null;
  title: string;
  warning: string;
  confirmLabel: string;
  confirmAction: UiAction;
  cancelLabel: string;
  cancelAction: UiAction;
}

export interface OrderCard {
  id: number;
  description: string;
  status: string;
  imageUrl?: string;
}

export interface TicketCard {
  id: number;
  code: string;
  title: string;
  status: string;
  createdAt: string;
}

export interface TicketDetail {
  id: number;
  code: string;
  title: string;
  message: string;
  status: string;
  orderId?: number | null;
  createdAt: string;
}

export interface ReturnCard {
  id: number;
  code: string;
  description: string;
  status: string;
  createdAt?: string | null;
}

export interface ReturnLabel {
  id: number;
  code: string;
  orderDescription: string;
  status: string;
  carrier: string;
  destinationName: string;
  destinationAddress: string;
  barcode: string;
  createdAt?: string | null;
}

export interface ChatRequest {
  conversationId: string;
  // Either message, or action together with the orderId or draftId it targets; the backend rejects both at once.
  message?: string;
  action?: UiAction;
  orderId?: number;
  draftId?: number;
}

export interface ChatResponse {
  conversationId: string;
  reply: string;
  intent: Intent;
  resolved: boolean;
  orders?: OrderCard[];
  // Decided by the backend (awaiting ORDER_CHOICE): a clickable list vs the detail of the focused order.
  ordersSelectable?: boolean;
  tickets?: TicketCard[];
  returns?: ReturnCard[];
  confirm?: ConfirmAction | null;
}

export interface ChatMessage {
  from: 'user' | 'agent';
  text: string;
  intent?: Intent;
  at: Date;
  orders?: OrderCard[];
  ordersSelectable?: boolean;
  tickets?: TicketCard[];
  returns?: ReturnCard[];
  confirm?: ConfirmAction | null;
  // The turn got no answer: the bubble is only a notice and the previous one keeps its buttons.
  failed?: boolean;
  // The card or button pressed on this message; the rest of its group stays disabled.
  chosen?: { action: UiAction; targetId: number };
}
