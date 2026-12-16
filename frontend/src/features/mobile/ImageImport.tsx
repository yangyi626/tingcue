import { useEffect, useRef, useState } from "react";
import { native } from "./bridge";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import { ImageNoteFields, type ImageNote as Note } from "./ImageNote";

type Preview = { ticket: string; preview: string };

type Props = {
  cloudOcr: boolean;
  idle: boolean;
  hasKey: boolean;
  project: string;
  l: (zh: string, en: string) => string;
  fail: (code: string) => void;
  saved: (scope: string) => void;
};

function discard(ticket: string) {
  void native("image.discard", { ticket }).catch(() => {});
}

export function ImageImport({
  cloudOcr,
  idle,
  hasKey,
  project,
  l,
  fail,
  saved,
}: Props) {
  const [textOnly, setTextOnly] = useState(false);
  const [preview, setPreview] = useState<Preview>();
  const [draft, setDraft] = useState<Note>();
  const [scope, setScope] = useState("");
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [confirm, ask] = useState(false);
  const [zoom, expand] = useState(false);
  const [result, notify] = useState("");
  const ticket = useRef("");
  const alive = useRef(true);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
      if (ticket.current) discard(ticket.current);
    };
  }, []);
  async function pick() {
    if (!hasKey) {
      fail("noKey");
      return;
    }
    if (!idle || busy) return;
    setBusy("pick");
    notify("");
    setError("");
    try {
      const next = await native<Preview | null>("image.pick");
      if (!next) return;
      if (!alive.current) {
        discard(next.ticket);
        return;
      }
      ticket.current = next.ticket;
      setScope(project);
      setPreview(next);
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setBusy("");
    }
  }
  function reset() {
    if (ticket.current) discard(ticket.current);
    ticket.current = "";
    setPreview(undefined);
    setDraft(undefined);
    setTextOnly(false);
    setError("");
    setBusy("");
    ask(false);
    expand(false);
  }
  function close() {
    if (busy === "save") return;
    if (draft || busy === "analyze" || busy === "ocr") ask(true);
    else reset();
  }
  async function submit(ocr = false) {
    if (!idle || !preview || busy) return;
    setBusy(draft ? "save" : ocr ? "ocr" : "analyze");
    setError("");
    const id = preview.ticket;
    try {
      if (!draft) {
        const note = ocr
          ? await native<Note>("image.ocr", { ticket: id, confirmed: true })
          : await native<Note>("image.analyze", {
              ticket: id,
              confirmed: true,
            });
        if (ticket.current === id) {
          setTextOnly(ocr);
          setDraft(note);
          ask(false);
        }
      } else {
        await native("image.save", {
          ticket: id,
          title: draft.title.trim(),
          text: draft.text.trim(),
          project: scope.trim(),
        });
        ticket.current = "";
        saved(scope.trim());
        notify(
          l(
            "图片笔记已保存，可搜索或带入会话。",
            "Image note saved. Search for it or pin it to a meeting.",
          ),
        );
        reset();
      }
    } catch (e) {
      if (ticket.current !== id) return;
      const code = (e as Error).message;
      const errors: Record<string, string> = {
        noText: l(
          "没有识别到有效内容，请换一张清晰图片。",
          "No useful content found. Try a clearer picture.",
        ),
        ocrIncomplete: l(
          "识别结果不完整，未保存。请裁剪重点区域后重试。",
          "Incomplete OCR result. Nothing saved. Crop the image and retry.",
        ),
        imageNoise: l(
          "结果仍在描述画面，未保存。请裁剪到关键信息后重试。",
          "Only a visual description was found. Crop to the relevant content and retry.",
        ),
        imageIncomplete: l(
          "解析结果不完整。请裁剪重点区域后重新选图。",
          "Incomplete result. Crop the relevant area and select again.",
        ),
        balance: l(
          "DeepSeek 余额不足，未保存。",
          "Insufficient DeepSeek balance. Nothing saved.",
        ),
        keyDenied: l(
          "请在「我的」检查 DeepSeek 密钥。",
          "Check the DeepSeek key under Me.",
        ),
        noKey: l(
          "请先在「我的」配置模型密钥。",
          "Configure a model key under Me.",
        ),
        STALE: l(
          "预览已失效，请重新选择图片。",
          "Preview expired. Select the image again.",
        ),
      };
      setError(
        errors[code] ||
          (ocr
            ? l(
                "DeepSeek 识别失败，可能已计费。请检查网络和图片。",
                "DeepSeek OCR failed. Charges may apply. Check the connection and image.",
              )
            : draft
              ? l(
                  "保存失败，请检查剩余空间后重试。",
                  "Save failed. Check available space.",
                )
              : l(
                  "解析失败，可能已计费。确认网络后再试。",
                  "Analysis failed. Charges may apply. Check your connection before retrying.",
                )),
      );
    } finally {
      if (ticket.current === id) setBusy("");
    }
  }
  return (
    <>
      <button
        type="button"
        disabled={!idle || !!busy}
        onClick={() => void pick()}
      >
        <Icon name="picture" size={18} />
        {l("导入图片", "Image")}
      </button>
      {result && (
        <small className="imageSaved" role="status">
          {result}
        </small>
      )}
      {preview && (
        <Sheet
          variant="imageSheet"
          title={
            draft
              ? textOnly
                ? l("核对识别文字", "Check recognized text")
                : l("核对图片笔记", "Review image note")
              : l("从图片提取知识", "Import from image")
          }
          back={l("返回", "Back")}
          close={close}
        >
          <button
            className="imagePreview"
            aria-label={l("放大图片", "Enlarge image")}
            onClick={() => expand(true)}
          >
            <img
              src={preview.preview}
              alt={l("所选图片", "Selected picture")}
            />
          </button>
          {draft ? (
            <>
              <small>
                {textOnly
                  ? l(
                      "请核对人名、数字和日期。保存后可在图片笔记里选择「重新提炼」。",
                      "Check names, figures and dates. After saving, open the image note and choose Refine.",
                    )
                  : l(
                      "核对观点、数字和日期。只有确认后的标题和知识内容会用于检索与会中提示。",
                      "Check figures, dates and charts. Only the text below will be saved for use in suggestions.",
                    )}
              </small>
              <ImageNoteFields
                note={draft}
                edit={setDraft}
                busy={!!busy}
                l={l}
              />
              <label className="fieldBlock">
                <span className="fieldLabel">
                  {l("所属项目（留空通用）", "Project (blank for all)")}
                </span>
                <input
                  maxLength={120}
                  disabled={!!busy}
                  value={scope}
                  onChange={(e) => setScope(e.target.value)}
                />
              </label>
            </>
          ) : (
            <>
              <small>
                {l(
                  "选择操作后，图片将发送至 DeepSeek 并按量计费。请先遮挡敏感信息。",
                  "Either action sends the image to DeepSeek. Usage fees apply. Hide sensitive information first.",
                )}
              </small>
              {cloudOcr && (
                <div className="ocrOption">
                  <div>
                    <strong>{l("只提取文字", "Text only")}</strong>
                    <small>
                      {l(
                        "DeepSeek OCR · 按页计费",
                        "DeepSeek OCR · Billed per page",
                      )}
                    </small>
                  </div>
                  <button
                    type="button"
                    disabled={!idle || !!busy}
                    onClick={() => void submit(true)}
                  >
                    {busy === "ocr"
                      ? l("识别中…", "Reading…")
                      : l("发送识别", "Send for OCR")}
                  </button>
                </div>
              )}
            </>
          )}
          {error && <p role="alert">{error}</p>}
          {(draft || hasKey) && (
            <button
              className="stagePrimary"
              onClick={() => void submit()}
              disabled={
                !idle ||
                !!busy ||
                (!!draft && (!draft.title.trim() || !draft.text.trim()))
              }
            >
              {busy === "analyze"
                ? l("正在提炼…", "Analyzing…")
                : busy === "save"
                  ? l("正在保存…", "Saving…")
                  : draft
                    ? l("保存到知识库", "Save to library")
                    : l("发送并提炼知识", "Send for insights")}
            </button>
          )}
          {zoom && (
            <Sheet
              variant="imageSheet"
              title={l("图片预览", "Preview")}
              back={l("返回", "Back")}
              close={() => expand(false)}
            >
              <div className="imageZoom">
                <img
                  src={preview.preview}
                  alt={l("所选图片", "Selected picture")}
                />
              </div>
            </Sheet>
          )}
          {confirm && (
            <Sheet
              title={
                draft
                  ? l("放弃这份笔记？", "Discard this note?")
                  : l("停止解析？", "Stop analysis?")
              }
              hint={
                draft
                  ? l("内容尚未保存。", "The note has not been saved.")
                  : l(
                      "已发送的图片无法撤回，可能产生费用。",
                      "Sent images cannot be recalled. Charges may apply.",
                    )
              }
              back={l("返回", "Back")}
              close={() => ask(false)}
            >
              <button className="stagePrimary" onClick={() => ask(false)}>
                {l("继续", "Continue")}
              </button>
              <button className="stageSecondary" onClick={reset}>
                {l("放弃并关闭", "Discard and close")}
              </button>
            </Sheet>
          )}
        </Sheet>
      )}
    </>
  );
}
