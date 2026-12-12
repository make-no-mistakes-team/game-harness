/** Vanilla can continue shutdown after a failed player write. */
export function playerSaveFailed(line: string) {
  return /\[(?:Server thread|IO-Worker-\d+)\/(?:WARN|ERROR)\]:.*(?:Failed to save player data|Failed to save player|Couldn.t save player)/i.test(line);
}
