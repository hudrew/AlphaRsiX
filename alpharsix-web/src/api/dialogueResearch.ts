import { apiRequest } from './client';

export type DialogueCard = {
  symbol: 'XAUUSD.s';
  observationSeconds: 5 | 10;
  outcomeSeconds: 10 | 30;
  thresholdMinUsd: number;
  thresholdStepUsd: number;
  thresholdMaxUsd: number;
  direction: 'BOTH' | 'LONG' | 'SHORT';
  priceLevelMode: 'RANGE_15M';
  quoteAgeMs: number;
  delayMs: number;
  commissionUsd: number;
  slippageUsd: number;
};

export type DialogueCapability = {
  dataVersion: 'synthetic-xauusd-v1';
  classification: 'SYNTHETIC';
  formalAvailable: false;
  reason: string;
};

export type DialogueCell = {
  band: 'LOW' | 'MID' | 'HIGH';
  thresholdUsd: number;
  direction: 'LONG' | 'SHORT';
  events: number;
  hits: number;
  netMeanUsd: number | null;
};

export type DialogueRun = {
  id: string;
  state: 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  card: DialogueCard;
  dataVersion: DialogueCapability['dataVersion'];
  cardHash: string;
  createdAtUtcMs: number;
  result?: { disposition: 'INSUFFICIENT_EVIDENCE'; events: number; cells: DialogueCell[] };
  error?: string;
};

const base = '/research/dialogue';
export const dialogueResearch = {
  capabilities: () => apiRequest<DialogueCapability>(base + '/capabilities'),
  draft: (question: string) => apiRequest<{ card: DialogueCard; needsReview: string[]; source: 'LOCAL_TEMPLATE' }>(
    base + '/draft', 'POST', { question }
  ),
  submit: (sessionId: string, dataVersion: DialogueCapability['dataVersion'], card: DialogueCard) =>
    apiRequest<DialogueRun>(base + '/runs', 'POST', { sessionId, card, dataVersion, confirmed: true }),
  list: (sessionId: string) =>
    apiRequest<DialogueRun[]>(base + '/runs?sessionId=' + encodeURIComponent(sessionId)),
  retry: (sessionId: string, id: string) =>
    apiRequest<DialogueRun>(base + '/runs/' + encodeURIComponent(id) + '/retry', 'POST', { sessionId }),
  read: (sessionId: string, id: string) =>
    apiRequest<DialogueRun>(base + '/runs/' + encodeURIComponent(id) + '?sessionId=' + encodeURIComponent(sessionId)),
  cancel: (sessionId: string, id: string) =>
    apiRequest<DialogueRun>(base + '/runs/' + encodeURIComponent(id) + '/cancel', 'POST', { sessionId }),
};
