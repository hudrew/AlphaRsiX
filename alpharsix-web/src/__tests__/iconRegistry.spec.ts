import { describe, expect, it } from 'vitest';
import { ADMIN_MENU_TREE } from '@/config/adminMenu';
import { ICON_REGISTRY } from '@/config/iconRegistry';

describe('ICON_REGISTRY', () => {
  it('registers every icon referenced by ADMIN_MENU_TREE', () => {
    const missing: string[] = [];
    for (const domain of ADMIN_MENU_TREE) {
      if (domain.icon && !ICON_REGISTRY[domain.icon]) missing.push(domain.icon);
      if (domain.leaf?.icon && !ICON_REGISTRY[domain.leaf.icon]) missing.push(domain.leaf.icon);
      for (const leaf of domain.children ?? []) {
        if (leaf.icon && !ICON_REGISTRY[leaf.icon]) missing.push(leaf.icon);
      }
      for (const branch of domain.branches ?? []) {
        if (branch.icon && !ICON_REGISTRY[branch.icon]) missing.push(branch.icon);
        for (const leaf of branch.children) {
          if (leaf.icon && !ICON_REGISTRY[leaf.icon]) missing.push(leaf.icon);
        }
      }
    }
    expect(missing).toEqual([]);
  });
});
