import {
  useEffect,
  useRef,
  useState,
  type PointerEvent,
  type ReactNode,
} from "react";
import { Sheet } from "./Sheet";

type Row = { id: string; title: string; included: boolean };
type Drag = {
  pointer: number;
  startY: number;
  y: number;
  scroll: number;
  from: number;
  to: number;
  frame: number;
  rows: HTMLElement[];
  centers: number[];
};

// Keep the original DOM order while dragging so the WebView retains pointer
// capture. Shift the other rows visually, then commit once on release.
export function TaskOrder<T extends Row>({
  items,
  update,
  l,
  disabled,
  children,
}: {
  items: T[];
  update: (next: T[]) => void;
  l: (zh: string, en: string) => string;
  disabled: boolean;
  children: (item: T, i: number) => ReactNode;
}) {
  const container = useRef<HTMLDivElement>(null);
  const drag = useRef<Drag | null>(null);
  const suppress = useRef(false);
  const [position, choose] = useState<number | null>(null);
  const [slot, preview] = useState<{ from: number; to: number } | null>(null);
  const [announcement, announce] = useState("");
  useEffect(
    () => () => {
      if (drag.current) cancelAnimationFrame(drag.current.frame);
    },
    [],
  );

  function move(from: number, to: number, focus = false) {
    if (from === to || to < 0 || to >= items.length || disabled) return;
    const next = [...items];
    next.splice(to, 0, ...next.splice(from, 1));
    update(next);
    announce(
      items[from].title +
        l("，第 " + (to + 1) + " 项", ", position " + (to + 1)),
    );
    if (focus)
      requestAnimationFrame(() => {
        const handle =
          container.current?.children[to]?.querySelector<HTMLElement>(
            ".planGrip",
          );
        handle?.focus({ preventScroll: true });
        handle?.scrollIntoView({ block: "nearest" });
      });
  }

  function begin(e: PointerEvent<HTMLButtonElement>, from: number) {
    if (e.button !== 0 || !e.isPrimary || drag.current) return;
    const box = container.current!;
    const rows = Array.from(box.children) as HTMLElement[];
    e.currentTarget.setPointerCapture(e.pointerId);
    suppress.current = false;
    drag.current = {
      pointer: e.pointerId,
      startY: e.clientY,
      y: e.clientY,
      from,
      to: from,
      scroll: box.scrollTop,
      frame: 0,
      rows,
      centers: rows.map((row) => row.offsetTop + row.offsetHeight / 2),
    };
  }
  function paint() {
    const d = drag.current,
      box = container.current;
    if (!d || !box) return;
    d.frame = 0;
    const rect = box.getBoundingClientRect();
    const edge = Math.min(42, rect.height / 4);
    const offset =
      Math.max(0, d.y - rect.bottom + edge) -
      Math.max(0, rect.top + edge - d.y);
    const before = box.scrollTop;
    if (offset) box.scrollTop += Math.max(-10, Math.min(10, offset * 0.24));
    if (box.scrollTop !== before) d.frame = requestAnimationFrame(paint);
    const selected = d.rows[d.from];
    const center =
      d.centers[d.from] + d.y - d.startY + box.scrollTop - d.scroll;
    const height = selected.offsetHeight;
    const previous = d.to;
    d.to = d.from;
    // Change slots once the leading edge crosses the next row's midpoint.
    for (let i = 0; i < d.centers.length; i++) {
      if (i < d.from && center - height / 2 < d.centers[i]) d.to--;
      if (i > d.from && center + height / 2 > d.centers[i]) d.to++;
    }
    if (d.to !== previous) preview({ from: d.from, to: d.to });
    const shift = Math.max(
      -selected.offsetTop,
      Math.min(
        center - d.centers[d.from],
        d.rows.at(-1)!.offsetTop +
          d.rows.at(-1)!.offsetHeight -
          selected.offsetTop -
          height,
      ),
    );
    d.rows.forEach((row, i) => {
      const dy =
        i === d.from
          ? shift
          : i > d.from && i <= d.to
            ? -height
            : i < d.from && i >= d.to
              ? height
              : 0;
      row.style.transform = dy ? "translateY(" + dy + "px)" : "";
    });
  }
  function track(e: PointerEvent<HTMLButtonElement>) {
    const d = drag.current;
    if (!d || d.pointer !== e.pointerId) return;
    d.y = e.clientY;
    if (!suppress.current) {
      if (Math.abs(d.y - d.startY) < 5) return;
      suppress.current = true;
      container.current!.classList.add("isSorting");
      d.rows[d.from].classList.add("lifted");
    }
    if (!d.frame) d.frame = requestAnimationFrame(paint);
  }
  function finish(e: PointerEvent<HTMLButtonElement>, commit: boolean) {
    const d = drag.current;
    if (!d || d.pointer !== e.pointerId) return;
    cancelAnimationFrame(d.frame);
    if (suppress.current && commit) {
      d.y = e.clientY;
      paint();
      cancelAnimationFrame(d.frame);
    }
    drag.current = null;
    preview(null);
    container.current!.classList.remove("isSorting");
    d.rows[d.from].classList.remove("lifted");
    d.rows.forEach((row) => {
      row.style.transform = "";
    });
    if (commit && suppress.current) move(d.from, d.to);
  }

  function displayedIndex(i: number) {
    if (!slot) return i;
    if (i === slot.from) return slot.to;
    if (i > slot.from && i <= slot.to) return i - 1;
    if (i < slot.from && i >= slot.to) return i + 1;
    return i;
  }

  return (
    <>
      <div className="planRows" ref={container}>
        {items.map((item, i) => (
          <div key={item.id} className="planRow" data-included={item.included}>
            {children(item, displayedIndex(i))}
            {items.length > 1 && (
              <button
                type="button"
                className="planGrip"
                disabled={disabled}
                aria-label={l("移动 ", "Move ") + item.title}
                aria-description={l(
                  "拖动排序，或轻点选择位置。",
                  "Drag to reorder or tap to choose a position.",
                )}
                aria-haspopup="dialog"
                onPointerDown={(e) => begin(e, i)}
                onPointerMove={track}
                onPointerUp={(e) => finish(e, true)}
                onLostPointerCapture={(e) => finish(e, false)}
                onPointerCancel={(e) => finish(e, false)}
                onContextMenu={(e) => e.preventDefault()}
                onClick={(e) => {
                  if (!e.detail || !suppress.current) choose(i);
                }}
                onKeyDown={(e) => {
                  if (e.key === "ArrowUp" || e.key === "ArrowDown") {
                    e.preventDefault();
                    move(i, i + (e.key === "ArrowUp" ? -1 : 1), true);
                  }
                }}
              >
                <svg
                  aria-hidden="true"
                  width="18"
                  height="22"
                  viewBox="0 0 18 22"
                  fill="currentColor"
                >
                  {[4, 11, 18].map((y) => (
                    <g key={y}>
                      <circle cx="5.5" cy={y} r="1.7" />
                      <circle cx="12.5" cy={y} r="1.7" />
                    </g>
                  ))}
                </svg>
              </button>
            )}
          </div>
        ))}
      </div>
      <span className="orderAnnouncement" role="status">
        {announcement}
      </span>
      {position !== null && (
        <Sheet
          title={l("移到第几项？", "Move to position")}
          hint={items[position].title}
          back={l("关闭", "Close")}
          close={() => choose(null)}
        >
          <div
            className="planPositions"
            style={{
              gridTemplateColumns:
                "repeat(" +
                Math.min(items.length, items.length > 8 ? 5 : 4) +
                ", minmax(0,1fr))",
            }}
          >
            {items.map((t, i) => (
              <button
                type="button"
                key={t.id}
                aria-pressed={i === position}
                aria-label={l("第 " + (i + 1) + " 项", "Position " + (i + 1))}
                onClick={() => {
                  choose(null);
                  move(position, i, true);
                }}
              >
                {i + 1}
              </button>
            ))}
          </div>
        </Sheet>
      )}
    </>
  );
}
