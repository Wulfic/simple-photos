/**
 * Justified flex-row grid — Google-Photos-style layout where photos maintain
 * their natural aspect ratios.  Each row is a flex container whose children
 * grow proportional to their aspect ratio so the row fills the container width
 * exactly.  The last (incomplete) row keeps natural widths without stretching.
 * Packing rules (incl. the Q3 minimum row height) live in `justifiedLayout.ts`.
 *
 * The grid is **virtualized** (#51): only rows intersecting the viewport (plus
 * an overscan band) are mounted, with spacer divs standing in for the rest.
 * Rendering every tile mounted 10k+ `<div>`/`<img>` pairs on a large library,
 * which both crashed the tab and thrashed the thumbnail cache. The layout pass
 * already computes every row height up front, so windowing needs no measurement
 * of rendered content and no external virtualization dependency.
 */
import {
  useState,
  useEffect,
  useLayoutEffect,
  useRef,
  useMemo,
  useCallback,
  type ReactNode,
} from "react";
import { useThumbnailSizeStore } from "../../store/thumbnailSize";
import { clampTileAspect } from "../../utils/thumbnailCss";
import { computeRowOffsets, computeGridWindow, type GridWindow } from "./gridWindow";
import { computeRows } from "./justifiedLayout";

export interface JustifiedGridProps<T> {
  /** Items to lay out. */
  items: T[];
  /** Extract aspect ratio (width / height) from an item.  Return 1 for unknowns. */
  getAspectRatio: (item: T) => number;
  /** Render a single item.  The rendered element should be w-full h-full. */
  renderItem: (item: T, index: number) => ReactNode;
  /** Unique key per item. */
  getKey: (item: T) => string;
  /** Gap between items in pixels (default 4). */
  gap?: number;
}

/**
 * How much to render beyond the viewport, as a fraction of viewport height,
 * on each side. Half a screen in each direction keeps tiles decoded before a
 * fast scroll reaches them without inflating the mounted set.
 */
const OVERSCAN_RATIO = 0.5;

const EMPTY_WINDOW: GridWindow = { startRow: 0, endRow: 0, padTop: 0, padBottom: 0 };

function sameWindow(a: GridWindow, b: GridWindow): boolean {
  return (
    a.startRow === b.startRow &&
    a.endRow === b.endRow &&
    a.padTop === b.padTop &&
    a.padBottom === b.padBottom
  );
}

