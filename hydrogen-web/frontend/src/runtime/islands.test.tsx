import { describe, expect, it, beforeEach, afterEach } from "vitest";
import { act } from "@testing-library/preact";
import { useEffect } from "preact/hooks";
import {
  mountAllIslands,
  registerPreactIsland,
  resetIslandsForTest,
  unmountAllIslands,
} from "./islands";

describe("Hydrogen Islands runtime", () => {
  beforeEach(() => {
    document.body.replaceChildren();
    resetIslandsForTest();
  });

  afterEach(() => {
    unmountAllIslands();
    document.body.replaceChildren();
  });

  it("mounts on registration, cleans up on hydrogen:before-swap, and remounts on hydrogen:load", async () => {
    let effectCleanedUp = 0;

    function TestIsland({ label }: { label: string }) {
      useEffect(() => {
        return () => {
          effectCleanedUp += 1;
        };
      }, []);
      return <span data-test-rendered>{label}</span>;
    }

    const host = document.createElement("div");
    host.setAttribute("data-island", "demo-island");
    host.setAttribute("data-label", "Hello Island");
    document.body.appendChild(host);

    await act(async () => {
      registerPreactIsland("demo-island", TestIsland, (el) => ({
        label: el.getAttribute("data-label") ?? "",
      }));
    });

    expect(host.querySelector("[data-test-rendered]")?.textContent).toBe("Hello Island");
    expect(window.HydrogenIslands?.activeCount()).toBe(1);

    // Simulate soft navigation teardown
    await act(async () => {
      document.dispatchEvent(new CustomEvent("hydrogen:before-swap"));
    });
    expect(effectCleanedUp).toBe(1);
    expect(host.querySelector("[data-test-rendered]")).toBeNull();
    expect(window.HydrogenIslands?.activeCount()).toBe(0);

    // Simulate fresh DOM after soft nav swap + hydrogen:load
    host.setAttribute("data-label", "After Swap");
    await act(async () => {
      document.dispatchEvent(new CustomEvent("hydrogen:load"));
    });
    expect(host.querySelector("[data-test-rendered]")?.textContent).toBe("After Swap");
    expect(window.HydrogenIslands?.activeCount()).toBe(1);

    // Calling mountAll again is idempotent (no duplicate mount)
    mountAllIslands(document);
    expect(window.HydrogenIslands?.activeCount()).toBe(1);
  });
});
