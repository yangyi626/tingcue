import { BeanManager } from "../BeanManager";
import { PersonalCheck } from "./PersonalCheck";
import {
  lazy,
  Suspense,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type ComponentProps,
  type ReactNode,
} from "react";
import { LicenseInfo } from "../../../shared/LicenseInfo";
import { Diagnostics } from "../Diagnostics";
import { Icon } from "../SoundArt";
import { languages, Picker, Sheet } from "../Sheet";
import { native, type MobileState } from "../bridge";
import { ProfileEditor } from "./ProfileEditor";
import { StoragePage } from "./StoragePage";
import { edit, duration, errorText, type Profile, type Usage } from "./profile";
import {
  EnrollmentSheet,
  ownerLabel,
  type OwnerStatus,
} from "./EnrollmentSheet";
import { LearningHistory } from "./LearningHistory";
import { MemoryList } from "./MemoryList";
import "./personal.css";
import { TwinCenter } from "./TwinCenter";

import type { StudyLink } from "./learning";
const LearningPanel = lazy(async () => ({
  default: (await import("./LearningPanel")).LearningPanel,
}));

type Props = {
  beanFeedback: string;
  openStudySource: StudyLink;
  s: MobileState;
  l: (zh: string, en: string) => string;
  fail: (code: string) => void;
  prefs: (patch: Record<string, string | boolean>) => void;
  stylePanel: ReactNode;
  modelPanel: ReactNode;
  privacy: ReactNode;
};

