/** Bind assets to the manifest that announced them, not the currently active generation. */
export function dashboardAsset(manifest: { generation?: unknown } | null | undefined, file: string) {
  const id = manifest?.generation;
  if (id === undefined) return file; // CLI and older deployments export flat files.
  if (typeof id !== 'string' || !/^[0-9a-f]{32}$/.test(id)) throw new Error('Invalid dashboard generation');
  return `generations/${id}/${file}`;
}
