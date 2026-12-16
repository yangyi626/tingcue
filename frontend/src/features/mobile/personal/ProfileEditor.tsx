import { PersonalCheck } from "./PersonalCheck";
import { useState } from "react";
import { Sheet } from "../Sheet";
import { native } from "../bridge";
import {
  edit,
  errorText,
  labels,
  type Field,
  type Profile,
  type Localize,
} from "./profile";

export function ProfileEditor({
  profile,
  l,
  close,
  saved,
}: {
  profile: Profile;
  l: Localize;
  close: () => void;
  saved: (next: Profile) => void;
}) {
  const [initial] = useState(profile);
  const [fields, set] = useState(initial.fields);
  const [shared, allow] = useState(initial.shared);
  const [avatar, image] = useState(initial.avatar);
  const [error, fail] = useState("");
  const [busy, lock] = useState(false);
  const [confirm, ask] = useState(false);
  const dirty =
    fields !== initial.fields ||
    shared !== initial.shared ||
    avatar !== initial.avatar;
  const tooLong = Object.entries(fields).some(
    ([k, v]) => Array.from(v.trim()).length > (k === "nickname" ? 24 : 120),
  );
  async function perform(operation: () => Promise<void>) {
    if (busy) return;
    lock(true);
    fail("");
    try {
      await operation();
    } catch (e) {
      fail(errorText(e, l));
    } finally {
      lock(false);
    }
  }
  const selected = shared.filter((k) => fields[k]?.trim());
  return (
    <Sheet
      title={l("个人画像", "Personal profile")}
      back={l("返回", "Back")}
      variant="mePanel"
      close={() => {
        if (!busy) {
          if (dirty) ask(true);
          else close();
        }
      }}
    >
      <div className="profilePhoto">
        {avatar && (
          <span className="meAvatar">
            <img alt={l("本机头像", "Local photo")} src={avatar} />
          </span>
        )}
        <button
          disabled={busy}
          onClick={() =>
            void perform(async () => {
              const result = await native<string | null>("personal.avatar");
              if (result) image(result);
            })
          }
        >
          {l("选择头像", "Choose photo")}
        </button>
        {avatar && (
          <button disabled={busy} onClick={() => image("")}>
            {l("恢复默认", "Remove")}
          </button>
        )}
      </div>
      <label className="meInput">
        {l("昵称", "Nickname")}
        <input
          autoComplete="off"
          placeholder={l("我", "Me")}
          value={fields.nickname ?? ""}
          onChange={(e) => set({ ...fields, nickname: e.target.value })}
        />
      </label>
      <small>
        {l(
          "昵称和头像仅在这台手机显示。以下信息均可留空。",
          "Your name and photo stay on this device. All fields are optional.",
        )}
      </small>
      {(Object.keys(labels) as Field[]).map((k) => (
        <div key={k} className="meField">
          <label className="meInput">
            {l(labels[k][0], labels[k][1])}
            <input
              autoComplete="off"
              value={fields[k] ?? ""}
              onChange={(e) => set({ ...fields, [k]: e.target.value })}
            />
          </label>
          <PersonalCheck
            l={l}
            label={l("允许用于提示", "Use for suggestions")}
            name={
              l(labels[k][0], labels[k][1]) +
              l("允许用于提示", " for suggestions")
            }
            checked={shared.includes(k)}
            disabled={!fields[k]?.trim() && !shared.includes(k)}
            change={(enabled) =>
              allow(enabled ? [...shared, k] : shared.filter((v) => v !== k))
            }
          />
        </div>
      ))}
      <section className="meSummary">
        <strong>
          {l("允许发送至 DeepSeek 的范围", "Allowed context for DeepSeek")}
        </strong>
        <p>
          {selected
            .map(
              (k) => l(labels[k][0], labels[k][1]) + " · " + fields[k]?.trim(),
            )
            .join(" / ") || l("未选择任何字段", "No fields selected")}
        </p>
        <small>
          {l(
            "只有在「数据与隐私」开启会中使用后，才会发送选中的信息。",
            "Selected details are sent only when enabled in Data & privacy.",
          )}
        </small>
      </section>
      {tooLong && (
        <p role="alert">
          {l(
            "昵称最多 24 字，其他每项最多 120 字。",
            "Use up to 24 characters for the name and 120 per field.",
          )}
        </p>
      )}
      {error && <p role="alert">{error}</p>}
      <button
        className="stagePrimary"
        disabled={busy || tooLong}
        onClick={() =>
          void perform(async () => {
            saved(
              await edit("personal.save", initial, {
                fields,
                shared: selected,
                ...(avatar !== initial.avatar ? { avatar } : {}),
              }),
            );
            close();
          })
        }
      >
        {l("保存资料", "Save profile")}
      </button>
      {confirm && (
        <Sheet
          title={l("放弃未保存的更改？", "Discard changes?")}
          back={l("返回", "Back")}
          close={() => ask(false)}
        >
          <button className="stagePrimary" onClick={() => ask(false)}>
            {l("继续编辑", "Keep editing")}
          </button>
          <button className="stageSecondary" onClick={close}>
            {l("放弃更改", "Discard changes")}
          </button>
        </Sheet>
      )}
    </Sheet>
  );
}
