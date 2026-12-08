/**
 * SmartClusterList — shared list view for the auto-generated "cluster" smart
 * albums (Trips, Memories, Pets, People). Each of those used to hand-roll the
 * same scaffold: AppHeader, a back-to-Albums header, a loading skeleton, an
 * empty state, and a grid of representative-thumbnail cards. They differ only
 * in their data source, card layout (rectangular vs circular avatar), labels,
 * and per-card text — all expressed here as props.
 *
 * Representative thumbnails come from the shared useIdbThumbnailMap hook.
 */
import { useEffect, useRef, useState, type ReactNode } from "react";
import { useAppNavigate } from "../../hooks/useAppNavigate";
import AppHeader from "../../components/AppHeader";
import { GallerySkeleton } from "../../components/skeletons";
import DetailHeader from "../../components/DetailHeader";
import { FaceFramedImg } from "../../components/FaceFramedImg";
import type { FaceBox } from "../../utils/thumbnailCss";
import { useIdbThumbnailMap } from "../../hooks/useIdbThumbnailMap";
import { Button } from "../../components/ui/Button";

export interface ClusterCard {
  /** Stable id — used as the thumbnail-map key and the React key. */
  key: string | number;
  /** Representative server photo id (or null to show the placeholder). */
  photoId: string | null;
  /** Route navigated to when the card is clicked. */
  href: string;
  /** Card title (city / memory name / pet or person label). */
  title: string;
  /** `alt` text for the thumbnail image. */
  alt: string;
  /** Muted text line(s) rendered under the title. */
  meta: ReactNode;
  /** Face (or pet) box the square "avatar" tile frames onto — People and Pets
   *  (see `FaceFramedImg`). The framed image is positioned absolutely, which is
   *  why the tile body is `relative`. Ignored by the 16:9 "card" variant. */
  faceBox?: FaceBox | null;
}

interface SmartClusterListProps<T> {
  title: string;
  /** Back-arrow destination. Defaults to the Albums index. */
  backTo?: string;
  emptyTitle: string;
  emptyHint?: string;
  /** "card" = rectangular landscape tile; "avatar" = circular portrait tile. */
  variant: "card" | "avatar";
  /** Placeholder icon rendered when a card has no thumbnail. */
  placeholder: ReactNode;
  /** Extra classes for the card title (e.g. "capitalize" for pets). */
  titleClassName?: string;
  /** Fetch the clusters. */
  load: () => Promise<T[]>;
  /** Map one cluster to its card descriptor. */
  toCard: (item: T) => ClusterCard;
  /** Server-thumbnail fallback used when no cached thumbnail exists. */
  fallbackUrl?: (photoId: string) => string;
  /** When set, replaces the default `navigate(card.href)` on card click —
   *  used by the "assign a face to this person" picker flow. */
  onCardClick?: (item: T) => void;
  /** Optional banner rendered above the grid (e.g. the assign-mode prompt). */
  notice?: ReactNode;
  /** O2: enables "Select" → tap cards → "Merge". `onMerge` gets the selected
   *  items (≥ 2) and owns the confirm dialog and the request; bump `reloadKey`
   *  afterwards to refetch. Ignored while `onCardClick` is set (assign mode). */
  selection?: { nounMany: string; onMerge: (items: T[]) => void };
  /** Refetch whenever this changes (after a merge or its undo). */
  reloadKey?: number;
  /** Rendered after the page — the merge dialog. */
  overlay?: ReactNode;
}

const GRID_CLASS: Record<"card" | "avatar", string> = {
  card: "grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 gap-4",
  avatar: "grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5 gap-4",
};

