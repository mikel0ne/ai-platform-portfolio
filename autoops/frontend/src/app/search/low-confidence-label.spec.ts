import { lowConfidenceLabel } from './low-confidence-label';

describe('lowConfidenceLabel', () => {
  it('says why the confidence is low', () => {
    expect(lowConfidenceLabel('unsupported')).toBe('No respaldada del todo por las fuentes');
    expect(lowConfidenceLabel('unanswered')).toBe('Puede que no conteste a la pregunta');
    expect(lowConfidenceLabel(null)).toBe('Información tangencial');
  });
});
