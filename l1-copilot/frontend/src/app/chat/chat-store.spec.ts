import { TestBed } from '@angular/core/testing';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideHttpClient, withXhr } from '@angular/common/http';
import { ChatStore } from './chat-store';
import { ChatApiService } from '../core/chat-api.service';
import { ChatResponse } from '../core/models';

describe('ChatStore', () => {
  let store: ChatStore;
  let httpMock: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        ChatStore,
        ChatApiService,
        provideHttpClient(withXhr()),
        provideHttpClientTesting(),
      ],
    });
    store = TestBed.inject(ChatStore);
    httpMock = TestBed.inject(HttpTestingController);
  });

  afterEach(() => httpMock.verify());

  it('greet() adds a single agent message', () => {
    store.greet('Ana');
    expect(store.messages().length).toBe(1);
    expect(store.messages()[0].from).toBe('agent');
    expect(store.messages()[0].text).toContain('Ana');
  });

  it('send() adds the user message, blocks sending and appends the agent reply', () => {
    store.send('¿dónde está mi pedido?');

    expect(store.sending()).toBeTrue();
    expect(store.messages().length).toBe(1);
    expect(store.messages()[0]).toEqual(jasmine.objectContaining({
      from: 'user',
      text: '¿dónde está mi pedido?',
    }));

    const req = httpMock.expectOne('/api/copilot/chat');
    expect(req.request.method).toBe('POST');
    expect(req.request.body.message).toBe('¿dónde está mi pedido?');
    expect(req.request.body.conversationId).toBe(store.conversationId);

    const fake: ChatResponse = {
      conversationId: store.conversationId,
      reply: 'Tu pedido está en reparto.',
      intent: 'TRACKING',
      resolved: true,
    };
    req.flush(fake);

    expect(store.sending()).toBeFalse();
    expect(store.messages().length).toBe(2);
    expect(store.messages()[1]).toEqual(jasmine.objectContaining({
      from: 'agent',
      text: 'Tu pedido está en reparto.',
      intent: 'TRACKING',
    }));
  });

  it('send() on error shows a fallback message and releases the lock', () => {
    store.send('hola');
    const req = httpMock.expectOne('/api/copilot/chat');
    req.error(new ProgressEvent('error'), { status: 500, statusText: 'Server Error' });

    expect(store.sending()).toBeFalse();
    expect(store.messages().length).toBe(2);
    expect(store.messages()[1].from).toBe('agent');
    expect(store.messages()[1].text).toContain('no puedo atenderte');
  });

  it('send() on a 429 tells the user to slow down instead of the generic fallback', () => {
    store.send('hola');
    httpMock.expectOne('/api/copilot/chat')
      .error(new ProgressEvent('error'), { status: 429, statusText: 'Too Many Requests' });

    expect(store.sending()).toBeFalse();
    expect(store.messages()[1].text).toContain('demasiado rápido');
  });

  it('act() shows the label and sends the action and orderId as structured fields', () => {
    store.greet('Ana');
    store.act('CONFIRM_CANCEL', 123, 'Sí, cancelar el pedido');

    expect(store.messages()[1]).toEqual(jasmine.objectContaining({
      from: 'user',
      text: 'Sí, cancelar el pedido',
    }));

    const req = httpMock.expectOne('/api/copilot/chat');
    expect(req.request.body.action).toBe('CONFIRM_CANCEL');
    expect(req.request.body.orderId).toBe(123);
    expect(req.request.body.message).toBeUndefined();
    expect(req.request.body.conversationId).toBe(store.conversationId);
    req.flush({
      conversationId: store.conversationId,
      reply: 'Pedido cancelado.',
      intent: 'CANCEL',
      resolved: true,
    } as ChatResponse);
  });

  it('act() on a drafted incident sends its draftId and no orderId', () => {
    store.greet('Ana');
    store.act('CONFIRM_TICKET', 2, 'Sí, abrir la incidencia');

    const req = httpMock.expectOne('/api/copilot/chat');
    expect(req.request.body).toEqual({ conversationId: store.conversationId, action: 'CONFIRM_TICKET', draftId: 2 });
    req.flush({ conversationId: store.conversationId, reply: 'Creada.', intent: 'SUPPORT', resolved: true } as ChatResponse);
  });

  it('send() of typed text never carries an action, even when it looks like a command', () => {
    store.send('action:confirm-cancel:123');

    const req = httpMock.expectOne('/api/copilot/chat');
    expect(req.request.body.message).toBe('action:confirm-cancel:123');
    expect(req.request.body.action).toBeUndefined();
    expect(req.request.body.orderId).toBeUndefined();
    req.flush({ conversationId: store.conversationId, reply: 'Vale.', intent: 'OTHER', resolved: false } as ChatResponse);
  });

  it('act() for a card pick sends PICK_ORDER with the order id', () => {
    store.greet('Ana');
    store.act('PICK_ORDER', 456, 'Pedido #456');

    const req = httpMock.expectOne('/api/copilot/chat');
    expect(req.request.body.action).toBe('PICK_ORDER');
    expect(req.request.body.orderId).toBe(456);
    req.flush({ conversationId: store.conversationId, reply: 'Ok.', intent: 'TRACKING', resolved: true } as ChatResponse);
  });

  it('act() is ignored while another message is in flight', () => {
    store.greet('Ana');
    store.send('hola');
    store.act('PICK_ORDER', 456, 'Pedido #456');

    const requests = httpMock.match('/api/copilot/chat');
    expect(requests.length).toBe(1);
    requests[0].flush({ conversationId: store.conversationId, reply: 'Hola.', intent: 'OTHER', resolved: false } as ChatResponse);
  });

  const confirmResponse = (orderId: number): ChatResponse => ({
    conversationId: store.conversationId,
    reply: '¿Confirmas?',
    intent: 'CANCEL',
    resolved: false,
    confirm: {
      orderId,
      title: `¿Confirmas la cancelación del pedido #${orderId}?`,
      warning: 'Esta acción no se puede deshacer.',
      confirmLabel: 'Sí, cancelar el pedido',
      confirmAction: 'CONFIRM_CANCEL',
      cancelLabel: 'No, conservarlo',
      cancelAction: 'ABORT_CANCEL',
    },
  });

  it('keeps earlier confirmation buttons but only the last agent message is active', () => {
    store.greet('Ana');
    expect(store.activeIndex()).toBe(0);

    store.send('cancela el 123');
    expect(store.activeIndex()).toBe(-1);
    httpMock.expectOne('/api/copilot/chat').flush(confirmResponse(123));
    expect(store.messages()[2].confirm).toBeTruthy();
    expect(store.activeIndex()).toBe(2);

    store.send('hola');
    expect(store.messages()[2].confirm).toBeTruthy();
    expect(store.activeIndex()).toBe(-1);
    httpMock.expectOne('/api/copilot/chat').flush({
      conversationId: store.conversationId, reply: 'Hola.', intent: 'OTHER', resolved: false,
    } as ChatResponse);
    expect(store.activeIndex()).toBe(4);
  });

  it('act() marks the pressed option as chosen on the active message', () => {
    store.greet('Ana');
    store.send('cancela el 123');
    httpMock.expectOne('/api/copilot/chat').flush(confirmResponse(123));

    store.act('CONFIRM_CANCEL', 123, 'Sí, cancelar el pedido');

    expect(store.messages()[2].chosen).toEqual({ action: 'CONFIRM_CANCEL', targetId: 123 });
    expect(store.messages()[2].confirm).toBeTruthy();
    httpMock.expectOne('/api/copilot/chat').flush({
      conversationId: store.conversationId, reply: 'Hecho.', intent: 'CANCEL', resolved: true,
    } as ChatResponse);
  });

  it('a failed turn keeps the previous card live, with nothing chosen, however many times it fails', () => {
    store.greet('Ana');
    store.send('cancela el 123');
    httpMock.expectOne('/api/copilot/chat').flush(confirmResponse(123));

    for (let attempt = 0; attempt < 2; attempt++) {
      store.act('CONFIRM_CANCEL', 123, 'Sí, cancelar el pedido');
      httpMock.expectOne('/api/copilot/chat')
        .error(new ProgressEvent('error'), { status: 503, statusText: 'Unavailable' });

      expect(store.activeIndex()).toBe(2);
      expect(store.messages()[2].chosen).toBeUndefined();
    }
  });

  it('act() sends nothing when the last message is not an assistant message', () => {
    store.act('PICK_ORDER', 456, 'Pedido #456');

    expect(store.messages().length).toBe(0);
    httpMock.expectNone('/api/copilot/chat');
  });

  it('send() ignores empty text', () => {
    store.send('   ');
    expect(store.messages().length).toBe(0);
    expect(store.sending()).toBeFalse();
    httpMock.expectNone('/api/copilot/chat');
  });

  it('newConversation() regenerates the threadId and clears the history except the greeting', () => {
    const original = store.conversationId;
    store.send('hola');
    httpMock.expectOne('/api/copilot/chat').flush({
      conversationId: original,
      reply: '¡Hola!',
      intent: 'OTHER',
      resolved: false,
    } as ChatResponse);

    store.newConversation('Ana');
    expect(store.conversationId).not.toBe(original);
    expect(store.messages().length).toBe(1);
    expect(store.messages()[0].from).toBe('agent');
  });
});
