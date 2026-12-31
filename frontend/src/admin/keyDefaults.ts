import { embeddingModel } from '../shared/directApi.ts';
/**
 * Values the key forms start with. Change them here only; they affect new keys, never existing ones.
 * Models are not listed: the forms preselect whatever latestModels() finds in the price list.
 */
export const DIRECT_KEY_DEFAULTS = { weeklyBudgetUsd: 25, rpm: 120, maxOutputTokens: 16384 };
export const BROKER_KEY_DEFAULTS = { weeklyBudgetUsd: 25, maxOutputTokens: 16384 };

/** What the server accepts (VirtualKeyRequestController and AdminInput). */
export const DIRECT_KEY_LIMITS = { budget: [0.01, 100], rpm: [1, 120], maxOutputTokens: [1, 128000], models: 20 } as const;
export const BROKER_KEY_MAX_MODELS = 50;

/** Embedding models the broker prices itself (EmbeddingRequests). Admin keys must explicitly select them. */
export const EMBEDDING_MODELS = [{ model: embeddingModel, inputUsdPerMTok: 0.02 }];
