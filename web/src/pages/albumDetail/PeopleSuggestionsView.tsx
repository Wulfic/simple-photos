/**
 * "Same person?" review (TODO.md §1 O2): one suggested pair at a time —
 * Same person (merge, with Undo), Not the same (never asked again), Skip.
 * Queue logic is the pure `gallery/clusterMerge` module.
 */
import { useCallback, useEffect, useState } from "react";
import { api } from "../../api/client";
import type { FaceCluster, FaceSuggestion } from "../../api/ai";
import AppHeader from "../../components/AppHeader";
import DetailHeader from "../../components/DetailHeader";
import { GallerySkeleton } from "../../components/skeletons";
import { FaceFramedImg } from "../../components/FaceFramedImg";
import { Button } from "../../components/ui/Button";
import { useIdbThumbnailMap } from "../../hooks/useIdbThumbnailMap";
import { useAppNavigate } from "../../hooks/useAppNavigate";
import { useAuthStore } from "../../store/auth";
import { toast } from "../../store/toast";
import { clusterFaceBox } from "../../utils/thumbnailCss";
import {
  current,
  dismissed,
  newQueue,
  remaining,
  skip,
  withoutClusters,
  type ReviewQueue,
} from "../../gallery/clusterMerge";
import { useClusterMerge } from "./useClusterMerge";

export function PeopleSuggestionsView() {
  const navigate = useAppNavigate();
  const [queue, setQueue] = useState<ReviewQueue<FaceSuggestion>>(newQueue([]));
  const [loading, setLoading] = useState(true);
  const [working, setWorking] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setQueue(newQueue(await api.ai.listFaceSuggestions()));
    } catch (e) {
      console.error("Loading People suggestions failed", e);
      toast.error("Couldn't load suggestions");
      setQueue(newQueue([]));
    } finally {
      setLoading(false);
    }
  }, []);
  useEffect(() => {
    void load();
  }, [load]);

  const merge = useClusterMerge({
    kind: "face",
    // After a merge drop the stale pairs locally; after an undo the merged-away
    // people exist again, so ask the server for a fresh queue.
    onChanged: (gone) => (gone.length > 0 ? setQueue((q) => withoutClusters(q, gone)) : void load()),
  });

  const pair = current(queue);

  const same = async () => {
    if (!pair) return;
    setWorking(true);
    await merge.mergeNow([pair.target, pair.other]);
    setWorking(false);
  };
  const different = async () => {
    if (!pair) return;
    setWorking(true);
    try {
      await api.ai.dismissFaceSuggestion(pair.target.id, pair.other.id);
      setQueue((q) => dismissed(q, pair));
    } catch (e) {
      console.error(`Dismissing suggestion ${pair.target.id}/${pair.other.id} failed`, e);
      toast.error("Couldn't save that answer");
    } finally {
      setWorking(false);
    }
  };

  const busy = working || merge.busy;
  return (
    <div className="min-h-screen bg-canvas">
      <AppHeader />
      <main className="p-4 max-w-2xl mx-auto">
        <DetailHeader
          backTo="/albums/smart-people"
          backTitle="Back to People"
          title="Same person?"
          count={!loading && pair ? `${remaining(queue)} left` : undefined}
        />
        {loading ? (
          <GallerySkeleton />
        ) : !pair ? (
          <div className="text-center py-12 border-2 border-dashed border-edge-strong rounded-lg space-y-3">
            <p className="text-fg-muted">No more suggestions.</p>
            <div className="flex justify-center gap-2">
              <Button variant="ghost" size="md" onClick={() => void load()}>
                Check again
              </Button>
              <Button variant="primary" size="md" onClick={() => navigate("/albums/smart-people")}>
                Back to People
              </Button>
            </div>
          </div>
        ) : (
          <div className="space-y-6" data-testid="suggestion-pair">
            <p className="text-sm text-fg-muted text-center">
              Are these the same person? Saying yes puts all their photos under one person.
            </p>
            <PairTiles pair={pair} />
            <div className="flex flex-wrap justify-center gap-2">
              <Button variant="primary" size="md" disabled={busy} onClick={() => void same()}>
                Same person
              </Button>
              <Button variant="ghost" size="md" disabled={busy} onClick={() => void different()}>
                Not the same
              </Button>
              <Button variant="ghost" size="md" disabled={busy} onClick={() => setQueue((q) => skip(q))}>
                Skip
              </Button>
            </div>
          </div>
        )}
      </main>
      {merge.dialog}
    </div>
  );
}

function PairTiles({ pair }: { pair: FaceSuggestion }) {
  const { accessToken } = useAuthStore();
  const sides: Array<[string, FaceCluster]> = [
    ["t", pair.target],
    ["o", pair.other],
  ];
  const thumbs = useIdbThumbnailMap(
    sides.map(([key, c]) => ({ key, photoId: c.representative })),
    {
      fallbackUrl: (id) =>
        accessToken ? `${api.photos.thumbUrl(id)}?token=${accessToken}` : api.photos.thumbUrl(id),
    },
  );
  return (
    <div className="grid grid-cols-2 gap-4">
      {sides.map(([key, c]) => (
        <div key={key} className="card p-3 text-center">
          <div className="relative aspect-square rounded-lg overflow-hidden bg-surface-raised mb-2">
            {thumbs[key] && (
              <FaceFramedImg src={thumbs[key]} alt={c.label || "Unknown"} box={clusterFaceBox(c)} />
            )}
          </div>
          <p className="font-medium text-sm truncate">{c.label || "Unknown Person"}</p>
          <p className="text-xs text-fg-muted">
            {c.photo_count} photo{c.photo_count !== 1 ? "s" : ""}
            {c.photo_count < 2 ? " · not shown in People" : ""}
          </p>
        </div>
      ))}
    </div>
  );
}
