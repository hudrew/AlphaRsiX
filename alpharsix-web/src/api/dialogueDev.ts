import { apiRequest } from './client';
import type { DialogueCard } from './dialogueResearch';

export type DialogueDevWindow = { fromUtcMs: number; toUtcMs: number };
export type DialogueDevInput = {
  id: string;
  label: string;
  planSha256: string;
  evidenceSha256: string;
  venue?: string;
  brokerSymbol?: string;
  train?: DialogueDevWindow | null;
  validation?: DialogueDevWindow | null;
  costsVerified?: boolean;
  card?: DialogueCard | null;
};
export type DialogueDevReadiness = {
  available: boolean;
  reasonCode: string;
  inputs: DialogueDevInput[];
};
export type DialogueDevScore = {
  utcDays: number;
  opportunities: number;
  ordinaryAccepted: number;
  candidateAccepted: number;
  ordinaryAcceptedDays: number;
  candidateAcceptedDays: number;
  baselineMeanUsd: number | null;
  ordinaryMeanUsd: number | null;
  candidateMeanUsd: number | null;
  lowerVsBaselineUsd: number | null;
  lowerVsOrdinaryUsd: number | null;
};
export type DialogueDevResult = {
  stage: 'DEV';
  verdict: string;
  planSha256: string;
  evidenceSha256: string;
  reportSha256: string;
  sourceSha256?: string;
  baselineSha256?: string;
  costSha256?: string;
  training?: DialogueDevScore | null;
  validation?: DialogueDevScore | null;
  candidate?: { band: 'LOW' | 'MID' | 'HIGH'; thresholdUsd: number } | null;
};
export type DialogueDevRun = {
  id: string;
  inputId: string;
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
  createdAt: string | number;
  updatedAt: string | number;
  result?: DialogueDevResult | null;
  reasonCode?: string;
  attempt?: number;
};
const base = '/research/dialogue/dev';
export const dialogueDev = {
  readiness: (signal?: AbortSignal) => apiRequest<DialogueDevReadiness>(base + '/readiness', 'GET', undefined, undefined, signal),
  list: (signal?: AbortSignal) => apiRequest<{ runs: DialogueDevRun[] }>(base + '/runs', 'GET', undefined, undefined, signal),
  read: (id: string, signal?: AbortSignal) =>
    apiRequest<DialogueDevRun>(base + '/runs/' + encodeURIComponent(id), 'GET', undefined, undefined, signal),
  submit: (inputId: string, idempotencyKey: string) =>
    apiRequest<DialogueDevRun>(base + '/runs', 'POST', { inputId, confirmation: true, idempotencyKey }),
  retry: (id: string, attempt: number) => apiRequest<DialogueDevRun>(base + '/runs/' + encodeURIComponent(id) + '/retry', 'POST', { attempt }),
  cancel: (id: string) => apiRequest<DialogueDevRun>(base + '/runs/' + encodeURIComponent(id) + '/cancel', 'POST'),
};
