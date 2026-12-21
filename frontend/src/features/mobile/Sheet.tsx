import {
  useId,
  useLayoutEffect,
  useRef,
  useState,
  type ReactNode,
  type ComponentProps,
} from "react";
import { Icon } from "./SoundArt";
import { scenarios, type Language } from "../../shared/types";
import { translator } from "../../shared/i18n";
import "./sheet.css";

type Localize = (zh: string, en: string) => string;
type Option = {
  value: string;
  label: string;
  hint?: string;
  icon?: ComponentProps<typeof Icon>["name"];
  glyph?: string;
};

export function sceneOptions(ui: Language): Option[] {
  const t = translator(ui);
  const hints =
    ui === "zh"
      ? [
          "回应观点，推动小组达成共识",
          "先说结论，再补充依据和下一步",
          "快速组织开场、要点和结尾",
        ]
      : [
          "Respond to ideas and move toward a decision",
          "Lead with the outcome, evidence and next steps",
          "Organize an opening, key points and a close",
        ];
  return scenarios.map((value, i) => ({
    value,
    label: t(value),
    hint: hints[i],
    icon: ({ discussion: "group", briefing: "chart", speech: "mic" } as const)[
      value
    ],
  }));
}
export const languages: Option[] = [
  { value: "zh", label: "中文", glyph: "中" },
  { value: "en", label: "English", glyph: "En" },
];

