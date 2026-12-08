/**
 * "Same person?" / "Same pet?" review (TODO.md §1 O2, O3): one suggested pair
 * at a time — Same (merge, with Undo), Not the same (never asked again), Skip.
 * Queue logic and copy are the pure `gallery/clusterMerge` module.
 */
import { useCallback, useEffect, useState } from "react";
import { api } from "../../api/client";
import type { FaceCluster, PetCluster } from "../../api/ai";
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
  bannerText,
  cardName,
  current,
  dismissed,
  newQueue,
  remaining,
  reviewCopy,
  skip,
  withoutClusters,
  type ReviewKind,
  type ReviewQueue,
  type SuggestionPair,
} from "../../gallery/clusterMerge";
import { useClusterMerge } from "./useClusterMerge";

type Card = FaceCluster | PetCluster;
type Pair = SuggestionPair<Card>;

const listSuggestions = (kind: ReviewKind): Promise<Pair[]> =>
  kind === "face" ? api.ai.listFaceSuggestions() : api.ai.listPetSuggestions();

const dismissSuggestion = (kind: ReviewKind, a: number, b: number): Promise<void> =>
  kind === "face" ? api.ai.dismissFaceSuggestion(a, b) : api.ai.dismissPetSuggestion(a, b);

export function ClusterSuggestionsView({ kind }: { kind: ReviewKind }) {
  const navigate = useAppNavigate();
  const copy = reviewCopy(kind);
  const [queue, setQueue] = useState<ReviewQueue<Pair>>(newQueue([]));
  const [loading, setLoading] = useState(true);
  const [working, setWorking] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setQueue(newQueue(await listSuggestions(kind)));
    } catch (e) {
      console.error(`Loading ${copy.listName} suggestions failed`, e);
      toast.error("Couldn't load suggestions");
      setQueue(newQueue([]));
    } finally {
      setLoading(false);
    }
  }, [kind, copy.listName]);
  useEffect(() => {
    void load();
  }, [load]);

  const merge = useClusterMerge({
    kind,
    // After a merge drop the stale pairs locally; after an undo the merged-away
    // clusters exist again, so ask the server for a fresh queue.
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
      await dismissSuggestion(kind, pair.target.id, pair.other.id);
      setQueue((q) => dismissed(q, pair));
    } catch (e) {
      console.error(`Dismissing ${kind} suggestion ${pair.target.id}/${pair.other.id} failed`, e);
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
          backTo={copy.listPath}
          backTitle={`Back to ${copy.listName}`}
          title={copy.title}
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
              <Button variant="primary" size="md" onClick={() => navigate(copy.listPath)}>
                Back to {copy.listName}
              </Button>
            </div>
          </div>
        ) : (
          <div className="space-y-6" data-testid="suggestion-pair">
            <p className="text-sm text-fg-muted text-center">{copy.question}</p>
            <PairTiles kind={kind} pair={pair} />
            <div className="flex flex-wrap justify-center gap-2">
              <Button variant="primary" size="md" disabled={busy} onClick={() => void same()}>
                {copy.sameLabel}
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

function PairTiles({ kind, pair }: { kind: ReviewKind; pair: Pair }) {
  const { accessToken } = useAuthStore();
  const { listName } = reviewCopy(kind);
  const sides: Array<[string, Card]> = [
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
      {sides.map(([key, c]) => {
        const name = cardName(kind, c);
        return (
          <div key={key} className="card p-3 text-center">
            <div className="relative aspect-square rounded-lg overflow-hidden bg-surface-raised mb-2">
              {thumbs[key] && <FaceFramedImg src={thumbs[key]} alt={name} box={clusterFaceBox(c)} />}
            </div>
            <p className={`font-medium text-sm truncate ${kind === "pet" ? "capitalize" : ""}`}>{name}</p>
            <p className="text-xs text-fg-muted">
              {c.photo_count} photo{c.photo_count !== 1 ? "s" : ""}
              {c.photo_count < 2 ? ` · not shown in ${listName}` : ""}
            </p>
          </div>
        );
      })}
    </div>
  );
}

/** The list-screen banner leading to the review (hidden when count is 0). */
export function SuggestionsBanner({ kind, count }: { kind: ReviewKind; count: number }) {
  const navigate = useAppNavigate();
  if (count <= 0) return null;
  return (
    <button
      onClick={() => navigate(reviewCopy(kind).suggestionsPath)}
      className="mb-4 w-full flex items-center justify-between gap-3 rounded-lg border border-accent-500/30 bg-accent-500/10 px-4 py-3 text-sm text-fg hover:bg-accent-500/20 transition-colors"
      data-testid={kind === "face" ? "people-suggestions-banner" : "pets-suggestions-banner"}
    >
      <span>{bannerText(kind, count)}</span>
      <span className="font-semibold text-accent-500 shrink-0">Review</span>
    </button>
  );
}
