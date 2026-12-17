type Props = Record<string, unknown>;
type Child = Node | string | null | false;
const properties = new WeakMap<HTMLElement, Props>();

export function h<K extends keyof HTMLElementTagNameMap>(tag: K, props: Props = {}, ...children: Child[]): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  applyProperties(node, {}, props);
  properties.set(node, props);
  for (const child of children) if (child !== null && child !== false) node.append(child);
  return node;
}

function applyProperties(node: HTMLElement, previous: Props, next: Props) {
  for (const [key, value] of Object.entries(previous)) {
    if (key.startsWith("on") && value !== next[key]) node.removeEventListener(key.slice(2), value as EventListener);
  }
  for (const [key, value] of Object.entries(next)) {
    if (value === undefined || value === null) continue;
    if (key.startsWith("on")) {
      if (value !== previous[key]) node.addEventListener(key.slice(2), value as EventListener);
    } else if (key === "class") {
      if (node.className !== String(value)) node.className = String(value);
    } else if (key === "src" || key === "href" || key === "value" && node instanceof HTMLOptionElement) {
      // An option without a value attribute adopts its label when the text
      // child is appended. Keep explicit empty values (e.g. Auto) empty.
      if (node.getAttribute(key) !== String(value)) node.setAttribute(key, String(value));
    }
    else if (key.startsWith("aria-") || key.startsWith("data-") || key === "for") node.setAttribute(key, String(value));
    else if (key in node) {
      if ((node as unknown as Props)[key] !== value) (node as unknown as Props)[key] = value;
    } else if (value !== false && value !== null && value !== undefined) node.setAttribute(key, String(value));
  }
}

const keyOf = (node: Node) => node instanceof HTMLElement ? node.id || node.dataset.key || null : null;
const compatible = (a: Node, b: Node) => a.nodeType === b.nodeType && (!(a instanceof Element) || (b instanceof Element && a.tagName === b.tagName));

/** Keep native inputs, focus, scroll containers and modal sessions alive between snapshots. */
export function reconcile(parent: HTMLElement, incoming: Node[]) {
  const keyed = new Map(Array.from(parent.childNodes, node => [keyOf(node), node] as const).filter(([key]) => key !== null));
  let cursor = parent.firstChild;
  for (const source of incoming) {
    const key = keyOf(source);
    let target: Node | null = key ? keyed.get(key) ?? null : cursor && !keyOf(cursor) && compatible(cursor, source) ? cursor : null;
    if (target && !compatible(target, source)) target = null;
    if (!target) { target = source; parent.insertBefore(target, cursor); }
    else {
      if (target !== cursor) parent.insertBefore(target, cursor);
      if (target instanceof HTMLElement && source instanceof HTMLElement) {
        const previous = properties.get(target) ?? {};
        const next = properties.get(source) ?? {};
        for (const attribute of Array.from(target.attributes)) {
          if (attribute.name === "open" && target instanceof HTMLDialogElement) continue;
          if (!source.hasAttribute(attribute.name)) target.removeAttribute(attribute.name);
        }
        for (const attribute of Array.from(source.attributes)) {
          if (target.getAttribute(attribute.name) !== attribute.value) target.setAttribute(attribute.name, attribute.value);
        }
        applyProperties(target, previous, next);
        properties.set(target, next);
        if (!source.hasAttribute("data-preserve")) reconcile(target, Array.from(source.childNodes));
      } else if (target.nodeValue !== source.nodeValue) target.nodeValue = source.nodeValue;
    }
    cursor = target.nextSibling;
  }
  while (cursor) { const next = cursor.nextSibling; parent.removeChild(cursor); cursor = next; }
}