export function MePage({
  beanFeedback,
  openStudySource,
  s,
  l,
  fail,
  prefs,
  stylePanel,
  modelPanel,
  privacy,
}: Props) {
  const [ownerFailed, setOwnerFailed] = useState(false);
  const [owner, setOwner] = useState<OwnerStatus>();
  useEffect(() => {
    if (!s.owner) return;
    let active = true;
    void native<OwnerStatus>("owner.status")
      .then((result) => {
        if (active) {
          setOwner(result);
          setOwnerFailed(false);
        }
      })
      .catch(() => {
        if (active) {
          setOwnerFailed(true);
          setOwner(undefined);
        }
      });
    return () => {
      active = false;
    };
  }, [s.owner, s.phase, s.revision]);
  const [path, setPath] = useState<string[]>([]);
  const panel = path.at(-1);
  function show(id: string) {
    setPath((previous) => (id ? [...previous, id] : previous.slice(0, -1)));
  }
  const [profile, setProfile] = useState<Profile>();
  const identity = useRef<HTMLButtonElement>(null);
  const hadIntro = useRef(false);
  useLayoutEffect(() => {
    // The onboarding opener disappears after a first save or skip.
    if (
      hadIntro.current &&
      profile?.welcomed &&
      document.activeElement === document.body
    )
      identity.current?.focus();
    hadIntro.current = profile?.welcomed === false;
  }, [profile?.welcomed]);
  const [stats, setStats] = useState<Usage | null>();
  const [summary, setSummary] = useState<{
    style: number;
    memory: number;
    queued: number;
  }>();
  useEffect(() => {
    if (!s.personal || !s.styleOptIn) return;
    let live = true;
    void native<typeof summary>("learning.summary")
      .then((value) => {
        if (live) setSummary(value);
      })
      .catch(() => {
        if (live) setSummary(undefined);
      });
    return () => {
      live = false;
    };
  }, [s.personal, s.styleOptIn, s.revision, panel]);
  const pending = (count: number) =>
    l(`待确认 ${count} 条`, `${count} pending`);
  const [problem, report] = useState("");
  const [busy, lock] = useState(false);
  useEffect(() => {
    if (!s.personal) return;
    let active = true;
    void native<Profile>("personal.get")
      .then((p) => {
        if (active)
          setProfile((current) =>
            current && current.revision > p.revision ? current : p,
          );
      })
      .catch(() => {
        if (active) report("profile");
      });
    return () => {
      active = false;
    };
  }, [s.personal, s.revision, s.phase]);
  useEffect(() => {
    if (!s.personal) return;
    let active = true;
    void native<Usage>("personal.stats")
      .then((v) => {
        if (active) setStats(v);
      })
      .catch(() => {
        if (active) setStats(null);
      });
    return () => {
      active = false;
    };
  }, [s.personal, s.revision, s.phase, s.usageRevision]);
  function change(method: string, patch: Record<string, unknown>) {
    if (!profile || busy) return;
    lock(true);
    report("");
    void edit(method, profile, patch)
      .then(setProfile)
      .catch((e: Error) => report(e.message))
      .finally(() => lock(false));
  }
  const idle = s.phase === "idle";
  const center = s.twinCenter && s.personal;
  const titles: Record<string, string> = {
    bean: l("我的设备", "My devices"),
    settings: l("系统设置", "Settings"),
    memory: l("长期记忆", "Long-term memory"),
    history: l("学习记录", "Learning history"),
    owner: l("声纹管理", "Voice profile"),
    storage: l("存储空间", "Storage"),
    style: l("表达习惯", "Speaking style"),
    model: l("模型配置", "Model"),
    voice: l("语音与播报", "Speech & playback"),
    diagnostics: l("会话诊断", "Diagnostics"),
    privacy: l("数据与隐私", "Data & privacy"),
    about: l("关于 TingCue", "About TingCue"),
  };
  function row(
    id: string,
    icon: ComponentProps<typeof Icon>["name"],
    detail?: string,
    disabled = false,
  ) {
    return (
      <button
        type="button"
        className="meRow"
        disabled={disabled}
        onClick={() => show(id)}
      >
        <span className="meGlyph">
          <Icon name={icon} />
        </span>
        <span>{titles[id]}</span>
        {detail && <small>{detail}</small>}
        <Icon name="right" size={16} />
      </button>
    );
  }
  const devices = s.beanManager && (
    <section className="mobileCard meGroup beanEntry">
      {row(
        "bean",
        "audio",
        s.testingBean
          ? l("测试中", "Testing")
          : s.usingBean
            ? l("本场使用录音豆", "Bean selected")
            : s.beanPaired
              ? l("录音豆已配对", "Bean paired")
              : l("添加录音豆", "Pair Bean"),
      )}
    </section>
  );
  const intro = (
    <>
      {profile && !profile.welcomed && (
        <section className="mobileCard meIntro">
          <h2>{l("让提示更适合你", "Make suggestions yours")}</h2>
          <p>
            {l(
              "填写角色和目标，帮助分身理解你的需要。声纹和会后学习需单独授权。",
              "Start with your role and goals. Voice matching and learning need separate permission. You can always skip.",
            )}
          </p>
          <div>
            <button disabled={busy} onClick={() => show("profile")}>
              {l("填写资料", "Edit profile")}
            </button>
            <button disabled={busy} onClick={() => change("personal.save", {})}>
              {l("稍后再说", "Skip for now")}
            </button>
          </div>
        </section>
      )}
    </>
  );
  const usage = (
    <>
      {stats && (
        <>
          <div className="meStats">
            <span>
              <strong>{stats.meetings}</strong>
              {l("会议次数", "Meetings")}
            </span>
            <span>
              <strong>{duration(stats.ms)}</strong>
              {l("聆听时长", "Listening")}
            </span>
            <span>
              <strong>{stats.tips}</strong>
              {l("AI 提示", "AI tips")}
            </span>
          </div>
          <small className="meSince">
            {l("统计自 ", "On device since ")}
            {new Date(stats.since).toLocaleDateString(s.ui)}
            {stats.interrupted > 0 &&
              l(
                ` · ${stats.interrupted} 场曾中断`,
                ` · ${stats.interrupted} interrupted`,
              )}
          </small>
        </>
      )}
      {stats === null && (
        <small>{l("统计暂不可用", "Statistics unavailable")}</small>
      )}
    </>
  );
  const settings = (
    <section className="mobileCard meGroup">
      {!center && <h2>{titles.settings}</h2>}
      {center &&
        s.owner &&
        row(
          "owner",
          "session",
          ownerFailed ? l("暂不可用", "Unavailable") : ownerLabel(owner, l),
          !owner,
        )}

      {row("model", "settings", s.key ? "DeepSeek" : l("未配置", "Not set"))}
      {row("voice", "phones")}
      <Picker
        l={l}
        label={l("界面语言", "Interface language")}
        variant="interface"
        value={s.ui}
        caption={s.ui === "zh" ? "中文" : "English"}
        options={languages}
        onChange={(ui) => prefs({ ui })}
        hint={l(
          "更改界面语言不会改变 AI 回复语言。",
          "This does not change your AI response language.",
        )}
      />
      {row("privacy", "shield")}
      {profile && row("storage", "storage")}
      {row("about", "info", s.preview ? undefined : s.version)}
    </section>
  );
  return (
    <div className="mobileStack me">
      {center ? (
        <TwinCenter
          {...{ s, l, profile, identity, show, panel }}
          intro={
            <>
              {devices}
              {intro}
              {(s.learningLab || s.learningStored) && (
                <Suspense fallback={null}>
                  <LearningPanel
                    s={s}
                    l={l}
                    openSource={openStudySource}
                    pause={(enabled) =>
                      change("personal.consent", { feature: "paused", enabled })
                    }
                    toggling={busy || !profile}
                    profileError={
                      problem ? errorText(new Error(problem), l) : ""
                    }
                  />
                </Suspense>
              )}
            </>
          }
        />
      ) : (
        <section className="meHero">
          <button
            ref={identity}
            className="meIdentity"
            disabled={!profile}
            onClick={() => show("profile")}
          >
            <span className="meAvatar" aria-hidden="true">
              {profile?.avatar ? (
                <img src={profile.avatar} alt="" />
              ) : profile?.fields.nickname ? (
                Array.from(profile.fields.nickname)[0]
              ) : (
                <Icon name="person" size={28} />
              )}
            </span>
            <span>
              <strong>{profile?.fields.nickname || l("我", "Me")}</strong>
              <small>
                {profile
                  ? l("个人画像", "Personal profile")
                  : l("本机档案", "On this device")}
              </small>
            </span>
            {profile && <Icon name="right" />}
          </button>
          {usage}
        </section>
      )}
      {!s.personal && (
        <small>
          {l(
            "当前环境不支持个人档案和硬件录入。",
            "Profiles and voice enrollment are unavailable here.",
          )}
        </small>
      )}
      {problem && !panel && (
        <p role="alert">{errorText(new Error(problem), l)}</p>
      )}
      {!center && devices}
      {!center && intro}
      {!center && (
        <section className="mobileCard meGroup meTwin">
          <h2>{l("我的数字分身", "My digital twin")}</h2>
          {s.owner &&
            row(
              "owner",
              "session",
              ownerFailed ? l("暂不可用", "Unavailable") : ownerLabel(owner, l),
              !owner,
            )}
          {row(
            "style",
            "reply",
            profile?.flags.paused
              ? l("已暂停", "Paused")
              : !s.styleOptIn
                ? l("手动管理", "Manual")
                : !s.key
                  ? l("缺少密钥", "Key required")
                  : summary?.style
                    ? pending(summary.style)
                    : summary?.queued
                      ? l("等待分析", "Queued")
                      : l("会后学习已开", "Learning on"),
          )}
          {profile &&
            row(
              "memory",
              "library",
              s.styleOptIn && summary?.memory
                ? pending(summary.memory)
                : undefined,
            )}
          {profile && row("history", "clock")}
        </section>
      )}
      {!center
        ? settings
        : path.includes("settings") && (
            <Sheet
              variant="mePanel"
              title={titles.settings}
              back={l("返回", "Back")}
              close={() => show("")}
            >
              {stats &&
                (stats.meetings > 0 ||
                  stats.ms > 0 ||
                  stats.tips > 0 ||
                  stats.interrupted > 0) && (
                  <div className="mobileCard meUsage">{usage}</div>
                )}
              {settings}
            </Sheet>
          )}
      {panel === "profile" && profile && (
        <ProfileEditor
          profile={profile}
          l={l}
          close={() => show("")}
          saved={setProfile}
        />
      )}
      {panel === "owner" && owner && (
        <EnrollmentSheet
          value={owner}
          idle={idle}
          refresh={setOwner}
          l={l}
          close={() => show("")}
        />
      )}
      {path.includes("history") && (
        <Sheet
          variant="mePanel"
          title={titles.history}
          back={l("返回", "Back")}
          close={() => show("")}
        >
          <LearningHistory
            key={String(s.revision) + String(s.styleOptIn)}
            l={l}
            review={show}
          />
        </Sheet>
      )}
      {path.includes("memory") && (
        <Sheet
          variant="mePanel"
          title={titles.memory}
          back={l("返回", "Back")}
          close={() => show("")}
        >
          <MemoryList
            s={s}
            l={l}
            enabled={!!profile?.flags.profile && !profile.flags.paused}
            styles={() => show("style")}
          />
        </Sheet>
      )}
      {panel &&
        panel !== "settings" &&
        panel !== "profile" &&
        panel !== "owner" &&
        panel !== "memory" &&
        panel !== "history" && (
          <Sheet
            variant="mePanel"
            key={panel}
            title={titles[panel]}
            back={l("返回", "Back")}
            close={() => show("")}
          >
            {problem && <p role="alert">{errorText(new Error(problem), l)}</p>}
            {panel === "bean" && (
              <BeanManager s={s} l={l} feedback={beanFeedback} />
            )}
            {panel === "storage" && (
              <StoragePage l={l} idle={idle} done={() => show("")} />
            )}
            {panel === "privacy" && profile && (
              <>
                {center && (
                  <div className="meGroup">
                    {row(
                      "style",
                      "reply",
                      s.styleOptIn
                        ? l("会后学习已开启", "Learning on")
                        : l("管理会后学习", "Learning settings"),
                    )}
                  </div>
                )}
                <PersonalCheck
                  l={l}
                  label={l(
                    "会中使用个人资料与长期记忆",
                    "Use profile and memories in meetings",
                  )}
                  checked={!!profile.flags.profile}
                  disabled={busy || (!idle && !profile.flags.profile)}
                  change={(enabled) =>
                    change("personal.consent", { feature: "profile", enabled })
                  }
                />
                <small>
                  {l(
                    "开启后，选中的画像字段和适用的已确认记忆将随提示请求发送至 DeepSeek。已发出的请求不能撤回。",
                    "Selected profile fields and applicable confirmed memories go to DeepSeek with suggestions. Sent requests cannot be recalled.",
                  )}
                </small>
                <PersonalCheck
                  l={l}
                  label={l("暂停全部个性化", "Pause all personalization")}
                  checked={!!profile.flags.paused}
                  disabled={busy}
                  change={(enabled) =>
                    change("personal.consent", { feature: "paused", enabled })
                  }
                />
                <small>
                  {l(
                    "暂停时不识别本人，不使用个人资料或偏好。期间的会议照常保存，恢复后不会自动学习这些会议。",
                    "Pausing stops speaker matching and use of your profile and preferences. Meetings still save, but learning skips those meetings even after you resume.",
                  )}
                </small>
              </>
            )}
            {panel === "model" && modelPanel}
            {panel === "style" && (
              <>
                {!s.hermes && (
                  <small>
                    {l(
                      "当前版本可以手动添加和修改表达习惯。",
                      "You can add and edit speaking preferences manually in this version.",
                    )}
                  </small>
                )}
                {s.hermes && !s.key && (
                  <small>
                    {l(
                      "会后学习需要密钥。请先在「模型配置」中设置，也可直接手动添加偏好。",
                      "Learning needs an API key. Set one under Model or add a preference manually.",
                    )}
                  </small>
                )}
                {s.styleOptIn &&
                  s.key &&
                  (profile?.flags.paused ? (
                    <small>
                      {l(
                        "个性化已暂停。可在数据与隐私中恢复。",
                        "Personalization paused. Resume under Data & privacy.",
                      )}
                    </small>
                  ) : summary?.queued ? (
                    <small>
                      {l(
                        `还有 ${summary.queued} 条待分析，聆听结束后继续。`,
                        `${summary.queued} queued. Analysis waits while listening.`,
                      )}
                    </small>
                  ) : (
                    summary?.style === 0 && (
                      <small>
                        {l(
                          "暂无待确认的表达习惯。可在会议详情标注本人发言后发起分析。",
                          "No style drafts. Mark your words in a meeting to request analysis.",
                        )}
                      </small>
                    )
                  ))}
                {stylePanel}
              </>
            )}
            {panel === "diagnostics" &&
              (idle ? (
                <Diagnostics
                  history={!!s.diagnosticHistory}
                  l={l}
                  fail={fail}
                />
              ) : (
                l("请在会后查看。", "Available after the meeting.")
              ))}
            {panel === "about" && (
              <>
                {s.version && !s.preview && (
                  <div className="meAbout">
                    <strong>TingCue</strong>
                    <small>
                      {l("版本 ", "Version ")}
                      {s.version}
                    </small>
                  </div>
                )}
                <LicenseInfo language={s.ui} embedded />
                {!s.preview && (
                  <section className="meGroup meSupport">
                    <h2>{l("问题排查", "Troubleshooting")}</h2>
                    <small>
                      {l(
                        "如果录音、转写或播报有问题，可在这里查看会话详情。",
                        "Check a session if recording, transcription or playback fails.",
                      )}
                    </small>
                    {row(
                      "diagnostics",
                      "chart",
                      idle ? undefined : l("会后查看", "After meeting"),
                      !idle,
                    )}
                  </section>
                )}
              </>
            )}
            {panel === "privacy" && privacy}
            {panel === "voice" && (
              <>
                <p>
                  {l(
                    "播报跟随手机当前媒体输出。蓝牙断开时，声音可能从扬声器播放。试听文字将发送至 DeepSeek 合成语音，按量计费。",
                    "Speech follows the phone’s media output and may switch to the speaker if Bluetooth disconnects. DeepSeek charges for synthesizing the sample.",
                  )}
                </p>
                <button
                  type="button"
                  className="stagePrimary"
                  disabled={!idle || s.preview}
                  onClick={() =>
                    void native("previewVoice")
                      .then(() => show(""))
                      .catch((e: Error) => fail(e.message))
                  }
                >
                  {l("试听播报", "Preview voice")}
                </button>
              </>
            )}
          </Sheet>
        )}
    </div>
  );
}
