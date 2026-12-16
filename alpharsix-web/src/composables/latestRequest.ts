/** Only the most recent asynchronous request may publish a result or an error. */
export function createLatestRequestGuard() {
  let generation = 0;
  return {
    begin() {
      const current = ++generation;
      return () => current === generation;
    },
    invalidate() {
      generation++;
    }
  };
}
