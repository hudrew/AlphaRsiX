/**
 * Decodes uploaded MT5 text files (.set, .csv, .jsonl), automatically handling
 * UTF-16 LE BOM (FF FE), UTF-16 BE BOM (FE FF), and UTF-8 (with or without BOM).
 */
export function decodeBytesWithBom(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  if (bytes.length >= 2 && bytes[0] === 0xff && bytes[1] === 0xfe) {
    return new TextDecoder('utf-16le').decode(bytes.subarray(2));
  }
  if (bytes.length >= 2 && bytes[0] === 0xfe && bytes[1] === 0xff) {
    return new TextDecoder('utf-16be').decode(bytes.subarray(2));
  }
  if (bytes.length >= 3 && bytes[0] === 0xef && bytes[1] === 0xbb && bytes[2] === 0xbf) {
    return new TextDecoder('utf-8').decode(bytes.subarray(3));
  }
  return new TextDecoder('utf-8').decode(bytes);
}

export async function readTextFileAutoEncoding(file: File): Promise<string> {
  const buf = await file.arrayBuffer();
  return decodeBytesWithBom(buf);
}

/**
 * Parses a YYYY-MM-DD date string into UTC midnight milliseconds (eliminating local timezone offset drift).
 */
export function parseUtcDateStartMs(ymd: string): number {
  const parts = ymd.trim().split('-').map(Number);
  if (parts.length !== 3 || parts.some((n) => !Number.isFinite(n))) {
    return Number.NaN;
  }
  return Date.UTC(parts[0], parts[1] - 1, parts[2], 0, 0, 0, 0);
}

export function formatUtcDateYmd(utcMs: number): string {
  if (!Number.isFinite(utcMs) || utcMs <= 0) return '';
  return new Date(utcMs).toISOString().slice(0, 10);
}
