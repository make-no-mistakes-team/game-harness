/** Parent traversal after a symlink can resolve differently across runtimes. */
export function requireWorldPath(selected: string): string {
  if (selected.split(/[\\/]/).includes(".."))
    throw new Error("Select the world with a path that has no parent (..) components.");
  return selected;
}
