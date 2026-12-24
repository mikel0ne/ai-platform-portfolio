import { ComponentFixture, TestBed } from '@angular/core/testing';
import { MessageBubbleComponent } from './message-bubble.component';
import { ChatMessage } from '../core/models';

describe('MessageBubbleComponent actions', () => {
  let fixture: ComponentFixture<MessageBubbleComponent>;
  let component: MessageBubbleComponent;

  const orderMessage: ChatMessage = {
    from: 'agent',
    text: '¿Cuál?',
    at: new Date(),
    ordersSelectable: true,
    orders: [
      { id: 1, description: 'Zapatillas', status: 'PAID' },
      { id: 2, description: 'Camisa', status: 'SHIPPED' },
    ],
  };

  const confirmMessage: ChatMessage = {
    from: 'agent',
    text: '¿Confirmas?',
    at: new Date(),
    confirm: {
      orderId: 1,
      title: 'Cancelar',
      warning: 'Irreversible',
      confirmLabel: 'Sí',
      confirmAction: 'CONFIRM_CANCEL',
      cancelLabel: 'No',
      cancelAction: 'ABORT_CANCEL',
    },
  };

  function render(msg: ChatMessage, actionsEnabled: boolean): void {
    fixture.componentRef.setInput('msg', msg);
    fixture.componentRef.setInput('actionsEnabled', actionsEnabled);
    fixture.detectChanges();
  }

  const buttons = (selector: string): HTMLButtonElement[] =>
    Array.from(fixture.nativeElement.querySelectorAll(selector));

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [MessageBubbleComponent] });
    fixture = TestBed.createComponent(MessageBubbleComponent);
    component = fixture.componentInstance;
  });

  it('enables order cards and confirm buttons when the message is the active one', () => {
    render(orderMessage, true);
    expect(buttons('.order-card').every(b => !b.disabled)).toBeTrue();
  });

  it('enables the confirm buttons on the active message', () => {
    render(confirmMessage, true);
    expect(buttons('.confirm-buttons button').every(b => !b.disabled)).toBeTrue();
  });

  it('disables cards with a tooltip on older messages', () => {
    render(orderMessage, false);
    for (const b of buttons('.order-card')) {
      expect(b.disabled).toBeTrue();
      expect(b.getAttribute('aria-disabled')).toBe('true');
      expect(b.title).toContain('ya no está disponible');
    }
  });

  it('disables confirm buttons on older messages', () => {
    render(confirmMessage, false);
    expect(buttons('.confirm-buttons button').every(b => b.disabled)).toBeTrue();
  });

  it('highlights the chosen option and disables the whole group', () => {
    render({ ...orderMessage, chosen: { action: 'PICK_ORDER', targetId: 2 } }, false);
    const [first, second] = buttons('.order-card');
    expect(second.classList).toContain('chosen');
    expect(second.getAttribute('aria-pressed')).toBe('true');
    expect(first.classList).not.toContain('chosen');
    expect(first.disabled && second.disabled).toBeTrue();
  });

  it('emits nothing when a disabled button is clicked', () => {
    const picked = jasmine.createSpy('picked');
    const triggered = jasmine.createSpy('triggered');
    component.orderSelected.subscribe(picked);
    component.actionTriggered.subscribe(triggered);

    render(orderMessage, false);
    buttons('.order-card')[0].click();
    component.selectOrder(orderMessage.orders![0]);

    render(confirmMessage, false);
    buttons('.confirm-buttons button')[0].click();
    component.triggerAction('CONFIRM_CANCEL', 1, 'Sí');

    expect(picked).not.toHaveBeenCalled();
    expect(triggered).not.toHaveBeenCalled();
  });

  it('emits the action when the active message is clicked', () => {
    const triggered = jasmine.createSpy('triggered');
    component.actionTriggered.subscribe(triggered);

    render(confirmMessage, true);
    buttons('.confirm-buttons button')[1].click();

    expect(triggered).toHaveBeenCalledWith({ action: 'ABORT_CANCEL', targetId: 1, label: 'No' });
  });

  it('shows the drafted incident and its buttons point at the draft', () => {
    render({
      from: 'agent', text: 'Revísala', at: new Date(),
      confirm: {
        draftId: 3,
        ticket: { subject: 'Portátil que no enciende', description: 'Llegó <b>roto</b>.', orderId: 123 },
        title: '¿Confirmas que se abra esta incidencia?', warning: 'Todavía no se ha enviado.',
        confirmLabel: 'Sí, abrir la incidencia', confirmAction: 'CONFIRM_TICKET',
        cancelLabel: 'No, descartarla', cancelAction: 'ABORT_TICKET',
      },
    }, true);
    const triggered = spyOn(component.actionTriggered, 'emit');

    const preview: HTMLElement = fixture.nativeElement.querySelector('.ticket-preview');
    expect(preview.textContent).toContain('Portátil que no enciende');
    expect(preview.textContent).toContain('Pedido #123');
    expect(preview.textContent).toContain('Llegó <b>roto</b>.');
    fixture.nativeElement.querySelector('.btn-ticket').click();
    expect(triggered).toHaveBeenCalledWith({ action: 'CONFIRM_TICKET', targetId: 3, label: 'Sí, abrir la incidencia' });
  });

  it('shows when the return was requested, and nothing when the date is unknown', () => {
    const card = { code: 'RET-0789', description: 'Monitor', status: 'RETURN_REQUESTED' };
    render({
      from: 'agent', text: 'Aquí la tienes', at: new Date(),
      returns: [{ ...card, id: 789, createdAt: '2026-12-01T10:15:30' }, { ...card, id: 790, createdAt: null }],
    }, true);

    const statuses = Array.from<HTMLElement>(fixture.nativeElement.querySelectorAll('.return-status'))
      .map(e => e.textContent!.trim());
    expect(statuses).toEqual(['Devolución iniciada el 01/12/2026 10:15', 'Devolución iniciada']);
  });
});
