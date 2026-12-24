import { HttpErrorResponse } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { finalize } from 'rxjs/operators';
import { ChatApiService } from '../core/chat-api.service';
import { ChatMessage, ChatRequest, UiAction, targetsDraft } from '../core/models';

// crypto.randomUUID() needs a secure context and the demo runs on plain http://l1-copilot.local.
function randomConversationId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0'));
  return `${hex.slice(0, 4).join('')}-${hex.slice(4, 6).join('')}-${hex.slice(6, 8).join('')}-${hex.slice(8, 10).join('')}-${hex.slice(10, 16).join('')}`;
}

@Injectable()
export class ChatStore {
  private readonly api = inject(ChatApiService);

  readonly messages = signal<ChatMessage[]>([]);
  readonly sending = signal(false);
  // Only the last answer of the assistant, when no turn is running, may offer live actions. A failed turn answered nothing.
  readonly activeIndex = computed(() => {
    const messages = this.messages();
    const last = this.lastAnswered();
    return !this.sending() && last >= 0 && messages[last].from === 'agent' ? last : -1;
  });
  private _conversationId = randomConversationId();
  private formal = false;

  get conversationId(): string {
    return this._conversationId;
  }

  greet(name: string, formal = false): void {
    this.formal = formal;
    const text = formal
      ? `Hola ${name}, soy su asistente. Puedo informarle del estado de sus envíos, cancelar sus pedidos, iniciar una devolución o abrir una incidencia.`
      : `Hola ${name}, soy tu asistente. Puedo informarte del estado de tus envíos, cancelar tus pedidos, iniciar una devolución o abrir una incidencia.`;
    this.messages.set([{ from: 'agent', text, at: new Date() }]);
  }

  send(text: string): void {
    const message = text.trim();
    if (!message) return;
    this.dispatch({ conversationId: this._conversationId, message }, message);
  }

  // The label is only shown locally; the request carries the action and its target and no text.
  act(action: UiAction, targetId: number, label: string): void {
    const active = this.activeIndex();
    if (active < 0) return;
    this.messages.update(m => m.map((msg, i) => i === active ? { ...msg, chosen: { action, targetId } } : msg));
    const target = targetsDraft(action) ? { draftId: targetId } : { orderId: targetId };
    this.dispatch({ conversationId: this._conversationId, action, ...target }, label);
  }

  private dispatch(request: ChatRequest, bubble: string): void {
    if (this.sending()) return;
    this.messages.update(m => [...m, { from: 'user', text: bubble, at: new Date() }]);
    this.sending.set(true);

    this.api.send(request)
      .pipe(finalize(() => this.sending.set(false)))
      .subscribe({
        next: r => this.messages.update(m => [
          ...m,
          { from: 'agent', text: r.reply, intent: r.intent, at: new Date(), orders: r.orders, ordersSelectable: r.ordersSelectable, tickets: r.tickets, returns: r.returns, confirm: r.confirm },
        ]),
        error: (e: unknown) => {
          this.messages.update(m => [...m, { from: 'agent', text: this.failureText(e), at: new Date(), failed: true }]);
          this.releaseChoice();
        },
      });
  }

  // A failed turn is a pair: what the customer sent and the notice.
  private lastAnswered(): number {
    const messages = this.messages();
    let last = messages.length - 1;
    while (last >= 0 && messages[last].failed) last -= 2;
    return last;
  }

  private releaseChoice(): void {
    const answered = this.lastAnswered();
    this.messages.update(m => m.map((msg, i) => i === answered ? { ...msg, chosen: undefined } : msg));
  }

  private failureText(error: unknown): string {
    if (error instanceof HttpErrorResponse && error.status === 429) {
      return this.formal
        ? 'Está enviando mensajes demasiado rápido. Espere unos segundos e inténtelo de nuevo.'
        : 'Estás enviando mensajes demasiado rápido. Espera unos segundos e inténtalo de nuevo.';
    }
    return this.formal
      ? 'Ahora mismo no puedo atenderle, inténtelo de nuevo en unos minutos.'
      : 'Ahora mismo no puedo atenderte, inténtalo de nuevo en unos minutos.';
  }

  newConversation(name: string, formal = false): void {
    this._conversationId = randomConversationId();
    this.messages.set([]);
    this.greet(name, formal);
  }
}
