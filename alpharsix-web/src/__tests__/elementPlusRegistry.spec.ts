import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { ELEMENT_PLUS_COMPONENTS } from '@/config/elementPlusRegistry';

function walkVueFiles(dir: string): string[] {
  const out: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === '__tests__') continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      out.push(...walkVueFiles(full));
    } else if (entry.name.endsWith('.vue')) {
      out.push(full);
    }
  }
  return out;
}

function kebabToElPascal(kebab: string): string {
  return 'El' + kebab.split('-').map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join('');
}

describe('ELEMENT_PLUS_COMPONENTS allowlist', () => {
  it('registers every <el-*> tag referenced in src/**/*.vue templates', () => {
    const srcRoot = path.resolve(process.cwd(), 'src');
    const missing = new Set<string>();
    const tagRe = /<el-([a-z0-9-]+)/g;

    for (const file of walkVueFiles(srcRoot)) {
      const text = fs.readFileSync(file, 'utf8');
      let match: RegExpExecArray | null;
      while ((match = tagRe.exec(text)) !== null) {
        const pascal = kebabToElPascal(match[1]);
        if (!(pascal in ELEMENT_PLUS_COMPONENTS)) {
          missing.add(`${pascal} (${path.relative(srcRoot, file)})`);
        }
      }
    }

    expect([...missing]).toEqual([]);
  });
});
