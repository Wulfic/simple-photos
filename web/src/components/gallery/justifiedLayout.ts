/**
 * Justified-row packing for {@link JustifiedGrid} — pure, so the layout rules
 * are unit-testable without a DOM. The Android port (`JustifiedGrid.kt`
 * `computeRows`) follows the same rules and is tested with the same vectors.
 */
import type { LayoutRow } from "./gridWindow";

/**
 * A row of several photos is never fitted shorter than this fraction of the
 * target height (Q3) — the photo that would squeeze it starts the next row.
 * Measured on the live library: 0.7 removes every squeezed row; 0.8 doubled the
 * left-aligned rows mid-grid and added 11 % scroll height for little gain.
 */
export const MIN_ROW_FRACTION = 0.7;

/**
 * A row is never fitted taller than this × target; one that would be (a lone
 * portrait left behind) keeps natural widths instead, like the last row.
 */
export const MAX_ROW_FRACTION = 2;

export interface JustifiedRow extends LayoutRow {
  /**
   * True when the row's height was fitted so its items fill the container
   * width exactly (rendered with proportional flex). False for the last row of
   * a grid and for a row too short to fill the width without growing past
   * {@link MAX_ROW_FRACTION} × target — those keep natural widths, left-aligned.
   */
  isFull: boolean;
}

/** Row height for a run of items that must fill `containerWidth` exactly. */
function fittedRowHeight(
  aspectSum: number,
  itemCount: number,
  containerWidth: number,
  gap: number,
): number {
  const availableWidth = containerWidth - (itemCount - 1) * gap;
  return availableWidth / aspectSum;
}

/**
 * Height of a row that does not fill the width (the last row, or a lone
 * portrait left behind): items should collectively span at least 35 % of the
 * container, never below the target and capped at 2× target to keep it
 * balanced — and never so tall that natural widths overflow the container (a
 * panorama alone on the last row).
 */
function incompleteRowHeight(
  aspectSum: number,
  itemCount: number,
  containerWidth: number,
  targetRowHeight: number,
  gap: number,
): number {
  const gapTotal = (itemCount - 1) * gap;
  const minWidth = containerWidth * 0.35;
  const desiredHeight = (minWidth - gapTotal) / aspectSum;
  const balanced = Math.min(
    Math.max(desiredHeight, targetRowHeight),
    targetRowHeight * MAX_ROW_FRACTION,
  );
  return Math.min(balanced, fittedRowHeight(aspectSum, itemCount, containerWidth, gap));
}

/**
 * Compute justified rows using a greedy algorithm with look-back.
 *
 * For each row the total "natural width at targetHeight" of accumulated items
 * is tracked. Once it exceeds `containerWidth` the row is closed and its
 * actual height shrunk so everything fits exactly.
 *
 * Including the item that overshoots can collapse the row height — a panorama,
 * or simply a portrait plus two landscapes on a phone — and crush every photo
 * on the row. So the row height is compared *with* vs *without* that item:
 *  - with it the row would fall below {@link MIN_ROW_FRACTION} × target ⇒ the
 *    item starts the next row (Q3: a portrait never shrinks to a sliver);
 *  - otherwise whichever lands closer to `targetRowHeight` wins.
 * A row left behind that would have to grow past {@link MAX_ROW_FRACTION} ×
 * target to fill the width keeps natural widths instead, as does the last row.
 * Single-item rows are exempt from the minimum (a panorama alone is short).
 */
export function computeRows(
  aspectRatios: number[],
  containerWidth: number,
  targetRowHeight: number,
  gap: number,
): JustifiedRow[] {
  if (containerWidth <= 0 || aspectRatios.length === 0) return [];

  const minHeight = targetRowHeight * MIN_ROW_FRACTION;
  const maxHeight = targetRowHeight * MAX_ROW_FRACTION;
  const rows: JustifiedRow[] = [];

  /** Close `[start, start + count)` as one row that should fill the width. */
  const closeRow = (start: number, count: number, aspectSum: number) => {
    const fitted = fittedRowHeight(aspectSum, count, containerWidth, gap);
    rows.push(
      fitted <= maxHeight
        ? { startIdx: start, count, height: fitted, isFull: true }
        : {
            startIdx: start,
            count,
            height: incompleteRowHeight(aspectSum, count, containerWidth, targetRowHeight, gap),
            isFull: false,
          },
    );
  };

  let rowStart = 0;
  let rowAspectSum = 0;

  for (let i = 0; i < aspectRatios.length; i++) {
    rowAspectSum += aspectRatios[i];
    const itemCount = i - rowStart + 1;
    const totalGap = (itemCount - 1) * gap;
    const naturalWidth = rowAspectSum * targetRowHeight + totalGap;

    if (naturalWidth >= containerWidth) {
      const heightWith = fittedRowHeight(rowAspectSum, itemCount, containerWidth, gap);
      const sumWithout = rowAspectSum - aspectRatios[i];
      // Without i the row didn't overshoot, so it is never below the target.
      const heightWithout =
        itemCount > 1
          ? fittedRowHeight(sumWithout, itemCount - 1, containerWidth, gap)
          : Infinity;
      const deferItem =
        itemCount > 1 &&
        (heightWith < minHeight ||
          Math.abs(heightWithout - targetRowHeight) <= Math.abs(heightWith - targetRowHeight));

      if (deferItem) {
        closeRow(rowStart, itemCount - 1, sumWithout);
        rowStart = i;
        rowAspectSum = aspectRatios[i];
      } else {
        closeRow(rowStart, itemCount, rowAspectSum);
        rowStart = i + 1;
        rowAspectSum = 0;
      }
    }
  }

  if (rowStart < aspectRatios.length) {
    const count = aspectRatios.length - rowStart;
    const aspectSum = aspectRatios.slice(rowStart).reduce((s, a) => s + a, 0);
    rows.push({
      startIdx: rowStart,
      count,
      height: incompleteRowHeight(aspectSum, count, containerWidth, targetRowHeight, gap),
      isFull: false,
    });
  }

  return rows;
}