export function Sheet({
  title,
  hint,
  close,
  children,
  back,
  toolbar,
  variant = "",
}: {
  title: string;
  hint?: string;
  close: () => void;
  children: ReactNode;
  back: string;
  toolbar?: ReactNode;
  variant?: string;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const outside = useRef(false);
  const id = useId();
  useLayoutEffect(() => {
    const modal = ref.current!;
    const opener = document.activeElement;
    modal.showModal();
    const chosen = modal.querySelector<HTMLElement>(
      ':scope > .sheetBody > .sheetChoices [aria-checked="true"], :scope > .sheetBody > .recordingReader mark',
    );
    if (chosen) {
      const target = chosen.closest("button") ?? chosen;
      if (target instanceof HTMLButtonElement)
        target.focus({ preventScroll: true });
      target.scrollIntoView({
        block: target.hasAttribute("aria-current") ? "center" : "nearest",
      });
    }
    // Android can scroll the caret into view while leaving the lower edge of
    // a field behind the keyboard. Only move this sheet on focus or resize.
    const body = modal.querySelector<HTMLElement>(":scope > .sheetBody")!;
    const revealField = () => {
      const field = document.activeElement;
      if (
        !(field instanceof HTMLElement) ||
        !field.matches(
          'input:not([type="checkbox"], [type="range"], [type="radio"]), textarea',
        ) ||
        field.closest("dialog") !== modal
      )
        return;
      const bounds = body.getBoundingClientRect();
      const box = field.getBoundingClientRect();
      if (box.height + 24 > bounds.height) return;
      if (box.bottom > bounds.bottom - 12 || box.top < bounds.top + 12)
        body.scrollTop +=
          (box.top + box.bottom - bounds.top - bounds.bottom) / 2;
    };
    const resize = new ResizeObserver(revealField);
    resize.observe(body);
    modal.addEventListener("focusin", revealField);
    return () => {
      resize.disconnect();
      modal.removeEventListener("focusin", revealField);
      modal.close();
      // Discarding a draft can close both dialogs in the same React commit.
      // The outer opener is inert until its child has also been removed.
      if (opener instanceof HTMLButtonElement)
        queueMicrotask(() => {
          if (opener.isConnected && document.activeElement === document.body)
            opener.focus();
        });
    };
  }, []);
  return (
    <dialog
      ref={ref}
      className={`tcSheet ${variant}`}
      aria-label={toolbar ? title : undefined}
      aria-labelledby={toolbar ? undefined : id}
      aria-describedby={hint ? id + "-hint" : undefined}
      aria-modal="true"
      onCancel={(e) => {
        e.preventDefault();
        e.stopPropagation();
        close();
      }}
      onPointerDown={(e) => {
        outside.current = e.target === e.currentTarget;
      }}
      onClick={(e) => {
        if (outside.current && e.target === e.currentTarget) close();
      }}
    >
      <div className="sheetBody">
        {toolbar ?? (
          <div className="sheetHead">
            <h2 id={id}>{title}</h2>
            <button
              type="button"
              className="sheetClose"
              aria-label={back}
              onClick={close}
            >
              {variant === "reader" ? back : <Icon name="close" size={18} />}
            </button>
          </div>
        )}
        {hint && (
          <p className="sheetHint" id={id + "-hint"}>
            {hint}
          </p>
        )}
        {children}
      </div>
    </dialog>
  );
}

export function Picker({
  label,
  l,
  options,
  value,
  onChange,
  variant = "field",
  hint,
  caption,
  disabled,
}: {
  label: string;
  l: Localize;
  options: Option[];
  value: string;
  onChange: (value: string) => void;
  variant?: "field" | "scene" | "input" | "output" | "interface";
  hint?: string;
  caption?: string;
  disabled?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [query, search] = useState("");
  const selected = options.find((o) => o.value === value);
  const summary = caption ?? selected?.label ?? l("请选择", "Select");
  const field = variant === "field";
  const language = variant === "interface";
  const close = () => {
    setOpen(false);
    search("");
  };
  const filtered = options.filter((o) =>
    [o.label, o.hint].some((part) =>
      part?.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()),
    ),
  );
  const trigger = (
    <button
      type="button"
      aria-haspopup="dialog"
      aria-expanded={open}
      aria-label={label}
      aria-description={summary}
      disabled={disabled}
      className={
        field
          ? "sheetField"
          : language
            ? "interfaceSwitch"
            : "optionRow pickerRow"
      }
      onClick={() => setOpen(true)}
    >
      {language ? (
        <>
          <span className="meGlyph">
            <Icon name="globe" />
          </span>
          <span>{label}</span>
          <small>{summary}</small>
          <Icon name="right" size={16} />
        </>
      ) : field ? (
        <>
          <span>{summary}</span>
          <Icon name="down" size={16} />
        </>
      ) : (
        <>
          <Icon
            name={
              variant === "input"
                ? "mic"
                : variant === "scene"
                  ? (selected?.icon ?? "group")
                  : "phones"
            }
          />
          {label}
          <span className="optionValue">
            {summary}
            <Icon name="right" size={16} />
          </span>
        </>
      )}
    </button>
  );
  return (
    <>
      {field ? (
        <div className="fieldBlock">
          <span className="fieldLabel">{label}</span>
          {trigger}
        </div>
      ) : (
        trigger
      )}
      {open && !disabled && (
        <Sheet
          title={label}
          hint={hint}
          back={l("关闭", "Close")}
          close={close}
        >
          {options.length > 6 && (
            <label className="sheetSearch">
              <Icon name="search" size={17} />
              <input
                type="search"
                aria-label={l("搜索选项", "Search options")}
                placeholder={l("搜索选项", "Search options")}
                value={query}
                onChange={(e) => search(e.target.value)}
              />
            </label>
          )}
          <div
            className="sheetChoices"
            role="radiogroup"
            aria-label={label}
            onKeyDown={(e) => {
              const keys = ["ArrowDown", "ArrowUp", "Home", "End"];
              if (!keys.includes(e.key)) return;
              e.preventDefault();
              const rows = Array.from(
                e.currentTarget.querySelectorAll("button"),
              );
              const pos = rows.findIndex((b) => b === e.target);
              const index =
                e.key === "Home"
                  ? 0
                  : e.key === "End"
                    ? rows.length - 1
                    : (pos + (e.key === "ArrowDown" ? 1 : -1) + rows.length) %
                      rows.length;
              rows[index]?.focus();
            }}
          >
            {filtered.map((o) => (
              <button
                key={o.value}
                type="button"
                className="sheetChoice"
                role="radio"
                aria-checked={value === o.value}
                aria-label={o.label}
                aria-description={o.hint}
                onClick={() => {
                  close();
                  if (value !== o.value) onChange(o.value);
                }}
              >
                <span className="sheetSymbol">
                  {o.glyph ?? <Icon name={o.icon ?? "doc"} size={22} />}
                </span>
                <span className="choiceCopy">
                  <strong>{o.label}</strong>
                  {o.hint && <small>{o.hint}</small>}
                </span>
                <span className="sheetCheck">
                  {value === o.value && <Icon name="check" size={15} />}
                </span>
              </button>
            ))}
            {!filtered.length && (
              <p role="status" className="emptyText">
                {l("没有匹配的选项", "No matching options")}
              </p>
            )}
          </div>
        </Sheet>
      )}
    </>
  );
}

export function ConfirmAction({
  l,
  label,
  title,
  hint,
  confirm,
  onConfirm,
  className,
  disabled,
}: {
  l: Localize;
  label: string;
  title: string;
  hint: string;
  confirm: string;
  onConfirm: () => void;
  className?: string;
  disabled?: boolean;
}) {
  const [open, show] = useState(false);
  return (
    <>
      <button
        type="button"
        className={className}
        disabled={disabled}
        onClick={() => show(true)}
        aria-haspopup="dialog"
      >
        {label}
      </button>
      {open && (
        <Sheet
          title={title}
          hint={hint}
          back={l("关闭", "Close")}
          close={() => show(false)}
          variant="confirmSheet"
        >
          <div className="sheetActions">
            <button type="button" onClick={() => show(false)}>
              {l("取消", "Cancel")}
            </button>
            <button
              type="button"
              className="sheetDanger"
              onClick={() => {
                show(false);
                onConfirm();
              }}
            >
              {confirm}
            </button>
          </div>
        </Sheet>
      )}
    </>
  );
}
