import { Doubt } from '../core/models';

export function lowConfidenceLabel(doubt: Doubt | null | undefined): string {
  switch (doubt) {
    case 'unsupported':
      return 'No respaldada del todo por las fuentes';
    case 'unanswered':
      return 'Puede que no conteste a la pregunta';
    default:
      return 'Información tangencial';
  }
}
