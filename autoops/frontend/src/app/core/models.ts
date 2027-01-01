// Mirrors the DTOs of POST /search in the backend (SearchRequest, SearchResponse, DocChunk).

export type Origin = 'markdown-local' | 'git' | 'wikijs';

export interface DocCitation {
  source: string;
  title: string;
  section: string;
  // Canonical link anchored to the section; empty when the origin is not browsable (markdown-local).
  url: string;
  origin: Origin;
  score: number;
}

export type Confidence = 'high' | 'medium' | 'low' | 'none';

// Why the judge lowered the confidence.
export type Doubt = 'unsupported' | 'unanswered';

export interface SearchRequest {
  query: string;
}

export interface SearchResponse {
  answer: string;
  citations: DocCitation[];
  // Null when the models did not answer: the text says so and there are no citations.
  confidence: Confidence | null;
  // With it, the n-th citation is the footnote n of the answer.
  cited: boolean;
  // Null when the judge did not lower the confidence.
  doubt: Doubt | null;
}

export interface SearchMessage {
  from: 'user' | 'agent';
  text: string;
  at: Date;
  citations?: DocCitation[];
  confidence?: Confidence | null;
  cited?: boolean;
  doubt?: Doubt | null;
  error?: boolean;
}
