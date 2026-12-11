import { h } from "./dom.ts";

/** Artwork is read from the user's installed jar, never included in the application. */
export const artUrl = (key: string) => `/v1/art?k=${encodeURIComponent(key)}`;
const unavailable = new Set<string>();

export function itemImage(id: string, size: number): HTMLElement {
  const name = id.replace(/^minecraft:/, "");
  const key = `item/${name}`;
  const label = name.replace(/_/g, " ");
  const image = h("img", { class: "px", width: size, height: size, alt: "", draggable: false,
    hidden: unavailable.has(key), src: unavailable.has(key) ? undefined : artUrl(key),
    onerror: (event: Event) => {
      const target = event.currentTarget as HTMLImageElement;
      unavailable.add(key);
      target.hidden = true;
      target.parentElement?.classList.add("art-missing");
    },
  });
  const wrapper = h("span", { class: `item-art${unavailable.has(key) ? " art-missing" : ""}`, role: "img", "aria-label": label, title: label },
    h("span", { class: "tile", "aria-hidden": "true" }, label.slice(0, 2).toUpperCase()), image);
  wrapper.style.width = wrapper.style.height = `${size}px`;
  return wrapper;
}

export function spriteImage(key: string, size: number, cls = "px"): HTMLElement {
  if (key.startsWith("item/") || key.startsWith("block/")) return itemImage(`minecraft:${key.slice(key.indexOf("/") + 1)}`, size);
  return h("img", { class: cls, width: size, height: size, alt: "", draggable: false,
    hidden: unavailable.has(key), src: unavailable.has(key) ? undefined : artUrl(key),
    onerror: (event: Event) => { unavailable.add(key); (event.currentTarget as HTMLImageElement).hidden = true; },
  });
}
