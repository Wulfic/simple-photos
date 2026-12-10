/**
 * "Add N to" — pick a SECURE album to add items to (#43; an add since Z1). The
 * one picker behind the Secure Gallery page's selection bar and the viewer's ⋮
 * "Add to album" (V2). Only secure albums are ever offered: a secured photo
 * filed into a regular album would be back in the regular library.
 */
export interface SecureAddTarget {
  id: string;
  name: string;
}

interface Props {
  count: number;
  /** Name of the album the items stay in — the add never removes them from it. */
  sourceName: string;
  /** Secure albums only; null while they load. */
  targets: SecureAddTarget[] | null;
  busy: boolean;
  onPick: (galleryId: string) => void;
  onClose: () => void;
}

export default function SecureAddToAlbumDialog({ count, sourceName, targets, busy, onPick, onClose }: Props) {
  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 p-4"
      onClick={() => { if (!busy) onClose(); }}
    >
      <div className="card p-5 w-full max-w-sm" onClick={(e) => e.stopPropagation()}>
        <h3 className="text-base font-semibold text-fg mb-3 flex items-center gap-2">
          <span>🔒</span>
          Add {count} item{count !== 1 ? "s" : ""} to
        </h3>
        {/* Z1: this ADDS. Said plainly, because the same control used to
            move, and a user who learned the old behaviour will otherwise
            assume this empties the current album. */}
        <p className="text-xs text-fg-muted mb-3">
          {count !== 1 ? "They stay" : "It stays"} in “{sourceName}” as well.
        </p>
        {targets === null ? (
          <p className="text-sm text-fg-muted">Loading albums…</p>
        ) : targets.length === 0 ? (
          <p className="text-sm text-fg-muted">
            No albums to add to yet — create one from the Secure list.
          </p>
        ) : (
          <div className="space-y-1 max-h-72 overflow-y-auto">
            {targets.map((t) => (
              <button
                key={t.id}
                onClick={() => onPick(t.id)}
                disabled={busy}
                className="w-full text-left px-3 py-2 rounded-md hover:bg-surface-raised flex items-center gap-2 disabled:opacity-50"
              >
                <span className="shrink-0">🔒</span>
                <span className="truncate">{t.name}</span>
              </button>
            ))}
          </div>
        )}
        <div className="flex justify-end mt-4">
          <button onClick={onClose} disabled={busy} className="btn btn-secondary btn-md">
            {busy ? "Adding…" : "Cancel"}
          </button>
        </div>
      </div>
    </div>
  );
}
