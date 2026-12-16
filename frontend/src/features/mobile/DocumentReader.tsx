// SPDX-License-Identifier: AGPL-3.0-only
import { useLayoutEffect, useMemo, useRef, useState } from "react";
import { sourceType } from "./KnowledgeHub";
import { FileInsights } from "./FileInsights";
import { useMarkdown } from "./MarkdownReader";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import { SourceHistory, type VersionInfo } from "./SourceHistory";
import "./document-reader.css";

type View = "read" | "insights" | "raw";
type Props = {
  file: VersionInfo & {
    id: string;
    title: string;
    text: string;
    offset: number;
    length: number;
  };
  canExtract: boolean;
  replay?: (ms: number) => void;
  idle: boolean;
  hasKey: boolean;
  l: (zh: string, en: string) => string;
  close: () => void;
  refresh: () => Promise<void>;
  fail: (message: string) => void;
};

export default function DocumentReader({
  file,
  canExtract,
  replay,
  idle,
  hasKey,
  l,
  close,
  refresh,
  fail,
}: Props) {
  const md =
    file.kind === "markdown" ||
    (!file.id.startsWith("web-") && /\.(md|markdown)$/i.test(file.title));
  const pdf = /\.pdf$/i.test(file.title);
  const title =
    file.title.replace(/\.(md|markdown|pdf|txt)$/i, "") || file.title;
  const preview = useMarkdown(file.text, md);
  const [view, setView] = useState<View>(
    file.length && preview ? "raw" : "read",
  );
  const [from, setFrom] = useState<number | null>(null);
  const [panel, setPanel] = useState<"details" | "outline" | null>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const position = useRef<Record<View, number>>({
    read: 0,
    insights: 0,
    raw: 0,
  });
  const restoreFocus = useRef<number | null>(null);
  const items = file.insights ?? [];
  const source = from == null ? undefined : items[from];
  const offset = source?.offset ?? file.offset;
  const length = source?.quote.length ?? file.length;
  const recordingStamp = file.id.startsWith("rec-")
    ? (at: number) =>
        file.text
          .slice(Math.max(0, at - 17), at)
          .match(/\[(\d+:\d{2})\]\s*$/)?.[1]
    : undefined;
  const stamp = recordingStamp?.(offset);
  const showRaw = view === "raw" || !preview;
  const hasList =
    !!items.length &&
    canExtract &&
    !!file.insightBatches &&
    file.updated != null;
  const inList = hasList && view === "insights";
  const selected: View = inList
    ? "insights"
    : showRaw && preview
      ? "raw"
      : "read";

  function switchTo(next: View, index: number | null = null) {
    if (!source) position.current[selected] = scroll.current?.scrollTop ?? 0;
    if (next === "insights") restoreFocus.current = from;
    setFrom(index);
    setView(next);
  }
  function back() {
    if (source) switchTo("insights");
    else close();
  }
  useLayoutEffect(() => {
    const box = scroll.current;
    if (!box) return;
    const mark = box.querySelector("mark");
    if (mark && (source || !position.current[selected])) {
      mark.scrollIntoView({ block: "center" });
    } else box.scrollTop = position.current[selected];
    const index = restoreFocus.current;
    if (index !== null && selected === "insights") {
      const links = box.querySelectorAll<HTMLButtonElement>(
        ".fileInsights li button",
      );
      links[index]?.focus({ preventScroll: true });
      restoreFocus.current = null;
    }
  }, [selected, source, offset, length]);

  const insights =
    canExtract && file.insightBatches && file.updated != null ? (
      <FileInsights
        key={file.updated}
        id={file.id}
        updated={file.updated}
        pdf={pdf}
        recordingStamp={recordingStamp}
        items={items}
        batches={file.insightBatches}
        idle={idle}
        hasKey={hasKey}
        l={l}
        refresh={async (hasItems) => {
          if (!inList)
            position.current[selected] = scroll.current?.scrollTop ?? 0;
          await refresh();
          position.current.insights = 0;
          setFrom(null);
          setView(hasItems ? "insights" : "read");
        }}
        jump={(index) => switchTo(preview ? "raw" : "read", index)}
      />
    ) : null;
  const toolbar = (
    <div className="docToolbar">
      <button
        type="button"
        className="sheetClose docBack"
        aria-label={l("返回", "Back")}
        onClick={back}
      >
        <Icon name="left" size={24} />
      </button>
      <div
        className="docTabs"
        role="group"
        aria-label={l("阅读方式", "Reading mode")}
      >
        <button
          className="docTab"
          aria-pressed={selected === "read"}
          onClick={() => switchTo("read")}
        >
          {l("阅读", "Preview")}
        </button>
        {hasList ? (
          <button
            className="docTab"
            aria-pressed={inList}
            onClick={() => switchTo("insights")}
          >
            <Icon name="reply" size={16} />
            {l("知识要点", "Insights")}
            <span className="docCount" aria-hidden="true">
              {items.length}
            </span>
          </button>
        ) : (
          insights
        )}
        {preview && (
          <button
            className="docTab"
            aria-pressed={selected === "raw"}
            onClick={() => switchTo("raw")}
          >
            {l("原文", "Source")}
          </button>
        )}
      </div>
      <button
        className="docMenu"
        type="button"
        aria-label={l("文档详情", "Document details")}
        onClick={() => setPanel("details")}
      >
        <Icon name="more" size={22} />
      </button>
    </div>
  );
  const type = sourceType(file, l);
  const minutes = useMemo(() => {
    const latin = file.text.replace(
      /[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af]+/g,
      "",
    );
    return Math.max(
      1,
      Math.ceil((file.text.length - latin.length) / 450 + latin.length / 1100),
    );
  }, [file.text]);
  const contents = selected === "read" &&
    preview &&
    preview.outline.length > 1 && (
      <button className="docContents" onClick={() => setPanel("outline")}>
        <Icon name="contents" size={17} />
        {l("目录", "Contents")}
      </button>
    );
  return (
    <Sheet
      title={file.title}
      variant="reader documentReader"
      toolbar={toolbar}
      back={l("返回", "Back")}
      close={back}
    >
      {source && from !== null && (
        <div className="docOrigin">
          <button onClick={() => switchTo("insights")}>
            <Icon name="left" size={16} />
            {l("返回要点 ", "Back to insight ")}
            {from + 1}
          </button>
          {stamp && replay ? (
            <button
              onClick={() => {
                const [m, s] = stamp.split(":").map(Number);
                replay((m * 60 + s) * 1000);
              }}
            >
              <Icon name="audio" size={16} />
              {l("回听 ", "Play ")}
              {stamp}
            </button>
          ) : (
            <span>
              {pdf
                ? l("第 " + source.page + " 页", "Page " + source.page)
                : l("原文定位", "Source excerpt")}
            </span>
          )}
        </div>
      )}
      <div
        className="recordingReader docScroll"
        ref={scroll}
        tabIndex={0}
        role="region"
        aria-label={title}
      >
        <div className="docColumn">
          {!source && !inList && (
            <div className="docMetaRow">
              <span>
                <Icon name="doc" size={15} />
                {type}
              </span>
              <span>
                {l("约 " + minutes + " 分钟读完", minutes + " min read")}
              </span>
              {contents}
            </div>
          )}
          {inList ? (
            <>
              <h1 className="insightTitle">
                {preview?.hasTitle && preview.outline[0]?.depth === 1
                  ? preview.outline[0].text || title
                  : title}
              </h1>
              {insights}
            </>
          ) : showRaw ? (
            <>
              {!source && !md && <h1 className="docTitleLine">{title}</h1>}
              {md && !preview && (
                <p className="mdFallback">
                  {l(
                    "文档较长或格式复杂，已显示完整原文。",
                    "Showing the full source for this large or complex file.",
                  )}
                </p>
              )}
              <p className={"readerText" + (md ? " mdRaw" : "")}>
                {file.text.slice(0, offset)}
                {length > 0 && (
                  <mark>{file.text.slice(offset, offset + length)}</mark>
                )}
                {file.text.slice(offset + length)}
              </p>
            </>
          ) : (
            <article className="mdPage">
              {!preview.hasTitle && <h1>{title}</h1>}
              {preview.content}
            </article>
          )}
        </div>
      </div>
      {panel === "details" && (
        <Sheet
          variant="docDetails"
          title={l("文档详情", "Document details")}
          close={() => setPanel(null)}
          back={l("返回", "Back")}
        >
          <div className="docFilename">
            <Icon name="doc" />
            <strong>{file.title}</strong>
          </div>
          {contents}
          <SourceHistory
            key={file.updated}
            source={file}
            l={l}
            refresh={async () => {
              await refresh();
              setPanel(null);
            }}
            fail={fail}
          />
        </Sheet>
      )}
      {panel === "outline" && preview && (
        <Sheet
          variant="docOutline"
          title={l("目录", "Contents")}
          close={() => setPanel(null)}
          back={l("返回", "Back")}
        >
          <div className="docChapters">
            {preview.outline.map((heading, i) => (
              <button
                key={i}
                style={{
                  paddingInlineStart: Math.min(heading.depth - 1, 3) * 14,
                }}
                onClick={() => {
                  const heading = scroll.current?.querySelectorAll<HTMLElement>(
                    ".mdPage > :is(h1,h2,h3,h4,h5,h6)",
                  )[i + (preview.hasTitle ? 0 : 1)];
                  setPanel(null);
                  requestAnimationFrame(() => {
                    if (heading?.isConnected) {
                      heading.tabIndex = -1;
                      heading.focus({ preventScroll: true });
                      heading.scrollIntoView({ block: "start" });
                    }
                  });
                }}
              >
                {heading.text}
                <Icon name="right" size={16} />
              </button>
            ))}
          </div>
        </Sheet>
      )}
    </Sheet>
  );
}
