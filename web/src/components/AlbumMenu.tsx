/**
 * AlbumMenu — the ⋮ overflow menu of an opened album (Q4). Every album screen
 * (user, smart, People / Pets / Memories / Trips, Secure) renders this with the
 * entries `albumMenuItems` decides, so the menus cannot drift apart.
 *
 * Closes on outside click and Escape, like the AppHeader / viewer menus.
 */
import { useEffect, useRef, useState, type ReactNode } from "react";
import AppIcon from "./AppIcon";
import { CastIcon } from "./CastDialog";
import type { AlbumMenuItem } from "../gallery/albumMenu";

const ITEM_CLASS =
  "w-full text-left px-4 py-2 text-sm text-fg-muted hover:bg-surface-sunken dark:hover:bg-white/10 flex items-center gap-2 transition-colors";
const DANGER_CLASS =
  "w-full text-left px-4 py-2 text-sm text-red-600 dark:text-red-400 hover:bg-red-50 dark:hover:bg-red-900/30 flex items-center gap-2 transition-colors";

function Svg({ d }: { d: string }) {
  return (
    <svg className="w-4 h-4 shrink-0" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d={d} />
    </svg>
  );
}

const ENTRIES: Record<AlbumMenuItem, { label: string; icon: ReactNode; danger?: boolean }> = {
  slideshow: {
    label: "Slideshow",
    icon: <Svg d="M5.25 5.653c0-.856.917-1.398 1.667-.986l11.54 6.347a1.125 1.125 0 010 1.972l-11.54 6.347a1.125 1.125 0 01-1.667-.986V5.653z" />,
  },
  rename: {
    label: "Rename",
    icon: <Svg d="M11 5H6a2 2 0 00-2 2v11a2 2 0 002 2h11a2 2 0 002-2v-5m-1.414-9.414a2 2 0 112.828 2.828L11.828 15H9v-2.828l8.586-8.586z" />,
  },
  setCover: {
    label: "Set cover",
    icon: <Svg d="M2.25 15.75l5.159-5.159a2.25 2.25 0 013.182 0l5.159 5.159m-1.5-1.5l1.409-1.409a2.25 2.25 0 013.182 0l2.909 2.909M3.75 21h16.5A1.5 1.5 0 0021.75 19.5V4.5A1.5 1.5 0 0020.25 3H3.75A1.5 1.5 0 002.25 4.5v15A1.5 1.5 0 003.75 21z" />,
  },
  cast: { label: "Cast", icon: <CastIcon className="w-4 h-4 shrink-0" /> },
  leave: {
    label: "Leave album",
    icon: <Svg d="M15.75 9V5.25A2.25 2.25 0 0013.5 3h-6a2.25 2.25 0 00-2.25 2.25v13.5A2.25 2.25 0 007.5 21h6a2.25 2.25 0 002.25-2.25V15m3 0l3-3m0 0l-3-3m3 3H9" />,
    danger: true,
  },
  delete: { label: "Delete", icon: <AppIcon name="trashcan" />, danger: true },
};

interface Props {
  items: AlbumMenuItem[];
  /** One handler per offered entry. */
  on: Partial<Record<AlbumMenuItem, () => void>>;
}

export default function AlbumMenu({ items, on }: Props) {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!open) return;
    function onClick(e: MouseEvent) {
      if (ref.current && !ref.current.contains(e.target as Node)) setOpen(false);
    }
    function onKey(e: KeyboardEvent) {
      if (e.key === "Escape") setOpen(false);
    }
    document.addEventListener("mousedown", onClick);
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("mousedown", onClick);
      document.removeEventListener("keydown", onKey);
    };
  }, [open]);

  const offered = items.filter((i) => on[i]);
  if (offered.length === 0) return null;

  return (
    <div className="relative" ref={ref}>
      <button
        onClick={() => setOpen((v) => !v)}
        title="More options"
        aria-label="More options"
        aria-haspopup="menu"
        aria-expanded={open}
        className={`inline-flex items-center justify-center w-9 h-9 rounded-md transition-all duration-200 shadow-sm border border-edge ${
          open
            ? "bg-surface-sunken dark:bg-white/20 text-fg"
            : "text-fg-muted bg-white dark:bg-white/10 hover:bg-surface-sunken dark:hover:bg-white/20"
        }`}
      >
        <svg className="w-5 h-5" fill="currentColor" viewBox="0 0 24 24">
          <path d="M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z" />
        </svg>
      </button>
      {open && (
        <div
          className="absolute right-0 top-full mt-2 w-44 bg-surface rounded-lg shadow-2xl border border-edge py-1"
          style={{ zIndex: 9999 }}
          role="menu"
        >
          {offered.map((item) => {
            const e = ENTRIES[item];
            return (
              <button
                key={item}
                onClick={() => { setOpen(false); on[item]?.(); }}
                className={e.danger ? DANGER_CLASS : ITEM_CLASS}
                role="menuitem"
              >
                {e.icon}
                {e.label}
              </button>
            );
          })}
        </div>
      )}
    </div>
  );
}