export default function SmartClusterList<T>({
  title,
  backTo = "/albums",
  emptyTitle,
  emptyHint,
  variant,
  placeholder,
  titleClassName,
  load,
  toCard,
  fallbackUrl,
  onCardClick,
  notice,
  selection,
  reloadKey = 0,
  overlay,
}: SmartClusterListProps<T>) {
  const navigate = useAppNavigate();
  const [items, setItems] = useState<T[]>([]);
  const [loading, setLoading] = useState(true);
  const [selecting, setSelecting] = useState(false);
  const [selected, setSelected] = useState<Set<string | number>>(new Set());
  const canSelect = selection != null && onCardClick == null;

  // Ref so an inline `load` closure doesn't need to be an effect dependency.
  const loadRef = useRef(load);
  loadRef.current = load;

  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const data = await loadRef.current();
        if (!cancelled) setItems(data);
      } catch (e) {
        // Feature (geo / AI) may not be enabled — an empty list is the answer.
        console.warn(`SmartClusterList(${title}): load failed`, e);
      }
      if (!cancelled) setLoading(false);
    })();
    // A reload ends any selection: the ids may no longer exist.
    setSelecting(false);
    setSelected(new Set());
    return () => { cancelled = true; };
  }, [reloadKey, title]);

  const entries = items.map((item) => ({ item, card: toCard(item) }));
  const thumbUrls = useIdbThumbnailMap(
    entries.map(({ card }) => ({ key: card.key, photoId: card.photoId })),
    fallbackUrl ? { fallbackUrl } : undefined,
  );

  const toggle = (key: string | number) =>
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  const stopSelecting = () => {
    setSelecting(false);
    setSelected(new Set());
  };

  return (
    <div className="min-h-screen bg-canvas">
      <AppHeader />
      <main className={`p-4 ${selecting ? "pb-24" : ""}`}>
        <DetailHeader
          backTo={backTo}
          backTitle="Back to Albums"
          title={title}
          actions={
            canSelect && entries.length > 1 ? (
              <Button
                variant="ghost"
                size="md"
                onClick={() => (selecting ? stopSelecting() : setSelecting(true))}
                data-testid="cluster-select-toggle"
              >
                {selecting ? "Cancel" : "Select"}
              </Button>
            ) : undefined
          }
        />

        {selecting && (
          <p className="mb-4 text-sm text-fg-muted">
            Tap the {selection?.nounMany} that are the same, then Merge.
          </p>
        )}
        {!selecting && notice}

        {loading ? (
          <GallerySkeleton />
        ) : entries.length === 0 ? (
          <div className="text-center py-12 border-2 border-dashed border-edge-strong rounded-lg">
            <p className="text-fg-muted">{emptyTitle}</p>
            {emptyHint && <p className="text-fg-muted text-sm mt-1">{emptyHint}</p>}
          </div>
        ) : (
          <div className={GRID_CLASS[variant]}>
            {entries.map(({ item, card }) => (
              <ClusterTile
                key={card.key}
                card={card}
                variant={variant}
                titleClassName={titleClassName}
                thumbUrl={thumbUrls[card.key]}
                placeholder={placeholder}
                selected={selecting ? selected.has(card.key) : undefined}
                onClick={() =>
                  selecting
                    ? toggle(card.key)
                    : onCardClick
                      ? onCardClick(item)
                      : navigate(card.href)
                }
              />
            ))}
          </div>
        )}
      </main>
      {selecting && selection && (
        <div className="fixed bottom-0 inset-x-0 z-40 border-t border-edge bg-surface/95 backdrop-blur px-4 py-3 flex items-center justify-between gap-3">
          <span className="text-sm text-fg" data-testid="cluster-selected-count">
            {selected.size} selected
          </span>
          <div className="flex gap-2">
            <Button variant="ghost" size="md" onClick={stopSelecting}>
              Cancel
            </Button>
            <Button
              variant="primary"
              size="md"
              disabled={selected.size < 2}
              onClick={() =>
                selection.onMerge(entries.filter(({ card }) => selected.has(card.key)).map(({ item }) => item))
              }
              data-testid="cluster-merge"
            >
              Merge
            </Button>
          </div>
        </div>
      )}
      {overlay}
    </div>
  );
}

/** Selection ring + tick drawn over a card in selection mode. */
function SelectMark({ selected }: { selected: boolean }) {
  return (
    <span
      aria-hidden
      className={`absolute top-2 right-2 z-10 w-6 h-6 rounded-full border-2 flex items-center justify-center ${
        selected ? "bg-accent-500 border-accent-500 text-white" : "bg-black/30 border-white/80"
      }`}
    >
      {selected && (
        <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={3}>
          <path strokeLinecap="round" strokeLinejoin="round" d="M5 13l4 4L19 7" />
        </svg>
      )}
    </span>
  );
}

function ClusterTile({
  card,
  variant,
  titleClassName,
  thumbUrl,
  placeholder,
  onClick,
  selected,
}: {
  card: ClusterCard;
  variant: "card" | "avatar";
  titleClassName?: string;
  thumbUrl?: string;
  placeholder: ReactNode;
  onClick: () => void;
  /** Defined only in selection mode. */
  selected?: boolean;
}) {
  if (variant === "avatar") {
    return (
      <div
        onClick={onClick}
        role={selected !== undefined ? "checkbox" : undefined}
        aria-checked={selected}
        className={`relative card card-interactive p-3 cursor-pointer ${selected ? "ring-2 ring-accent-500" : ""}`}
      >
        {selected !== undefined && <SelectMark selected={selected} />}
        <div className="relative aspect-square bg-surface-raised rounded-full mb-2 mx-auto w-24 h-24 flex items-center justify-center overflow-hidden">
          {thumbUrl ? (
            // No `rounded-full` on the image: the parent already clips, and
            // rounding a face-cropped image rounds it at its blown-up size,
            // which can cut a corner-anchored crop back off the tile.
            <FaceFramedImg src={thumbUrl} alt={card.alt} box={card.faceBox ?? null} />
          ) : (
            placeholder
          )}
        </div>
        <p className={`font-medium text-center text-sm truncate ${titleClassName ?? ""}`}>{card.title}</p>
        {card.meta}
      </div>
    );
  }
  return (
    <div onClick={onClick} className="card card-interactive cursor-pointer overflow-hidden">
      <div className="relative aspect-video bg-surface-raised flex items-center justify-center overflow-hidden">
        {thumbUrl ? (
          <img src={thumbUrl} alt={card.alt} className="w-full h-full object-cover" />
        ) : (
          placeholder
        )}
      </div>
      <div className="p-3">
        <p className={`font-medium text-sm truncate ${titleClassName ?? ""}`}>{card.title}</p>
        {card.meta}
      </div>
    </div>
  );
}