export default function JustifiedGrid<T>({
  items,
  getAspectRatio,
  renderItem,
  getKey,
  gap = 4,
}: JustifiedGridProps<T>) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [containerWidth, setContainerWidth] = useState(0);
  const targetRowHeight = useThumbnailSizeStore((s) => s.targetRowHeight)();

  // Measure container width with ResizeObserver
  useEffect(() => {
    const el = containerRef.current;
    if (!el) return;

    const measure = () => setContainerWidth(el.clientWidth);
    measure();

    const ro = new ResizeObserver(() => measure());
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  // Pre-compute aspect ratios
  const aspectRatios = useMemo(
    () => items.map((item) => {
      // Clamp extreme ratios to avoid degenerate rows. MUST match the clamp in
      // getThumbnailStyle so the crop transform targets the rendered tile.
      return clampTileAspect(getAspectRatio(item));
    }),
    [items, getAspectRatio],
  );

  // Compute row layout
  const rows = useMemo(
    () => computeRows(aspectRatios, containerWidth, targetRowHeight, gap),
    [aspectRatios, containerWidth, targetRowHeight, gap],
  );

  // Prefix-summed row offsets — the basis for both windowing and the spacers
  // that hold the scroll height steady.
  const offsets = useMemo(() => computeRowOffsets(rows, gap), [rows, gap]);

  const [renderWindow, setWindow] = useState<GridWindow>(EMPTY_WINDOW);

  // Read through a ref so `recompute` keeps a stable identity. Nearly every
  // call site passes an inline `getAspectRatio`, so `aspectRatios` — and with it
  // `rows` and `offsets` — is a fresh array on every render. Closing over
  // `offsets` directly would therefore re-attach the scroll listeners of every
  // day-group grid on the page each time any of them re-rendered.
  const offsetsRef = useRef(offsets);
  offsetsRef.current = offsets;

  const recompute = useCallback(() => {
    const el = containerRef.current;
    if (!el) return;
    // Grid-local viewport coordinates. Re-reading our own rect (rather than
    // caching a document offset) keeps this correct when banners, headers or
    // preceding day-groups above us change height.
    const gridTop = -el.getBoundingClientRect().top;
    const viewportHeight = window.innerHeight;
    const next = computeGridWindow(
      offsetsRef.current,
      gridTop,
      gridTop + viewportHeight,
      Math.round(viewportHeight * OVERSCAN_RATIO),
    );
    // Only re-render when the slice actually moved. The main gallery mounts one
    // grid per day-group, so without this every grid on the page would re-render
    // on every scroll frame.
    setWindow((prev) => (sameWindow(prev, next) ? prev : next));
  }, []);

  // Listeners attach once per mount — `recompute` is stable by construction.
  useEffect(() => {
    let frame = 0;
    const schedule = () => {
      if (frame) return;
      frame = requestAnimationFrame(() => {
        frame = 0;
        recompute();
      });
    };

    // Capture phase: scroll events do not bubble, so this is what catches a
    // scrollable ancestor as well as the document itself.
    window.addEventListener("scroll", schedule, { passive: true, capture: true });
    window.addEventListener("resize", schedule);
    return () => {
      if (frame) cancelAnimationFrame(frame);
      window.removeEventListener("scroll", schedule, { capture: true });
      window.removeEventListener("resize", schedule);
    };
  }, [recompute]);

  // Re-window whenever the layout itself changed. Keyed on the row count and
  // total height rather than the `offsets` identity, which churns every render.
  // useLayoutEffect so the first window lands before paint — otherwise the grid
  // flashes empty on mount and scroll restoration races a zero-height page.
  const totalHeight = offsets[offsets.length - 1];
  useLayoutEffect(() => {
    recompute();
  }, [recompute, rows.length, totalHeight]);

  const visibleRows = rows.slice(renderWindow.startRow, renderWindow.endRow);

  return (
    <div ref={containerRef} data-testid="justified-grid">
      {renderWindow.padTop > 0 && (
        <div aria-hidden="true" style={{ height: `${renderWindow.padTop}px` }} />
      )}
      {visibleRows.map((row) => {
        const rowItems = items.slice(row.startIdx, row.startIdx + row.count);
        const rowAspects = aspectRatios.slice(row.startIdx, row.startIdx + row.count);
        // Only rows whose height was computed to exactly fill the container
        // width use flex-grow. The rest (the last row, a lone portrait left
        // behind) use fixed widths so items keep their natural proportions and
        // aren't stretched (which cuts off photos/video previews).
        const isFullRow = row.isFull;

        return (
          <div
            key={row.startIdx}
            className="flex"
            style={{
              gap: `${gap}px`,
              marginBottom: `${gap}px`,
              height: `${row.height}px`,
            }}
          >
            {rowItems.map((item, i) => {
              const globalIdx = row.startIdx + i;
              const ar = rowAspects[i];
              // For full rows, use flex-grow proportional to aspect ratio.
              // For last incomplete row, use fixed width.
              const style: React.CSSProperties = isFullRow
                ? { flex: `${ar} 1 0%`, minWidth: 0 }
                : { width: `${ar * row.height}px`, flexShrink: 0 };

              return (
                <div
                  key={getKey(item)}
                  style={style}
                  className="overflow-hidden rounded"
                  data-testid="justified-grid-item"
                >
                  {renderItem(item, globalIdx)}
                </div>
              );
            })}
          </div>
        );
      })}
      {renderWindow.padBottom > 0 && (
        <div aria-hidden="true" style={{ height: `${renderWindow.padBottom}px` }} />
      )}
    </div>
  );
}
