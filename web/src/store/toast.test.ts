import { describe, it, expect, beforeEach } from "vitest";
import { toast, useToastStore } from "./toast";

describe("toast store", () => {
  beforeEach(() => useToastStore.getState().clear());

  it("de-dupes an identical plain message", () => {
    toast.error("Network down");
    toast.error("Network down");
    expect(useToastStore.getState().toasts).toHaveLength(1);
  });

  it("never de-dupes toasts that carry an action — each Undo undoes a different merge", () => {
    const undone: string[] = [];
    toast.withAction("Merged 2 people", { label: "Undo", run: () => undone.push("m1") });
    toast.withAction("Merged 2 people", { label: "Undo", run: () => undone.push("m2") });
    const ts = useToastStore.getState().toasts;
    expect(ts).toHaveLength(2);
    ts.forEach((t) => t.action?.run());
    expect(undone).toEqual(["m1", "m2"]);
    expect(ts[0].duration).toBe(10000);
    expect(ts[0].kind).toBe("success");
  });

  it("a plain toast does not swallow an action toast with the same text", () => {
    toast.success("Merged 2 people");
    toast.withAction("Merged 2 people", { label: "Undo", run: () => {} });
    expect(useToastStore.getState().toasts.map((t) => Boolean(t.action))).toEqual([false, true]);
  });
});
