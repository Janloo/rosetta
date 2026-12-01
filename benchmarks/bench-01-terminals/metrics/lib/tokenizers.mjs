import { getEncoding } from 'js-tiktoken';
import { fromPreTrained } from '@lenml/tokenizer-gemma';

export const TOKENIZER_IDS = Object.freeze([
  'o200k_base',
  'cl100k_base',
  'gemma_sentencepiece'
]);

export const TOKENIZER_METADATA = Object.freeze({
  o200k_base: {
    family: 'tiktoken_bpe',
    library: 'js-tiktoken',
    encoding: 'o200k_base'
  },
  cl100k_base: {
    family: 'tiktoken_bpe',
    library: 'js-tiktoken',
    encoding: 'cl100k_base'
  },
  gemma_sentencepiece: {
    family: 'sentencepiece_bpe',
    library: '@lenml/tokenizer-gemma',
    addSpecialTokens: false
  }
});

/**
 * Creates an empty token count object across all registered tokenizers.
 */
export function emptyTokenCounts() {
  return {
    o200k_base: 0,
    cl100k_base: 0,
    gemma_sentencepiece: 0
  };
}

/**
 * Adds token counts from delta into target accumulator in place.
 */
export function addTokenCounts(target, delta) {
  for (const id of TOKENIZER_IDS) {
    target[id] += delta[id] ?? 0;
  }
  return target;
}

/**
 * Counts newline-terminated or final-line lines in a UTF-8 text string.
 */
export function countLines(text) {
  if (!text || text.length === 0) {
    return 0;
  }
  const normalized = text.endsWith('\n') ? text.slice(0, -1).replace(/\r$/, '') : text;
  if (normalized.length === 0) {
    return 1;
  }
  return normalized.split(/\r?\n/).length;
}

/**
 * Loads all 3 offline tokenizers across 2 distinct tokenizer families.
 */
export function loadTokenizers() {
  const o200k = getEncoding('o200k_base');
  const cl100k = getEncoding('cl100k_base');
  const gemma = fromPreTrained();

  function countTokens(text) {
    if (!text || text.length === 0) {
      return emptyTokenCounts();
    }
    return {
      o200k_base: o200k.encode(text, [], []).length,
      cl100k_base: cl100k.encode(text, [], []).length,
      // Disable automatic <bos> insertion so per-file counts reflect raw text tokens fairly.
      gemma_sentencepiece: gemma.encode(text, { add_special_tokens: false }).length
    };
  }

  return {
    metadata: TOKENIZER_METADATA,
    countTokens
  };
}

/**
 * Extracts raw fault items from a fault harness report regardless of wrapper key.
 */
export function extractFaultItems(faultsReport) {
  if (!faultsReport) {
    return [];
  }
  if (Array.isArray(faultsReport.faults)) {
    return faultsReport.faults;
  }
  if (Array.isArray(faultsReport.results)) {
    return faultsReport.results;
  }
  if (Array.isArray(faultsReport.scenarios)) {
    return faultsReport.scenarios;
  }
  if (Array.isArray(faultsReport)) {
    return faultsReport;
  }
  return [];
}

/**
 * Computes byte, line, and multi-tokenizer diagnostic bloat from fault diagnosticSnippet strings.
 */
export function computeDiagnosticBloat(faultsReport, tokenizerSuite, sourceReportPath = null) {
  const items = extractFaultItems(faultsReport);
  const perFault = [];
  const total = {
    bytes: 0,
    lines: 0,
    tokens: emptyTokenCounts()
  };

  for (const item of items) {
    if (!item || typeof item !== 'object') {
      continue;
    }
    let rawSnippet = Array.isArray(item.diagnosticSnippet)
      ? item.diagnosticSnippet.join('\n')
      : item.diagnosticSnippet;
    if ((typeof rawSnippet !== 'string' || rawSnippet.trim().length === 0) && item.subcases && typeof item.subcases === 'object') {
      const subParts = Object.values(item.subcases)
        .map((sub) => (Array.isArray(sub?.diagnosticSnippet) ? sub.diagnosticSnippet.join('\n') : sub?.diagnosticSnippet))
        .filter((s) => typeof s === 'string' && s.trim().length > 0);
      rawSnippet = subParts.join('\n');
    }
    if (typeof rawSnippet !== 'string' || rawSnippet.trim().length === 0) {
      continue;
    }

    const bytes = Buffer.byteLength(rawSnippet, 'utf8');
    const lines = countLines(rawSnippet);
    const tokens = tokenizerSuite.countTokens(rawSnippet);

    perFault.push({
      id: item.id ?? item.faultId ?? item.code ?? 'UNKNOWN',
      title: item.title ?? item.name ?? item.description ?? null,
      bytes,
      lines,
      tokens
    });

    total.bytes += bytes;
    total.lines += lines;
    addTokenCounts(total.tokens, tokens);
  }

  return {
    sourceReport: sourceReportPath,
    faultCountWithDiagnostics: perFault.length,
    perFault,
    total
  };
}
