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
    render({ ...orderMessage, chosen: { action: 'PICK_ORDER', orderId: 2 } }, false);
    const [first, second] = buttons('.order-card');
    expect(second.classList).toContain('chosen');
    expect(second.getAttribute('aria-pressed')).toBe('true');
    expect(first.classList).not.toContain('chosen');
    expect(first.disabled && second.disabled).toBeTrue();
  });

  it('keeps the chosen option disabled even if the message is still active', () => {
    render({ ...orderMessage, chosen: { action: 'PICK_ORDER', orderId: 2 } }, true);
    const [first, second] = buttons('.order-card');
    expect(second.disabled).toBeTrue();
    expect(second.getAttribute('aria-disabled')).toBe('true');
    expect(second.getAttribute('aria-pressed')).toBe('true');
    expect(second.title).toBe('Opción elegida');
    expect(first.disabled).toBeTrue();
    expect(first.title).toContain('ya no está disponible');

    render({ ...confirmMessage, chosen: { action: 'ABORT_CANCEL', orderId: 1 } }, true);
    const confirmButtons = buttons('.confirm-buttons button');
    expect(confirmButtons.every(b => b.disabled)).toBeTrue();
    expect(confirmButtons[1].title).toBe('Opción elegida');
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

    expect(triggered).toHaveBeenCalledWith({ action: 'ABORT_CANCEL', orderId: 1, label: 'No' });
  });
});
