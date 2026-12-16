// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState } from "react";
import { native } from "./bridge";
import { clockTime } from "./RecordingWave";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";

type Page = {
  lines: { n: number; text: string; start?: number | null }[];
  more: boolean;
};
type Cursor = { after: number; offset: number };
type Labels = (zh: string, en: string) => string;

export function SavedTurns({ meeting, l }: { meeting: string; l: Labels }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <button
        className="savedTurnsLink"
        type="button"
        aria-haspopup="dialog"
        onClick={() => setOpen(true)}
      >
        <Icon name="clock" size={17} />
        {l("从头查看已保存的发言", "Read saved speech from the start")}
        <Icon name="right" size={16} />
      </button>
      {open && (
        <Sheet
          variant="savedSpeech"
          title={l("已保存的发言", "Saved speech")}
          hint={l(
            "按发言先后排列，仅含已保存的现场转写。",
            "Saved room transcripts in chronological order.",
          )}
          back={l("关闭", "Close")}
          close={() => setOpen(false)}
        >
          <TurnPages meeting={meeting} l={l} />
        </Sheet>
      )}
    </>
  );
}

function TurnPages({ meeting, l }: { meeting: string; l: Labels }) {
  const [cursors, setCursors] = useState<Cursor[]>([{ after: 0, offset: 0 }]);
  const [page, setPage] = useState<Page | null>();
  const { after, offset } = cursors[cursors.length - 1];
  useEffect(() => {
    let active = true;
    void native<Page>("turn.saved", { meeting, after }).then(
      (data) => active && setPage(data),
      () => active && setPage(null),
    );
    return () => {
      active = false;
    };
  }, [meeting, cursors, after]);

  function move(next: Cursor[]) {
    setPage(undefined);
    setCursors(next);
  }

  return (
    <>
      <div className="savedTurnsList" key={after}>
        {page === undefined ? (
          <p role="status">{l("正在读取…", "Loading…")}</p>
        ) : page === null ? (
          <button type="button" onClick={() => move([...cursors])}>
            {l("读取失败，点击重试", "Could not load. Try again.")}
          </button>
        ) : page.lines.length ? (
          page.lines.map((line, i) => (
            <p key={line.n}>
              <span>
                {line.start == null
                  ? "#" + (offset + i + 1)
                  : clockTime(line.start / 16)}
              </span>
              {line.text}
            </p>
          ))
        ) : (
          <p>{l("暂无已保存的发言。", "No saved speech yet.")}</p>
        )}
      </div>
      <div className="savedTurnsNav">
        <button
          type="button"
          disabled={cursors.length === 1}
          onClick={() => move(cursors.slice(0, -1))}
        >
          <Icon name="left" size={16} />
          {l("上一页", "Previous")}
        </button>
        <span role="status">
          {l("第 " + cursors.length + " 页", "Page " + cursors.length)}
        </span>
        <button
          type="button"
          disabled={!page?.more}
          onClick={() => {
            if (!page?.more) return;
            const last = page.lines[page.lines.length - 1];
            if (last)
              move([
                ...cursors,
                { after: last.n, offset: offset + page.lines.length },
              ]);
          }}
        >
          {l("下一页", "Next")}
          <Icon name="right" size={16} />
        </button>
      </div>
    </>
  );
}
