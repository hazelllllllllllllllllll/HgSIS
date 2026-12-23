import { type ComponentType, h, render } from "preact";

export interface HydrogenNavBridge {
  onCleanup?: (fn: () => void) => void;
}

export interface IslandCleanup {
  unmount: () => void;
}

export type IslandMounter = (element: HTMLElement) => IslandCleanup | (() => void) | void;

export interface HydrogenIslandsRegistry {
  register: (name: string, mounter: IslandMounter, selector?: string) => void;
  mountAll: (root?: ParentNode) => void;
  unmountAll: () => void;
  activeCount: () => number;
}

declare global {
  interface Window {
    HydrogenNav?: HydrogenNavBridge;
    HydrogenIslands?: HydrogenIslandsRegistry;
  }
}

const MOUNTED_ATTR = "data-island-mounted";

interface ActiveMount {
  element: HTMLElement;
  cleanup: () => void;
}

interface RegisteredIsland {
  mounter: IslandMounter;
  selector: string;
}

const mounters = new Map<string, RegisteredIsland>();
const activeMounts = new Set<ActiveMount>();
let lifecycleWired = false;

function unmountOne(entry: ActiveMount): void {
  if (!activeMounts.delete(entry)) {
    return;
  }
  try {
    entry.cleanup();
  } catch {
    // Isolate per-island teardown errors from navigation
  } finally {
    entry.element.removeAttribute(MOUNTED_ATTR);
  }
}

export function unmountAllIslands(): void {
  const snapshot = Array.from(activeMounts);
  for (const entry of snapshot) {
    unmountOne(entry);
  }
}

function mountElement(element: HTMLElement, mounter: IslandMounter): void {
  if (element.getAttribute(MOUNTED_ATTR) === "1") {
    return;
  }
  element.setAttribute(MOUNTED_ATTR, "1");
  const result = mounter(element);
  const cleanup =
    typeof result === "function"
      ? result
      : result && typeof result.unmount === "function"
        ? () => result.unmount()
        : () => {
            render(null, element);
          };

  const entry: ActiveMount = { element, cleanup };
  activeMounts.add(entry);

  if (window.HydrogenNav && typeof window.HydrogenNav.onCleanup === "function") {
    window.HydrogenNav.onCleanup(() => unmountOne(entry));
  }
}

export function mountAllIslands(root: ParentNode = document): void {
  // Prune any mounts whose host element was detached externally.
  for (const entry of Array.from(activeMounts)) {
    if (!entry.element.isConnected) {
      unmountOne(entry);
    }
  }

  for (const [, entry] of mounters.entries()) {
    const hosts = root.querySelectorAll<HTMLElement>(entry.selector);
    hosts.forEach((host) => mountElement(host, entry.mounter));
  }
}

function ensureLifecycleWired(): void {
  if (lifecycleWired) {
    return;
  }
  lifecycleWired = true;

  document.addEventListener("hydrogen:before-swap", () => {
    unmountAllIslands();
  });

  document.addEventListener("hydrogen:load", () => {
    mountAllIslands(document);
  });

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", () => mountAllIslands(document), { once: true });
  }
}

/**
 * Registers a custom island mounter invoked on initial load and every `hydrogen:load` soft navigation,
 * with automatic unmount on `hydrogen:before-swap` and `HydrogenNav.onCleanup`.
 */
export function registerIslandMounter(
  name: string,
  mounter: IslandMounter,
  selector: string = `[data-island="${name}"]`
): void {
  ensureLifecycleWired();
  mounters.set(name, { mounter, selector });

  if (!window.HydrogenIslands) {
    window.HydrogenIslands = {
      register: registerIslandMounter,
      mountAll: mountAllIslands,
      unmountAll: unmountAllIslands,
      activeCount: () => activeMounts.size,
    };
  }

  if (document.readyState !== "loading") {
    mountAllIslands(document);
  }
}

/**
 * Convenience wrapper for single-root Preact islands whose props are parsed from host data attributes.
 */
export function registerPreactIsland<P extends object>(
  name: string,
  Component: ComponentType<P>,
  parseProps: (element: HTMLElement) => P
): void {
  registerIslandMounter(name, (element) => {
    const props = parseProps(element);
    element.replaceChildren();
    render(h(Component, props), element);
    return () => {
      render(null, element);
    };
  });
}

export function resetIslandsForTest(): void {
  unmountAllIslands();
  mounters.clear();
}
