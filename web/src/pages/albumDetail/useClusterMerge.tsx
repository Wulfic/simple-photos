/**
 * useClusterMerge — the People/Pets merge flow (TODO.md §1 O2): confirm dialog
 * (with a name picker when the selection carries two names) → merge request →
 * a toast with Undo. Decisions live in the pure `gallery/clusterMerge` module.
 */
import { useState } from "react";
import { api } from "../../api/client";
import type { MergeResult, MergeUndoResult } from "../../api/ai";
import { ConfirmDialog } from "../../components/ui/ConfirmDialog";
import { toast } from "../../store/toast";
import {
  planMerge,
  mergeLabel,
  mergeTitle,
  mergeBody,
  PEOPLE_NOUN,
  PETS_NOUN,
  type MergePlan,
} from "../../gallery/clusterMerge";

export type ClusterKind = "face" | "pet";

/** What both FaceCluster and PetCluster carry. */
export interface ClusterLike {
  id: number;
  label: string | null;
  photo_count: number;
}

const errorText = (e: unknown) => (e instanceof Error ? e.message : String(e));

export function useClusterMerge({
  kind,
  onChanged,
}: {
  kind: ClusterKind;
  /** Called after a merge or an undo succeeded — refetch. `mergedAway` lists
   *  the ids that no longer exist after a merge (empty after an undo). */
  onChanged: (mergedAway: number[]) => void;
}) {
  const noun = kind === "face" ? PEOPLE_NOUN : PETS_NOUN;
  const [plan, setPlan] = useState<MergePlan | null>(null);
  const [picked, setPicked] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const mergeCall = (ids: number[], label?: string): Promise<MergeResult> =>
    kind === "face" ? api.ai.mergeFaceClusters(ids, label) : api.ai.mergePetClusters(ids, label);
  const undoCall = (mergeId: string): Promise<MergeUndoResult> =>
    kind === "face" ? api.ai.undoFaceMerge(mergeId) : api.ai.undoPetMerge(mergeId);

  const undo = async (mergeId: string) => {
    try {
      const r = await undoCall(mergeId);
      onChanged([]);
      toast.success(
        r.skipped_faces > 0
          ? `Merge undone. ${r.skipped_faces} face${r.skipped_faces === 1 ? "" : "s"} moved since then stayed where they are.`
          : "Merge undone",
      );
    } catch (e) {
      console.error(`Undo of ${kind} merge ${mergeId} failed`, e);
      toast.error(`Couldn't undo the merge: ${errorText(e)}`);
    }
  };

  const run = async (p: MergePlan, name: string | null): Promise<boolean> => {
    setBusy(true);
    try {
      const res = await mergeCall(p.clusterIds, mergeLabel(p, name));
      setPlan(null);
      onChanged(p.clusterIds.filter((id) => id !== res.merged_into));
      const as = res.label ? ` into “${res.label}”` : "";
      toast.withAction(`Merged ${p.clusterIds.length} ${noun.many}${as}`, {
        label: "Undo",
        run: () => void undo(res.merge_id),
      });
      return true;
    } catch (e) {
      console.error(`Merge of ${kind} clusters ${p.clusterIds.join(",")} failed`, e);
      toast.error(`Couldn't merge: ${errorText(e)}`);
      return false;
    } finally {
      setBusy(false);
    }
  };

  const toPlan = (items: ClusterLike[]) =>
    planMerge(items.map((c) => ({ id: c.id, label: c.label, photoCount: c.photo_count })));

  /** Ask first (Select → Merge). */
  const start = (items: ClusterLike[]) => {
    const p = toPlan(items);
    setPicked(p.needsNamePick ? p.names[0] : null);
    setPlan(p);
  };

  /** The user already said "Same person" — only a name clash still asks.
   *  Resolves true when merged now, false when the dialog took over or it failed. */
  const mergeNow = async (items: ClusterLike[]): Promise<boolean> => {
    const p = toPlan(items);
    if (p.needsNamePick) {
      start(items);
      return false;
    }
    return run(p, null);
  };

  const dialog = plan ? (
    <ConfirmDialog
      title={mergeTitle(plan, noun)}
      body={
        <div className="space-y-3">
          {plan.needsNamePick && (
            <fieldset className="space-y-1">
              <legend className="text-fg mb-1">Keep which name?</legend>
              {plan.names.map((n) => (
                <label key={n} className="flex items-center gap-2 cursor-pointer">
                  <input
                    type="radio"
                    name="merge-name"
                    checked={picked === n}
                    onChange={() => setPicked(n)}
                  />
                  <span className="text-fg">{n}</span>
                </label>
              ))}
            </fieldset>
          )}
          <p>{mergeBody(plan, noun, picked)}</p>
        </div>
      }
      confirmLabel="Merge"
      cancelLabel="Cancel"
      busy={busy}
      busyLabel="Merging…"
      onConfirm={() => void run(plan, picked)}
      onCancel={() => setPlan(null)}
    />
  ) : null;

  return { start, mergeNow, dialog, busy };
}
