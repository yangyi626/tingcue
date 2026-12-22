import { BeanLive } from "./BeanManager";
import { RefineImage } from "./ImageNote";
import { SavedTurns } from "./SavedTurns";
import { PersonalCheck } from "./personal/PersonalCheck";
import { RecordingAction, ReviewDefaults, useReviews } from "./RecordingReview";
import { MobileLibrary } from "./MobileLibrary";
import { TaskEditor, TaskRow, TasksPage, useTasks, type Task } from "./Tasks";
import { TipSources, liveLink, type PassageLink } from "./TipSources";
import { TurnReview } from "./personal/TurnReview";
import { MePage } from "./personal/MePage";
import {
  RecordingPanel,
  clockTime,
  type RecordingInfo,
} from "./RecordingPanel";
import {
  lazy,
  Suspense,
  useCallback,
  useEffect,
  useState,
  useRef,
} from "react";
import { translator, words, type Message } from "../../shared/i18n";
import { type Preparation } from "../../shared/types";
import { mobileState, native, type MobileState, type Doc } from "./bridge";
import { SourceHistory, type VersionInfo } from "./SourceHistory";
import { Icon, Ribbon, SoundOrb } from "./SoundArt";
import { ConfirmAction, Picker, Sheet, languages, sceneOptions } from "./Sheet";
import "./mobile.css";
import "./listening.css";

const errors: Record<string, [string, string]> = {
  usageFailed: [
    "聆听统计未完整保存。",
    "Listening statistics may be incomplete.",
  ],
  changedSource: ["来源已移除或更改", "Source changed or removed"],
  changedTaskQuote: [
    "这条原句已更改或移除，请重新查看待办。",
    "This quote changed or was removed. Reopen your tasks.",
  ],
  diagnosticsSaved: ["已保存诊断文件。", "Diagnostics saved."],
  noKey: [
    "请在「我的 → 系统设置 → 模型配置」中配置 DeepSeek API Key。",
    "Set your DeepSeek API key under Me → Settings → Model.",
  ],
  operationFailed: [
    "操作失败，请检查网络或文件后重试。",
    "Operation failed. Check your network or file and retry.",
  ],
  localSaved: [
    "录音已保存在「知识库 → 会议记录」。",
    "Saved to Library → Meetings.",
  ],
  dataInvalid: [
    "无法识别数据格式，请检查分隔符或 JSON 结构。",
    "Check the delimiter or JSON structure.",
  ],
  mediaFailed: [
    "无法读取或转写音轨，未保存。请检查媒体格式和网络。",
    "Audio decoding or transcription failed. Nothing saved.",
  ],
  noSpeech: ["未识别到语音，未保存。", "No speech recognized. Nothing saved."],
  noAudio: [
    "未找到音轨，请选择有声音的视频或音频。",
    "Choose a video or audio file with a sound track.",
  ],
  mediaDuration: [
    "请选择时长不超过 30 分钟的音视频。",
    "Select a clip up to 30 minutes long.",
  ],
  fileLarge: [
    "文件超过导入限制（16 MB、600 页或 200 万字）。",
    "File exceeds the import limit (16 MB, 600 pages or 2M characters).",
  ],
  imageType: [
    "请选择有效的 JPG、PNG 或 WebP 图片。",
    "Select a valid JPG, PNG or WebP image.",
  ],
  ocrIncomplete: [
    "识别结果不完整，未导入。可拆分文件后重试。",
    "Incomplete OCR response. Nothing imported. Try splitting the file.",
  ],
  ocrFailed: [
    "DeepSeek 识别失败。未导入文件，已发送的页面可能计费。",
    "DeepSeek OCR failed. No file saved. Sent pages may incur charges.",
  ],
  ocrPartial: [
    "已导入。部分页面未识别到文字，请对照原件核对。",
    "Imported. Some pages had no readable text. Check the original.",
  ],
  ocrImported: [
    "扫描件已由 DeepSeek 识别并导入。提炼前请核对数字和日期。",
    "Scans recognized by DeepSeek. Check numbers and dates before extracting insights.",
  ],
  fileExists: [
    "这份文件已在知识库中，原内容已保留。",
    "Already in your library. The existing content was kept.",
  ],
  importCancelled: [
    "已停止导入，未保存导入内容。",
    "Import stopped. No content was saved.",
  ],
  fileType: [
    "请选择 PDF 或 UTF-8 编码的 MD、TXT、CSV、TSV、JSON 文件。",
    "Choose PDF or UTF-8 Markdown, TXT, CSV, TSV or JSON.",
  ],
  noText: [
    "这份文件没有可提取的文字。",
    "This document has no extractable text.",
  ],
  styleUnavailable: [
    "本次没有可用的偏好建议，已保存的偏好仍然有效。",
    "No usable suggestion this time. Saved preferences are unchanged.",
  ],
  duplicateStyle: [
    "已有相同偏好，请直接编辑原来的适用范围。",
    "This preference is already saved. Edit its scope instead.",
  ],
  styleLong: [
    "偏好总长度最多 1375 字。",
    "Preferences allow up to 1375 characters in total.",
  ],
  stale: [
    "内容已变化，请刷新或重新生成。",
    "Content changed. Refresh or regenerate it.",
  ],
  asrNetwork: [
    "网络中断或超时，这段未能转写。请检查网络，下一段会继续尝试。",
    "Connection lost or timed out. This segment was missed. Check your network. Transcription will continue with the next segment.",
  ],
  turnBacklog: [
    "处理积压，已跳过这一段。后续发言会继续处理。",
    "Processing fell behind. This segment was skipped. Later speech will still be processed.",
  ],
  cueNetwork: [
    "网络中断或超时，这一轮未生成建议。请检查网络。",
    "Connection lost or timed out. No reply for this turn. Check your network.",
  ],
  cueUnavailable: [
    "这一轮未能生成建议。请查看转写，后续发言会继续处理。",
    "No reply for this turn. Check the transcript. Later speech will still be processed.",
  ],
  cloudAsrFailed: [
    "DeepSeek 转写失败，未收到这段文字。请检查网络、密钥和余额。",
    "DeepSeek transcription failed for this segment. Check your network, key and balance.",
  ],
  voiceNetwork: [
    "语音连接中断，请检查网络后重试。",
    "Speech connection interrupted. Check your network and try again.",
  ],
  keyDenied: [
    "密钥或权限无效，请检查「我的 → 系统设置 → 模型配置」。",
    "Check your key and access under Me → Settings → Model.",
  ],
  voiceFailed: [
    "语音合成失败或传输中断，请重试。",
    "Speech synthesis or transfer failed. Try again.",
  ],
  audioFailed: [
    "播放失败，请检查手机的媒体输出后重试。",
    "Playback failed. Check your media output and try again.",
  ],
  voiceLoading: ["正在准备语音…", "Preparing speech…"],
  voicePlaying: ["正在播放试听。", "Playing the sample."],
  voiceComplete: ["试听播放结束。", "Sample playback finished."],
  routeLost: [
    "音频输出已切换，本轮播报已取消。后续提示可能外放，请检查耳机。",
    "Audio output changed. This cue was cancelled. Check your headphones before the next cue.",
  ],
  focusLost: [
    "音频被其他应用占用，会话已结束。请在方便时重新开始。",
    "Audio focus was interrupted. Restart when ready.",
  ],
  transcriptSaveFailed: [
    "本场记录未能完整保存。请先核对转写和手机剩余空间。",
    "Some meeting data could not be saved. Check the transcript and free space.",
  ],
  archivePending: [
    "转写已保存在手机，笔记等待重试。",
    "Transcript saved locally. Note extraction is pending.",
  ],
  filterTimeout: [
    "发言筛选超时，这段未保存。",
    "Screening timed out. This segment was omitted.",
  ],
  filterUnavailable: [
    "有一段发言未能完成筛选，已跳过保存。",
    "A segment could not be screened and was omitted.",
  ],
  beanMicOk: [
    "麦克风测试完成，已检测到声音。",
    "Mic test complete. Sound detected.",
  ],
  beanMicQuiet: [
    "测试音量很低，请靠近录音豆说话。",
    "Very quiet. Speak closer to the Bean.",
  ],
  beanMicGap: [
    "测试中有丢包，请靠近手机重试。",
    "Packets lost. Move closer to the phone and retry.",
  ],
  beanOk: [
    "连接自检通过。已收到 3 秒测试音，未开启麦克风。",
    "Received three seconds of test tone. The microphone stayed off.",
  ],
  beanWeak: [
    "测试音出现缺口或延迟，请靠近录音豆再试。",
    "Test audio was interrupted or delayed. Move closer and try again.",
  ],
  beanOff: [
    "请打开蓝牙，并确认系统支持低功耗蓝牙。",
    "Turn on Bluetooth and check BLE support.",
  ],
  beanPair: [
    "请核对录音豆配对码，再重新开始。",
    "Check your Bean pairing code and restart.",
  ],
  beanScan: [
    "未找到录音豆。请靠近已开机的设备，检查蓝牙扫描权限。",
    "Bean not found. Move closer and check Bluetooth scan permissions.",
  ],
  beanLost: [
    "录音豆连接中断或验证失败。请检查配对码并重新开始，未切换到手机收音。",
    "Bean connection or verification failed. Check the code and restart. The phone mic stayed off.",
  ],
  beanGap: [
    "录音豆传输短暂中断，部分声音缺失。",
    "A brief Bean interruption caused an audio gap.",
  ],
  beanMtu: [
    "当前蓝牙连接无法传输所需长度的音频包。",
    "This BLE connection cannot carry the required audio packet size.",
  ],
  beanFirmware: [
    "这枚录音豆不支持断线补传。请关闭本次补传后再开始录音。",
    "This Bean does not support recovery. Turn it off to record with the current firmware.",
  ],
  beanProtocol: [
    "录音豆协议不兼容，请检查固件版本。",
    "Incompatible Bean protocol. Check the firmware.",
  ],
  beanMode: [
    "检测到测试音固件，无法用于会话。",
    "Test-tone firmware cannot start a meeting.",
  ],
  beanPermission: [
    "请允许访问附近设备。安卓 11 及以下扫描蓝牙需要位置权限。",
    "Allow Nearby devices. Android 11 and earlier need location for Bluetooth scanning.",
  ],
  micStalled: [
    "麦克风停止返回数据，会话已结束。请检查麦克风隐私开关和其他录音应用，再重新开始。",
    "The microphone stopped delivering audio. Check microphone privacy and other recording apps before restarting.",
  ],
  micRecovered: [
    "已重新打开麦克风，部分声音可能缺失。",
    "Microphone reopened. Some audio may be missing.",
  ],
  decoderGap: [
    "转写积压，部分语音未转写。麦克风仍在采集。",
    "Decoder backlog. Some audio was not transcribed. Capture continues.",
  ],
  recordingInterrupted: [
    "录音可能有缺失，请在会后回听核对。",
    "Audio may be missing. Review the recording after the session.",
  ],
  recordingFailed: [
    "录音操作失败，请重试。",
    "Recording operation failed. Try again.",
  ],
  imported: ["文件已存入本机知识库。", "File added to the device library."],
};

type PickText = (zh: string, en: string) => string;
type MobileTab = "session" | "tasks" | "library" | "settings";

// Keep timing and per-segment classifications in the session report.
// During a meeting, surface the microphone state and actionable warnings.
function listeningStatus(state: MobileState, l: PickText) {
  switch (state.listening) {
    case "STARTING":
      return l("正在连接麦克风…", "Connecting to the microphone…");
    case "NO_FRAMES":
      return l(
        "麦克风已中断，请检查连接",
        "Microphone interrupted. Check the connection.",
      );
    case "ZERO":
      return l(
        "听不到声音，请检查麦克风是否静音",
        "No sound. Check whether the microphone is muted.",
      );
    case "FAINT":
      return l(
        "声音较轻，请靠近麦克风",
        "Low volume. Move closer to the microphone.",
      );
    case "BEHIND":
      return l(
        "转写稍有延迟，仍在聆听",
        "Transcription is catching up. Still listening.",
      );
    case "SPEECH":
      return l("正在聆听", "Listening");
    default:
      return l("等待发言", "Waiting for speech");
  }
}

// The most recent segment may already belong to another speaker. Only attach
// a playback outcome to the cue that actually owns the player.
function cueNotice(state: MobileState, l: PickText) {
  if (!state.cue) return null;
  const started = state.delay != null;
  switch (state.cueStatus) {
    case "YIELDED":
      return started
        ? l("检测到持续发言，已停止播报", "Stopped for continued speech")
        : l(
            "检测到持续发言，已取消播报",
            "Speech continued. Playback cancelled.",
          );
    case "EXPIRED":
      return l("建议已过时，未播出", "Cue expired before playback");
    case "SYNTHESIS_FAILED":
      if (started)
        return l(
          "语音传输中断，请查看文字",
          "Audio interrupted. Read the reply above.",
        );
      switch (state.cueIssue) {
        case "balance":
          return l(
            "未播出，请检查 DeepSeek 余额",
            "No playback. Check your DeepSeek balance.",
          );
        case "busy":
          return l(
            "未播出，语音请求过于频繁",
            "No playback. Speech rate limit reached.",
          );
        case "noKey":
        case "keyDenied":
          return l(
            "未播出，请在「我的」检查模型密钥",
            "No playback. Check the key in Me → Settings → Model.",
          );
        case "voiceNetwork":
          return l(
            "未播出，请检查网络连接",
            "No playback. Check your connection.",
          );
        default:
          return l(
            "语音生成失败，未播出",
            "Speech generation failed. No playback.",
          );
      }
    case "PLAYBACK_FAILED":
      return started
        ? l(
            "播报中断，请检查媒体输出",
            "Playback interrupted. Check media output.",
          )
        : l(
            "无法确认播报，请检查媒体输出",
            "Playback unconfirmed. Check media output.",
          );
    case "REPLACED":
      return started
        ? l("已进入下一轮，播报中止", "Stopped for the next turn")
        : l("已进入下一轮，取消播报", "Cancelled for the next turn");
    default:
      return null;
  }
}

const ExperienceLibrary = lazy(async () => ({
  default: (await import("./personal/ExperienceLibrary")).ExperienceLibrary,
}));
const DocumentReader = lazy(() => import("./DocumentReader"));

export function MobileApp() {
  const [s, set] = useState<MobileState>();
  const [error, fail] = useState("");
  const [page, nav] = useState<MobileTab | "prep">("session");
  const [roomOnly, setRoomOnly] = useState(true);
  const [visibleLines, showLines] = useState(20);
  useEffect(() => {
    if (s?.phase === "active") showLines(20);
  }, [s?.phase]);
  useEffect(() => {
    window.scrollTo(0, 0);
  }, [page, s?.phase]);
  const [docs, setDocs] = useState<Doc[]>([]);
  const [quoteTickets, setQuoteTickets] = useState<string[]>([]);
  const [denoise, setDenoise] = useState(true);
  const [bean, setBean] = useState(false);
  const [localMode, setLocalMode] = useState(false);
  const [repair, allowRepair] = useState(false);
  useEffect(() => {
    allowRepair(false);
  }, [bean, localMode, page, s?.beanPaired, s?.beanReconnect, s?.phase]);
  const [keepAudio, keep] = useState(true);
  const [personalOptions, configure] = useState({
    skipPersonal: false,
    temporaryRole: "",
  });
  const [pending, setPending] = useState(0);
  const [preparation, prep] = useState<Preparation>();
  const [preparing, setPreparing] = useState(false);
  const [rendering, setRendering] = useState(false);
  const recordingPlayer = useRef<{ playAt: (ms: number) => void }>(null);
  const [reader, read] = useState<
    | (VersionInfo & {
        id: string;
        recording?: RecordingInfo;
        title: string;
        text: string;
        autoPlay?: boolean;
        startMs?: number;
        sourceTurn?: number;
        returnTo?: string;
        offset: number;
        length: number;
      })
    | null
  >(null);

  const refresh = useCallback(() => {
    void mobileState()
      .then(set)
      .catch((e: Error) => fail(e.message));
  }, []);

  useEffect(() => {
    refresh();
    window.addEventListener("tingcue-update", refresh);
    return () => window.removeEventListener("tingcue-update", refresh);
  }, [refresh]);

  useEffect(() => {
    if (s?.phase !== "idle") {
      configure({ skipPersonal: false, temporaryRole: "" });
      keep(true);
      setDenoise(true);
    }
  }, [s?.phase]);
  useEffect(() => {
    if (s?.phase !== "active") return;
    const timer = window.setInterval(refresh, 1000);
    return () => window.clearInterval(timer);
  }, [s?.phase, refresh]);
  const meeting = s?.meetingId;
  const turn = s?.cueTurn;
  const visibleCue = page === "session" && s?.phase !== "idle" && !!s?.cue;
  useEffect(() => {
    if (!visibleCue || !meeting || !turn) return;
    const node = document.querySelector(".mobileCue .cueText");
    if (!node) return;
    let frame = 0;
    const observer = new IntersectionObserver(([entry]) => {
      cancelAnimationFrame(frame);
      if (!entry.isIntersecting) return;
      frame = requestAnimationFrame(() => {
        if (
          document.visibilityState !== "visible" ||
          document.querySelector("dialog[open]")
        )
          return;
        void native("tip.visible", { meeting, turn }).catch(() =>
          fail("usageFailed"),
        );
        observer.disconnect();
      });
    });
    const observe = () => {
      observer.disconnect();
      observer.observe(node);
    };
    observe();
    document.addEventListener("visibilitychange", observe);
    document.addEventListener("close", observe, true);
    return () => {
      cancelAnimationFrame(frame);
      observer.disconnect();
      document.removeEventListener("visibilitychange", observe);
      document.removeEventListener("close", observe, true);
    };
  }, [visibleCue, meeting, turn]);
  const ready = !!s;
  const reviews = useReviews(s, fail);
  const tasks = useTasks(ready, s?.revision, fail);
  useEffect(() => {
    if (!ready) return;
    let active = true;
    void Promise.all([native<Doc[]>("list"), native<number>("pending")])
      .then(([d, p]) => {
        if (active) {
          setDocs(d);
          setPending(p);
        }
      })
      .catch((e: Error) => fail(e.message));
    return () => {
      active = false;
    };
  }, [s?.revision, s?.phase, page, ready, s?.pinned, s?.lang]);
  useEffect(
    () => setQuoteTickets([]),
    [s?.phase, s?.revision, s?.scene, s?.topic, s?.pinned, s?.lang, s?.prepId],
  );

  useEffect(() => {
    prep(undefined);
  }, [s?.scene, s?.lang, s?.topic, s?.pinned, s?.revision]);

  useEffect(() => {
    if (
      s?.prepId !== undefined &&
      preparation?.draftId &&
      s.prepId !== preparation.draftId
    )
      prep(undefined);
  }, [s?.prepId, preparation?.draftId]);

  if (!s) {
    return (
      <div className="mobileApp mobileBoot">
        <div className="bootCard">
          <span className="appLogo">
            <Icon name="session" size={23} />
          </span>
          <h1>TingCue</h1>
          <p>{error || "正在启动 · Starting…"}</p>
        </div>
      </div>
    );
  }

  const state = s;
  const t = translator(s.ui);
  const l: PickText = (zh, en) => (s.ui === "zh" ? zh : en);
  const cmd = (method: string, args?: Record<string, unknown>) =>
    native(method, args).catch((e: Error) => {
      fail(e.message);
    });

  const prefs = (patch: Record<string, string | boolean>) => {
    set({ ...state, ...patch });
    void cmd("settings", patch);
  };

  const playbackNotice = cueNotice(s, l);
  function pendingReply(status?: string) {
    switch (status) {
      case "TRANSCRIBING":
        return l("正在转写刚才的发言…", "Transcribing the last segment…");
      case "SCREENING":
        return l(
          "正在判断这句话是否需要回应…",
          "Checking whether this needs a reply…",
        );
      case "GENERATING":
        return l("正在生成回复建议…", "Preparing a reply…");
      default:
        return s?.lines.length
          ? l("正在聆听，等待回应机会…", "Listening for a chance to respond…")
          : t("waiting");
    }
  }
  const code = error || s.notice;
  const message = Object.hasOwn(errors, code)
    ? l(...errors[code])
    : Object.hasOwn(words, code)
      ? t(code as Message)
      : code
        ? l(...errors.operationFailed)
        : "";

  async function open(
    id: string,
    offset = 0,
    length = 0,
    autoPlay = false,
    target?: {
      task?: Pick<Task, "sourceTurn" | "sourceRevision">;
      link?: PassageLink;
      returnTo?: string;
      startMs?: number;
    },
  ) {
    try {
      const d = await native<
        | (VersionInfo & {
            title: string;
            text: string;
            recording?: RecordingInfo;
          })
        | null
      >("read", {
        id,
      });
      const { task, link, returnTo } = target ?? {};
      const range = link?.citation;
      if (
        link &&
        (!d ||
          d.enabled === false ||
          (link.updated != null && d.updated !== link.updated) ||
          (range &&
            (range.offset < 0 ||
              range.length < 1 ||
              !range.passage ||
              d.text.slice(range.offset, range.offset + range.length) !==
                range.passage)))
      ) {
        if (returnTo) await open(returnTo);
        else fail("changedSource");
        return;
      }
      if (
        task?.sourceTurn != null &&
        !d?.speakers?.some(
          (turn) =>
            turn.n === task.sourceTurn &&
            turn.revision === task.sourceRevision &&
            turn.identity === "SELF",
        )
      ) {
        fail("changedTaskQuote");
        return;
      }
      // A quote can seek to a recording only when exactly one full turn matches it.
      const normalized = (text: string) =>
        text.trim().replace(/[。.!！?？]+$/u, "");
      const matches = range?.passage
        ? d?.speakers?.filter(
            (turn) => normalized(turn.text) === normalized(range.passage!),
          )
        : undefined;
      if (!d && target) {
        read(null);
        return;
      }
      if (d)
        read({
          ...d,
          id,
          offset: range?.offset ?? offset,
          length: range?.length ?? length,
          autoPlay,
          startMs: target?.startMs,
          returnTo,
          sourceTurn:
            task?.sourceTurn ??
            (matches?.length === 1 ? matches[0].n : undefined),
        });
    } catch (e) {
      fail((e as Error).message);
    }
  }

  async function prepare() {
    prep(undefined);
    setPreparing(true);
    fail("");
    try {
      const next = await native<Preparation>(
        "prepare",
        s?.personal ? { skipPersonal: personalOptions.skipPersonal } : {},
      );
      const current = await native<MobileState>("state");
      set(current);
      if (next.draftId && current.prepId !== next.draftId)
        throw new Error("stale");
      prep(next);
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setPreparing(false);
    }
  }

  async function voiceDraft(clear: boolean) {
    setRendering(true);
    fail("");
    try {
      if (clear) {
        await native("clearVoice");
        prep(undefined);
      } else {
        await native("confirmVoice", { draftId: preparation?.draftId });
      }
      refresh();
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setRendering(false);
    }
  }

  const pinnedDoc = docs.find((d) => d.id === s.pinned);
  const quotes =
    !s.prepId && !s.voiceDraftId && pinnedDoc?.enabled
      ? (pinnedDoc.voiceQuotes ?? [])
          .filter((q) => q.lang === s.lang)
          .slice(0, 2)
      : [];
  const selectedTickets = quotes
    .filter((q) => quoteTickets.includes(q.ticket))
    .map((q) => q.ticket);
  const idle = s.phase === "idle";
  const latestRecording = docs.find((d) => d.id === s.organizer?.latest);
  const reviewProps = s.organizer
    ? { s: { ...s, organizer: s.organizer }, l, fail }
    : undefined;
  const recordingOnly = idle ? localMode : !!s.recordOnly;
  const input =
    idle && s.beanPaired !== undefined ? (
      <>
        <Picker
          variant="input"
          l={l}
          label={l("收音设备", "Audio input")}
          disabled={s.testingBean}
          value={bean ? "bean" : "phone"}
          onChange={(v) => {
            setBean(v === "bean");
            fail("");
          }}
          options={[
            {
              value: "phone",
              label: l("手机麦克风", "Phone mic"),
              icon: "mic",
            },
            {
              value: "bean",
              label: l("蓝牙录音豆", "TingCue Bean"),
              icon: "audio",
              hint: s.beanReconnect
                ? l(
                    "开始后连接，短暂断线时自动重连",
                    "Connect on start and retry brief interruptions",
                  )
                : l(
                    "开始后自动连接，断开时结束会话",
                    "Connect on start and end the session on disconnect.",
                  ),
            },
          ]}
        />
        {bean && (
          <div className="beanTools">
            <button
              disabled={s.testingBean}
              type="button"
              className="beanPair"
              onClick={() => {
                fail("");
                void cmd("beanKey");
              }}
            >
              {s.beanPaired
                ? l("管理配对码", "Manage code")
                : l("输入录音豆配对码", "Enter pairing code")}
              <Icon name="right" size={15} />
            </button>
            {s.beanPaired && (
              <button
                type="button"
                disabled={s.testingBean}
                className="beanPair"
                onClick={() => {
                  fail("");
                  void cmd("testBean");
                }}
              >
                {s.testingBean
                  ? l("自检中…", "Testing…")
                  : l("连接自检", "Test link")}
              </button>
            )}
            {s.beanPaired && (
              <small>
                {l(
                  "自检只传测试音，不开启麦克风。",
                  "The link test sends a tone with the mic off.",
                )}
              </small>
            )}
          </div>
        )}
      </>
    ) : null;
  const history = s.lines.filter((line) => !roomOnly || line.role === "room");
  const output = s.lang === "zh" ? l("中文", "Chinese") : l("英文", "English");

  const replyPicker = {
    l,
    label: t("output"),
    value: s.lang,
    options: languages,
    onChange: (lang: string) => prefs({ lang }),
    hint: l(
      "只影响建议文字和播报，现场语言仍会自动识别。",
      "Changes suggestions and speech. Spoken input is still detected automatically.",
    ),
  };
  const closeReader = () =>
    reader?.returnTo ? void open(reader.returnTo, 0, 0, false, {}) : read(null);
  const originalText = reader &&
    reader.kind !== "file" &&
    reader.kind !== "markdown" && (
      <p className="readerText">
        {reader.text.slice(0, reader.offset)}
        {reader.length > 0 && (
          <mark>
            {reader.text.slice(reader.offset, reader.offset + reader.length)}
          </mark>
        )}
        {reader.text.slice(reader.offset + reader.length)}
      </p>
    );
  const tabs: { id: MobileTab; label: string }[] = [
    { id: "session", label: l("聆听", "Live") },
    { id: "tasks", label: l("待办", "Tasks") },
    { id: "library", label: t("library") },
    { id: "settings", label: l("我的", "Me") },
  ];

  return (
    <div className="mobileApp" data-phase={s.phase} data-tab={page} lang={s.ui}>
      {!(page === "settings" && s.twinCenter && s.personal && idle) && (
        <header className="mobileHead">
          <div className="mobileBrand">
            {page === "session" ? (
              <>
                <span className="appLogo">
                  <Icon name="session" size={23} />
                </span>
                <strong>TingCue</strong>
              </>
            ) : page === "prep" ? (
              <>
                <button
                  type="button"
                  aria-label={l("返回聆听", "Back to listening")}
                  className="titleBack"
                  onClick={() => nav("session")}
                >
                  <Icon name="left" />
                </button>
                <strong>{l("会前准备", "Preparation")}</strong>
              </>
            ) : (
              <strong>{tabs.find((tab) => tab.id === page)?.label}</strong>
            )}
            {!idle && (
              <button
                className="liveBadge"
                type="button"
                onClick={() => nav("session")}
              >
                <i />
                {s.recordOnly ? l("纯录音", "Recorder") : t(s.phase)}
              </button>
            )}
          </div>
          <div className="headActions">
            {page === "tasks" && (
              <button
                className="titleAdd"
                aria-label={l("添加待办", "Add task")}
                onClick={() => tasks.add()}
              >
                <Icon name="plus" size={22} />
              </button>
            )}
            {page === "session" && idle && !recordingOnly && (
              <MeetingOptions
                personalOptions={personalOptions}
                configure={(next) => {
                  if (
                    next.skipPersonal &&
                    !personalOptions.skipPersonal &&
                    (preparing || preparation || s.prepId || s.voiceDraftId)
                  ) {
                    prep(undefined);
                    void voiceDraft(true);
                  }
                  configure(next);
                }}
                current={s}
                docs={docs}
                l={l}
                save={prefs}
              />
            )}
          </div>
        </header>
      )}

      <main className="mobileMain">
        {s.preview && (
          <div className="mobileNotice" role="note">
            {l(
              "浏览器预览 · 模拟数据。无法录音、录入声纹或学习。修改仅在本页有效。",
              "Browser preview · Sample data. Recording, voice enrollment and learning are unavailable. Changes last only on this page.",
            )}
          </div>
        )}
        {message && (
          <div role="status" className="mobileNotice">
            <span>{message}</span>
            <button
              type="button"
              onClick={() => {
                fail("");
                void cmd("dismiss");
              }}
            >
              {l("关闭", "Dismiss")}
            </button>
          </div>
        )}

        {page === "session" && (
          <div className="mobileStack">
            {s.recordOnly !== undefined && idle && (
              <div
                className="docSwitch modeSwitch"
                role="group"
                aria-label={l("工作模式", "Mode")}
              >
                <button
                  aria-pressed={!localMode}
                  onClick={() => setLocalMode(false)}
                >
                  <Icon name="reply" size={17} />
                  {l("实时提示", "Live cues")}
                </button>
                <button
                  aria-pressed={localMode}
                  onClick={() => setLocalMode(true)}
                >
                  <Icon name="audio" size={17} />
                  {l("纯录音", "Record only")}
                </button>
              </div>
            )}
            {!idle && s.usingBean && s.beanManager && (
              <BeanLive l={l} phase={s.phase} />
            )}
            {!idle && s.usingBean && !s.beanManager && (
              <span role="status" className="beanState">
                <Icon name="audio" size={16} />
                {s.phase === "connecting"
                  ? l("正在连接录音豆…", "Connecting to Bean…")
                  : l("蓝牙录音豆", "TingCue Bean")}
              </span>
            )}
            {recordingOnly && input && (
              <div className="audioOptions">{input}</div>
            )}
            {recordingOnly ? (
              <section className="localRecorder">
                <div
                  className="localSymbol"
                  data-running={s.phase === "active"}
                >
                  <Icon name="audio" size={46} />
                </div>
                <h1>
                  {idle
                    ? l("准备录音", "Ready to record")
                    : s.phase === "active"
                      ? l("录音中", "Recording")
                      : s.phase === "ending"
                        ? l("正在保存录音", "Saving recording")
                        : l("正在启动", "Starting")}
                </h1>
                <output>{clockTime(idle ? 0 : s.recordingSamples / 16)}</output>
                {idle && bean && s.beanPaired && s.beanReconnect && (
                  <label className="repairOptIn">
                    <input
                      type="checkbox"
                      checked={repair}
                      disabled={s.testingBean}
                      onChange={(e) => allowRepair(e.target.checked)}
                    />
                    <span>
                      <strong>
                        {l(
                          "本次允许断线补传（实验）",
                          "Recover brief gaps this time (beta)",
                        )}
                      </strong>
                      {l(
                        "需新版固件。断线后录音豆可能继续收音最多 4 秒，离线时点结束也无法立即关麦。",
                        "Requires recovery firmware. If disconnected, the mic may remain on for up to 4 seconds, even if you tap Stop.",
                      )}
                    </span>
                  </label>
                )}
                <p>
                  {s.organizer?.auto
                    ? l(
                        "录音中不播报。结束后自动发送给 DeepSeek 整理，按量计费。",
                        "No live cues. On completion, audio is sent to DeepSeek for paid processing.",
                      )
                    : l(
                        "仅保存在本机，不上传、不转写、不播报。",
                        "Saved on device. No upload, transcription or spoken cues.",
                      )}
                </p>
                <small>
                  {s.organizer
                    ? l(
                        "在「知识库 → 会议记录」可回放和整理",
                        "Replay and organize in Library → Meetings.",
                      )
                    : l(
                        "结束后可在「知识库 → 会议记录」回放",
                        "Play it back in Library → Meetings.",
                      )}
                </small>
                <button
                  type="button"
                  className={"stagePrimary" + (idle ? "" : " isStop")}
                  disabled={
                    s.preview ||
                    s.phase === "ending" ||
                    (idle && (s.testingBean || (bean && !s.beanPaired)))
                  }
                  onClick={() => {
                    fail("");
                    allowRepair(false);
                    void cmd(
                      idle ? "start" : "stop",
                      idle
                        ? {
                            recordOnly: true,
                            ...(bean ? { bean: true } : {}),
                            ...(bean && repair && s.beanReconnect
                              ? { repair: true }
                              : {}),
                          }
                        : undefined,
                    );
                  }}
                >
                  <Icon name={idle ? "mic" : "stop"} size={21} />
                  {idle
                    ? l("开始录音", "Start recording")
                    : s.phase === "ending"
                      ? l("保存中…", "Saving…")
                      : l("结束录音", "Stop recording")}
                </button>
                {idle && reviewProps && <ReviewDefaults {...reviewProps} />}
                {idle && reviewProps && reviews && latestRecording && (
                  <RecordingAction
                    {...reviewProps}
                    jobs={reviews}
                    key={latestRecording.id}
                    id={latestRecording.id}
                    title={latestRecording.title}
                    ms={latestRecording.audioMs ?? 0}
                    open={open}
                  />
                )}
              </section>
            ) : (
              <section className={`mobileCue phase-${s.phase}`}>
                {idle ? (
                  <div className="readyIntro">
                    <SoundOrb />
                    <h1>{l("准备聆听", "Ready to listen")}</h1>
                    <p className="sessionSummary">
                      {[s.topic, pinnedDoc?.title]
                        .filter(Boolean)
                        .join(" · ") ||
                        l(
                          "听懂现场对话，适时给你回答建议",
                          "Get spoken suggestions when it’s time to reply.",
                        )}
                    </p>
                  </div>
                ) : (
                  <div className="sessionCaption">
                    <span>{s.topic || t(s.scene)}</span>
                    <span>
                      <Icon name="phones" size={16} />
                      {output}
                      {l("播报", " voice")}
                    </span>
                  </div>
                )}
                {s.phase === "active" && s.listening && (
                  <div
                    className="listeningStatus"
                    data-voice={s.listening === "SPEECH"}
                  >
                    <Icon name="session" size={18} />
                    <span
                      data-warn={[
                        "NO_FRAMES",
                        "BEHIND",
                        "ZERO",
                        "FAINT",
                      ].includes(s.listening)}
                    >
                      {listeningStatus(s, l)}
                    </span>
                  </div>
                )}
                {s.phase === "ending" && (
                  <p className="cuePlaceholder" role="status">
                    {l(
                      "正在结束聆听并保存转写，请稍候…",
                      "Finishing the session and saving the transcript…",
                    )}
                  </p>
                )}
                {!idle && s.phase !== "ending" && (
                  <div className="cueBox">
                    <Ribbon />
                    <div className="cueMeta">
                      <strong>
                        <Icon name="reply" />
                        {s.cue &&
                        s.turnStatus &&
                        !["PLAYED", "PLAYING", "SYNTHESIZING"].includes(
                          s.turnStatus,
                        )
                          ? l("上一条建议", "Previous suggestion")
                          : l("建议这样回", "Suggested reply")}
                      </strong>
                    </div>
                    <p
                      className={s.cue ? "cueText" : "cuePlaceholder"}
                      aria-live="polite"
                    >
                      {s.cue ||
                        (s.phase === "active"
                          ? pendingReply(s.turnStatus)
                          : t("waiting"))}
                    </p>
                    {playbackNotice && (
                      <div className="cueNotice" role="status">
                        <Icon name="info" size={15} />
                        <span>{playbackNotice}</span>
                      </div>
                    )}
                    {s.refs.length > 0 && (
                      <div className="cueRefs">
                        {s.refs.map((r) => (
                          <button
                            type="button"
                            key={r.id + r.offset}
                            className="refPill"
                            onClick={() =>
                              void open(r.id, r.offset, r.text.length, false, {
                                link: liveLink(r),
                              })
                            }
                          >
                            <Icon name="doc" size={15} />
                            {r.citation
                              ? l("引用", "Cited")
                              : l("参考", "Input")}{" "}
                            · {r.title} · {l("第", "p.")}
                            {r.page}
                            {l("页", "")}
                          </button>
                        ))}
                      </div>
                    )}
                  </div>
                )}

                {idle ? (
                  <div className="audioOptions">
                    <Picker
                      variant="scene"
                      l={l}
                      label={t("scene")}
                      options={sceneOptions(s.ui)}
                      value={s.scene}
                      onChange={(scene) => prefs({ scene })}
                    />
                    <Picker
                      {...replyPicker}
                      variant="output"
                      caption={output}
                    />
                    {input}
                    <label className="optionRow">
                      <Icon name="audio" />
                      {l("保留本场录音", "Save this meeting’s audio")}
                      <input
                        type="checkbox"
                        checked={keepAudio}
                        onChange={(e) => keep(e.target.checked)}
                      />
                    </label>
                    <label className="optionRow">
                      <Icon name="filter" />
                      {l("AI 降噪", "AI denoising")}
                      <input
                        type="checkbox"
                        checked={denoise}
                        onChange={(e) => setDenoise(e.target.checked)}
                      />
                    </label>
                  </div>
                ) : (
                  s.recording !== "off" && (
                    <small>
                      {s.recording === "interrupted"
                        ? l("录音已中断", "Recording interrupted")
                        : l("保存本场录音", "Saving audio")}{" "}
                      · {clockTime(s.recordingSamples / 16)}
                    </small>
                  )
                )}
                {idle && (
                  <button
                    type="button"
                    className="prepShortcut"
                    onClick={() => nav("prep")}
                  >
                    <span>
                      <Icon name="prep" />
                    </span>
                    <strong>{l("会前准备", "Prepare")}</strong>
                    <small>
                      {s.voiceDraftId
                        ? l("语音已就绪", "Audio ready")
                        : l("开场白与模拟问答", "Opening & Q&A")}
                    </small>
                    <Icon name="right" size={16} />
                  </button>
                )}
                {s.phase === "idle" && quotes.length > 0 && (
                  <fieldset className="pinnedAudio">
                    <legend>
                      {l(
                        "提前准备本场要播报的原句",
                        "Prepare pinned audio for this meeting",
                      )}
                    </legend>
                    {quotes.map((quote) => (
                      <label key={quote.ticket} className="keepAudio">
                        <input
                          type="checkbox"
                          checked={quoteTickets.includes(quote.ticket)}
                          onChange={(e) => {
                            const enabled = e.currentTarget.checked;
                            setQuoteTickets((old) =>
                              enabled
                                ? [...old, quote.ticket]
                                : old.filter((v) => v !== quote.ticket),
                            );
                          }}
                        />
                        <span>{quote.text}</span>
                      </label>
                    ))}
                    <small>
                      {l(
                        "开始聆听时，所选原句会发给 DeepSeek 生成语音，每条即使没用到也可能计费。",
                        "Selected lines are sent to DeepSeek in parallel at start. Each may cost extra even if unused.",
                      )}
                    </small>
                  </fieldset>
                )}
                {s.phase === "active" && s.quoteStatus && (
                  <small>
                    {s.quoteStatus === "READY"
                      ? (s.quoteReady ?? 0) < (s.quoteRequested ?? 0)
                        ? l(
                            "部分置顶语音已就绪，其余现场生成",
                            "Some audio is ready. Other replies will be generated live.",
                          )
                        : l("置顶原句已就绪", "Pinned audio ready")
                      : s.quoteStatus === "IDLE"
                        ? s.quoteReady && s.quoteRequested
                          ? l("置顶语音已就绪", "Pinned clips ready") +
                            " " +
                            s.quoteReady +
                            "/" +
                            s.quoteRequested
                          : l("正在合成置顶原句", "Preparing pinned audio")
                        : l(
                            "置顶语音不可用，继续现场生成",
                            "Pinned audio unavailable. Live replies remain on.",
                          )}
                  </small>
                )}
                {idle && (
                  <small className="cloudHint">
                    {keepAudio
                      ? l(
                          "录音含环境声，保存在本机。",
                          "Audio including background sound is saved locally. ",
                        )
                      : l(
                          "本场不保存录音。",
                          "Audio saving is off for this meeting. ",
                        )}
                    {l(
                      "即使不保存录音，人声也会上传至 DeepSeek 转写，按量计费。",
                      "DeepSeek transcribes speech for a fee even when recording is off.",
                    )}
                    {denoise &&
                      l(
                        "降噪无法隔离旁人说话。",
                        " Denoising does not isolate speakers.",
                      )}
                    {l(
                      "耳机断开后可能外放。",
                      " Audio may play aloud if headphones disconnect.",
                    )}
                  </small>
                )}
                <div className="stageControls">
                  <button
                    type="button"
                    className={`stagePrimary ${s.phase === "active" ? "isStop" : ""}`}
                    disabled={
                      s.preview ||
                      s.phase === "ending" ||
                      (idle && (s.testingBean || (bean && !s.beanPaired)))
                    }
                    onClick={() =>
                      void cmd(
                        s.phase === "idle" ? "start" : "stop",
                        s.phase === "idle"
                          ? {
                              ...(s.personal ? personalOptions : {}),
                              ...(bean ? { bean: true } : {}),
                              keepAudio,
                              denoise,
                              quoteTickets: selectedTickets.length
                                ? selectedTickets
                                : undefined,
                            }
                          : undefined,
                      )
                    }
                  >
                    <Icon name={idle ? "mic" : "stop"} size={21} />
                    {t(
                      s.phase === "idle"
                        ? "start"
                        : s.phase === "connecting"
                          ? "cancel"
                          : s.phase === "active"
                            ? "stop"
                            : "ending",
                    )}
                  </button>
                  {s.phase === "idle" && (
                    <button
                      type="button"
                      className="stageSecondary"
                      disabled={s.preview}
                      onClick={() => {
                        fail("");
                        void cmd("previewVoice");
                      }}
                    >
                      <Icon name="phones" size={19} />
                      {l("试听播报", "Preview voice")}
                    </button>
                  )}
                </div>
              </section>
            )}

            {!recordingOnly && (!idle || s.lines.length > 0 || s.cue) && (
              <section className="mobileCard transcriptCard">
                {idle && s.cue && (
                  <details className="previousReply">
                    <summary>
                      {l("上一场的最后一条建议", "Last suggestion")}
                    </summary>
                    <p>{s.cue}</p>
                    {s.refs.map((r) => (
                      <button
                        type="button"
                        className="refPill"
                        key={r.id + r.offset}
                        onClick={() =>
                          void open(r.id, r.offset, r.text.length, false, {
                            link: liveLink(r),
                          })
                        }
                      >
                        {r.citation ? l("引用", "Cited") : l("参考", "Input")} ·{" "}
                        {r.title} · {r.page}
                      </button>
                    ))}
                  </details>
                )}
                <div className="cardHead">
                  <h2>
                    {idle
                      ? l("上一场转写", "Last transcript")
                      : t("transcript")}{" "}
                    <span className="countBadge">
                      {s.historyTrimmed ? l("最近 ", "Last ") : ""}
                      {history.length}
                    </span>
                  </h2>
                  <button
                    className="historyToggle"
                    type="button"
                    onClick={() => {
                      setRoomOnly(!roomOnly);
                      showLines(20);
                    }}
                  >
                    {roomOnly
                      ? l("显示全部", "Show all")
                      : l("只看现场", "Room only")}
                  </button>
                </div>
                {s.historyTrimmed && s.meetingId && (
                  <SavedTurns
                    key={s.meetingId + ":" + s.revision}
                    meeting={s.meetingId}
                    l={l}
                  />
                )}
                <div className="transcriptStream">
                  {history
                    .slice(-visibleLines)
                    .reverse()
                    .map((v, i) => (
                      <div key={i} className={`bubbleRow role-${v.role}`}>
                        <div className="bubbleMeta">
                          <span>{t(v.role)}</span>
                          {(v.asr === "partial" || v.asr === "overlap") && (
                            <span className={`asrTag asr-${v.asr}`}>
                              {v.asr === "partial"
                                ? l(
                                    "可能缺字 · 仅本场显示",
                                    "May be incomplete · Session only",
                                  )
                                : l(
                                    "多人重叠 · 仅本场显示",
                                    "Overlapping speech · Session only",
                                  )}
                            </span>
                          )}
                        </div>
                        <p className="bubbleText">{v.text}</p>
                      </div>
                    ))}
                  {history.length > visibleLines && (
                    <button
                      type="button"
                      onClick={() => showLines((n) => n + 20)}
                    >
                      {l("查看更早发言", "Show earlier turns")}
                    </button>
                  )}
                  {!history.length && (
                    <p className="emptyText">{t("emptyFeed")}</p>
                  )}
                </div>
              </section>
            )}
          </div>
        )}

        {page === "prep" && (
          <div className="mobileStack">
            <section className="mobileCard prepHero">
              <div className="paperArt" aria-hidden="true">
                <Ribbon />
                <Icon name="prep" size={52} />
              </div>
              <h2>{l("从笔记生成发言稿", "Draft from your notes")}</h2>
              <p className="cardDesc">
                {l(
                  "基于选中或召回的历史笔记，提前生成开场白与可能遇到的追问。",
                  "Draft an opening and likely follow-ups from your selected or recalled notes.",
                )}
              </p>
              <button
                type="button"
                className="darkBtn fullWidth"
                disabled={preparing || rendering || s.phase !== "idle"}
                onClick={() => void prepare()}
              >
                {preparing
                  ? l("正在准备…", "Preparing…")
                  : l("根据笔记准备发言", "Prepare from notes")}
              </button>
            </section>

            {s.voiceDraftId && (
              <section className="mobileCard">
                <p role="status">
                  {l("两条备稿语音已就绪", "Both replies are ready")}
                </p>
                {s.phase === "idle" && (
                  <button
                    className="segmentBtn"
                    type="button"
                    disabled={rendering}
                    onClick={() => void voiceDraft(true)}
                  >
                    {l("清除备稿语音", "Clear prepared audio")}
                  </button>
                )}
              </section>
            )}
            {preparation ? (
              <div className="mobileStack">
                <section className="mobileCard">
                  <span className="sectionTag">{t("opening")}</span>
                  <p className="prepText">{preparation.opening.text}</p>
                  <details className="quoteDetails">
                    <summary>
                      {preparation.sources[preparation.opening.source - 1]
                        ?.title ?? l("原文出处", "Source")}
                    </summary>
                    <blockquote>{preparation.opening.quote}</blockquote>
                  </details>
                </section>

                {preparation.questions.map((v, i) => (
                  <section key={i} className="mobileCard">
                    <span className="sectionTag neutral">Q{i + 1}</span>
                    <p className="prepText">{v.text}</p>
                    {v.answer && (
                      <p>
                        <strong>{l("建议回答", "Suggested reply")}</strong> ·{" "}
                        {v.answer}
                      </p>
                    )}
                    <details className="quoteDetails">
                      <summary>
                        {preparation.sources[v.source - 1]?.title ??
                          l("原文出处", "Source")}
                      </summary>
                      <blockquote>{v.quote}</blockquote>
                    </details>
                  </section>
                ))}
                {preparation.draftId &&
                  !s.voiceDraftId &&
                  s.phase === "idle" && (
                    <section className="mobileCard">
                      <p className="cardDesc">
                        {l(
                          "请先核对两条回答及出处。确认后将这两句发给 DeepSeek 合成语音，可能产生费用。只在下一场会议中回答和来源都匹配时使用，结束后清除。",
                          "Review both replies and sources. Confirmation sends both lines to DeepSeek for speech synthesis and may incur charges. Audio is reused only for matching answers and sources in the next session, then cleared.",
                        )}
                      </p>
                      <button
                        type="button"
                        className="darkBtn fullWidth"
                        disabled={rendering}
                        onClick={() => void voiceDraft(false)}
                      >
                        {rendering
                          ? l("正在合成…", "Preparing audio…")
                          : l(
                              "确认并预合成两条回答",
                              "Confirm and prepare both replies",
                            )}
                      </button>
                    </section>
                  )}
              </div>
            ) : (
              <div className="mobileCard prepSource">
                <Icon name="library" size={22} />
                <div>
                  <strong>
                    {pinnedDoc?.title ||
                      l("自动检索知识库", "Auto-search library")}
                  </strong>
                  <p className="emptyText">
                    {l(
                      "备稿会标注引用的原文，方便你核对。",
                      "Check the source passages alongside your draft.",
                    )}
                  </p>
                </div>
                <button type="button" onClick={() => nav("library")}>
                  {l("选资料", "Choose")}
                </button>
              </div>
            )}
          </div>
        )}

        {page === "tasks" && (
          <TasksPage
            store={tasks}
            l={l}
            docs={docs}
            open={(item) =>
              void open(item.meeting, 0, 0, false, { task: item })
            }
          />
        )}
        {page === "library" && (
          <>
            {s.deliveryLab && (
              <Suspense fallback={null}>
                <ExperienceLibrary
                  l={l}
                  revision={s.revision}
                  open={(proof) =>
                    "quote" in proof
                      ? void open(proof.doc, 0, 0, false, {
                          link: {
                            id: proof.doc,
                            updated: proof.version,
                            citation: {
                              offset: proof.offset,
                              length: proof.quote.length,
                              passage: proof.quote,
                            },
                          },
                        })
                      : void open(proof.doc, 0, 0, false, {
                          link: { id: proof.doc, updated: proof.version },
                          task:
                            proof.identity && proof.identity !== "SELF"
                              ? undefined
                              : {
                                  sourceTurn: proof.n,
                                  sourceRevision: proof.revision,
                                },
                        })
                  }
                />
              </Suspense>
            )}
            <MobileLibrary
              memoryContract={s.memoryContract}
              memoryEpoch={s.memoryEpoch}
              revision={s.revision}
              jobs={reviews}
              sourceDeletion={!!s.sourceDeletion}
              hub={!!s.knowledgeHub}
              imageImport={!!s.imageImport}
              cloudOcr={!!s.cloudOcr}
              scan={s.scan}
              hasKey={s.key}
              tasks={tasks.items}
              docs={docs}
              pinnedId={s.pinned}
              working={s.working}
              pending={pending}
              l={l}
              fail={fail}
              open={open}
              select={(id) => {
                prefs({ pinned: s.pinned === id ? "" : id });
                if (s.pinned !== id) nav("session");
              }}
              idle={s.phase === "idle"}
            />
          </>
        )}

        {page === "settings" && (
          <MePage
            beanFeedback={code?.startsWith("bean") ? message : ""}
            openStudySource={(quote) =>
              void open(quote.doc, 0, 0, false, {
                link: { id: quote.doc, updated: quote.version },
                task: { sourceTurn: quote.n, sourceRevision: quote.revision },
              })
            }
            s={s}
            l={l}
            fail={fail}
            prefs={prefs}
            stylePanel={
              <section className="mobileCard settingsGroup">
                <h2>{t("speakingPreferences")}</h2>
                {s.hermes && (
                  <>
                    <PersonalCheck
                      l={l}
                      className="optionRow hermesToggle"
                      checked={!!s.styleOptIn}
                      disabled={(!s.key || s.phase !== "idle") && !s.styleOptIn}
                      change={(styleOptIn) => prefs({ styleOptIn })}
                      label={l(
                        "会后学习我的表达习惯",
                        "Learn my speaking style after meetings",
                      )}
                    />
                    <small className="fieldHint">
                      {l(
                        "在会议详情中核对发言人后，可将你谈及表达习惯的原句发给 DeepSeek 分析，可能计费。确认后才会用于回复。关闭会清除待分析和待确认的内容。",
                        "Only your verified style statements go to DeepSeek. Charges may apply. Confirm a speaker in meeting details to request analysis. Review before applying. Turning this off clears the queue and drafts.",
                      )}
                    </small>
                  </>
                )}
                <Styles
                  key={String(!!s.styleOptIn)}
                  cue={s.phase === "idle" ? s.cue : ""}
                  ui={s.ui}
                  l={l}
                  fail={fail}
                  currentScene={s.scene}
                  outputLang={s.lang}
                  optedIn={!!s.styleOptIn}
                  review={!!s.styleReview}
                  revision={s.revision}
                />
              </section>
            }
            modelPanel={
              <section className="mobileCard settingsGroup">
                <h2>{l("语音与模型服务", "Speech & Model")}</h2>
                <fieldset disabled={s.preview || s.phase !== "idle"}>
                  <div className="fieldBlock">
                    <span className="fieldLabel">
                      {l(
                        "DeepSeek 转写、回复与播报",
                        "DeepSeek transcription, replies and speech",
                      )}
                    </span>
                    <small className="fieldHint">
                      {l(
                        "每段人声会在筛选前上传给 DeepSeek。停顿后分段转写，通过筛选后显示。建议和试听文字也会发给 DeepSeek 合成语音。共用一把密钥，按量计费。",
                        "Speech segments are sent to DeepSeek before filtering. Text appears after a pause and relevance check. Cues and previews are sent for speech synthesis. One key, metered usage.",
                      )}
                    </small>
                  </div>

                  <div className="keyRow">
                    <div>
                      <span className="fieldLabel">
                        {l("模型服务", "Model provider")}
                      </span>
                      <small className="fieldHint">
                        DeepSeek ·{" "}
                        {s.key
                          ? l("已配置密钥", "Configured")
                          : l("未配置", "Not set")}
                      </small>
                    </div>
                    <button
                      type="button"
                      className={`keyButton ${s.key ? "" : "needsKey"}`}
                      onClick={() => void cmd("key")}
                    >
                      {s.key
                        ? l("更改密钥", "Change key")
                        : l("配置 API Key", "Set API key")}
                    </button>
                  </div>
                </fieldset>
              </section>
            }
            privacy={
              <p className="privacyNote">
                {l(
                  "默认在本机保存每场原音，可在开始前关闭。降噪只作用于转写，可能削弱轻声，金额复核或降噪失败时会上传原音。候选转写和会议上下文会发给 DeepSeek 筛选，生成提示时还会使用表达偏好。通过筛选的转写和笔记保存在本机。",
                  "Each meeting defaults to saving audio locally. Turn this off before starting if needed. Denoising only affects transcription and may attenuate quiet speech. Amount checks and fallback use original audio. Candidate transcripts and meeting context go to DeepSeek for filtering. Cues also use speaking preferences. Accepted transcripts and notes stay on this device.",
                )}
              </p>
            }
          />
        )}
      </main>
      {s.scan && "ticket" in s.scan && (
        <Sheet
          title={
            s.scan.mediaSeconds
              ? l("转写音视频？", "Transcribe audio?")
              : l("识别扫描页？", "Recognize scanned pages?")
          }
          back={l("取消", "Cancel")}
          variant="imageSheet"
          close={() => void cmd("import.cancel")}
        >
          <p>
            {s.scan.mediaSeconds
              ? l(
                  "时长约 " +
                    clockTime(s.scan.mediaSeconds) +
                    "，分 " +
                    s.scan.total +
                    " 段转写。",
                  "Duration ~" +
                    clockTime(s.scan.mediaSeconds) +
                    " · " +
                    s.scan.total +
                    " segments.",
                )
              : l("需要识别的页码", "Pages for OCR") +
                " · " +
                s.scan.pages.join(", ")}
          </p>
          {s.key ? (
            <>
              <small>
                {s.scan.mediaSeconds
                  ? l(
                      "仅将音轨分段发给 DeepSeek 转写，按量计费。画面不上传。本机只保存带时间戳的转写，取消后已发送部分仍可能收费。",
                      "Only audio is sent to DeepSeek for paid transcription. Video frames stay local. Only timestamped text is saved. Sent segments may be billed even if cancelled.",
                    )
                  : l(
                      "仅将以上页面的整页图片逐页发给 DeepSeek OCR。其余页面留在本机。按页计费，停止后已发送的页面仍可能收费。",
                      "Only full images of the listed pages go to DeepSeek OCR. Other pages stay on device. Sent pages may be billed even if you stop.",
                    )}
              </small>
              <button
                className="stagePrimary"
                onClick={() => {
                  const scan = s.scan;
                  if (scan && "ticket" in scan)
                    void cmd("import.confirm", {
                      ticket: scan.ticket,
                      confirmed: true,
                    });
                }}
              >
                {s.scan.mediaSeconds
                  ? l("发送并转写", "Send and transcribe")
                  : l(
                      "发送并识别 " + s.scan.pages.length + " 页",
                      "Send for OCR · " + s.scan.pages.length + " page(s)",
                    )}
              </button>
            </>
          ) : (
            <small>{l(...errors.noKey)}</small>
          )}
          <button
            className="stageSecondary"
            onClick={() => void cmd("import.cancel")}
          >
            {l("取消导入", "Cancel import")}
          </button>
        </Sheet>
      )}

      <nav className="mobileTabBar" aria-label={l("主导航", "Main navigation")}>
        {tabs.map((tb) => (
          <button
            type="button"
            key={tb.id}
            className="mobileTabBtn"
            aria-current={
              tb.id === (page === "prep" ? "session" : page)
                ? "page"
                : undefined
            }
            onClick={() => nav(tb.id)}
          >
            <Icon name={tb.id === "settings" ? "person" : tb.id} size={23} />
            <span>{tb.label}</span>
          </button>
        ))}
      </nav>

      {reader &&
        (reader.kind === "file" || reader.kind === "markdown" ? (
          <Suspense fallback={null}>
            <DocumentReader
              key={reader.id}
              file={reader}
              idle={idle}
              replay={
                idle &&
                reviews?.some(
                  (j) =>
                    j.doc === reader.id &&
                    docs.some((d) => d.id === j.id && d.audioMs),
                )
                  ? (startMs) =>
                      void open(reader.id.slice(4), 0, 0, true, { startMs })
                  : undefined
              }
              hasKey={!!s.key}
              canExtract={!!s.fileInsights}
              l={l}
              close={closeReader}
              refresh={() => open(reader.id)}
              fail={fail}
            />
          </Suspense>
        ) : (
          <Sheet
            key={reader.id}
            title={reader.title}
            close={closeReader}
            variant="reader"
            back={l("返回", "Back")}
          >
            <div className="recordingReader">
              {reader.recording && (
                <RecordingPanel
                  key={reader.id}
                  id={reader.id}
                  ref={recordingPlayer}
                  audio={reader.recording}
                  autoPlay={reader.autoPlay}
                  startMs={reader.startMs}
                  en={s.ui === "en"}
                  idle={idle}
                  fail={fail}
                  deleted={() => void open(reader.id)}
                />
              )}
              {reviewProps && reviews && reader.recording && (
                <RecordingAction
                  {...reviewProps}
                  jobs={reviews}
                  id={reader.id}
                  title={reader.title}
                  ms={
                    reader.recording.status === "deleted"
                      ? 0
                      : reader.recording.samples / 16
                  }
                  interrupted={reader.recording.status === "interrupted"}
                  open={(id) =>
                    void open(id, 0, 0, false, { returnTo: reader.id })
                  }
                  replay={(ms) => recordingPlayer.current?.playAt(ms)}
                />
              )}
              {!!reader.tipInputs?.length && (
                <TipSources
                  entries={reader.tipInputs}
                  l={l}
                  open={(link) =>
                    void open(link.id, 0, 0, false, {
                      link,
                      returnTo: reader.id,
                    })
                  }
                />
              )}
              {!!reader.speakers?.length && (
                <TurnReview
                  meeting={reader.id}
                  turns={reader.speakers}
                  sourceTurn={reader.sourceTurn}
                  replay={
                    idle &&
                    reader.recording &&
                    reader.recording.status !== "deleted"
                      ? reader.recording.turns.find(
                          (t) =>
                            t.n === reader.sourceTurn &&
                            t.start >= 0 &&
                            t.start < reader.recording!.samples,
                        )
                      : undefined
                  }
                  playAt={(ms) => recordingPlayer.current?.playAt(ms)}
                  l={l}
                  deliveryLab={s.deliveryLab}
                  learningLab={s.learningLab && idle}
                  canLearn={!!s.styleOptIn && s.key && idle}
                  paused={!!reader.personalPaused}
                  refresh={() => open(reader.id)}
                />
              )}
              {reader.kind === "meeting" && (
                <h3 className="detailTitle">
                  <Icon name="reply" size={17} />
                  {l("会议摘要", "Summary")}
                </h3>
              )}
              {reader.kind === "image" &&
                s.imageRefine &&
                reader.updated != null && (
                  <RefineImage
                    key={"refine-" + reader.id + "-" + reader.updated}
                    source={{
                      id: reader.id,
                      updated: reader.updated,
                      project: reader.project,
                      enabled: reader.enabled,
                    }}
                    l={l}
                    idle={idle}
                    hasKey={!!s.key}
                    refresh={() => open(reader.id)}
                  />
                )}
              {originalText}

              {(reader.kind === "meeting" || reader.recording) && (
                <section className="relatedTasks">
                  <div className="relatedHead">
                    <h3 className="detailTitle">
                      <Icon name="tasks" size={17} />
                      {l("关联待办", "Tasks")}
                    </h3>
                    <button onClick={() => tasks.add(reader.id)}>
                      <Icon name="plus" size={15} />
                      {l("添加待办", "Add task")}
                    </button>
                  </div>
                  {tasks.items
                    .filter((item) => item.meeting === reader.id)
                    .map((item) => (
                      <TaskRow key={item.id} item={item} store={tasks} l={l} />
                    ))}
                </section>
              )}
              <SourceHistory
                key={reader.id + "-" + reader.updated}
                source={
                  reader.recording?.turns.length &&
                  reader.transcript?.length === reader.recording.turns.length &&
                  reader.recording.turns.every(
                    (turn, i) => turn.text === reader.transcript?.[i],
                  )
                    ? { ...reader, transcript: undefined }
                    : reader
                }
                l={l}
                refresh={() => open(reader.id)}
                fail={fail}
              />
            </div>
          </Sheet>
        ))}
      {tasks.editor && <TaskEditor store={tasks} docs={docs} l={l} />}
    </div>
  );
}

function MeetingOptions({
  personalOptions,
  configure,
  current,
  docs,
  l,
  save,
}: {
  personalOptions: { skipPersonal: boolean; temporaryRole: string };
  configure: (options: {
    skipPersonal: boolean;
    temporaryRole: string;
  }) => void;
  current: MobileState;
  docs: Doc[];
  l: PickText;
  save: (v: { pinned: string; topic: string }) => void;
}) {
  const [open, show] = useState(false);
  const [options, update] = useState(personalOptions);
  const [canUse, allow] = useState(false);
  const [topic, setTopic] = useState(current.topic);
  const [pinned, setPinned] = useState(current.pinned);
  const t = translator(current.ui);
  const label = l("会话选项", "Session options");
  const missing =
    !!pinned &&
    !docs.some(
      (d) => d.id === pinned && d.enabled !== false && d.kind !== "recording",
    );
  return (
    <>
      <button
        type="button"
        className="pinnedPill"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          update(personalOptions);
          if (current.personal)
            void native<{ flags: { profile?: boolean; paused?: boolean } }>(
              "personal.get",
            )
              .then((p) => allow(!!p.flags.profile && !p.flags.paused))
              .catch(() => allow(false));
          setTopic(current.topic);
          setPinned(current.pinned);
          show(true);
        }}
      >
        <Icon name={current.pinned ? "pin" : "settings"} size={16} />
        {label}
      </button>
      {open && (
        <Sheet
          title={label}
          hint={l(
            "填写主题或选择资料，帮助 AI 理解这场对话。",
            "Add context to guide suggestions for your conversation.",
          )}
          back={l("关闭", "Close")}
          close={() => show(false)}
        >
          <label className="fieldBlock">
            <span className="fieldLabel">{t("topic")}</span>
            <input
              maxLength={100}
              value={topic}
              placeholder={t("topicHint")}
              onChange={(e) => setTopic(e.target.value)}
            />
          </label>

          <Picker
            l={l}
            label={t("reference")}
            value={pinned}
            onChange={setPinned}

            options={[
              {
                value: "",
                label: l("按问题自动检索", "Search by question"),
                icon: "search",
                hint: l(
                  "从知识库查找相关内容",
                  "Find relevant content in your library",
                ),
              },
              ...docs
                .filter((d) => d.kind !== "recording" && d.enabled !== false)
                .map((d) => ({
                  value: d.id,
                  label: d.title,
                  hint: d.project || d.excerpt.slice(0, 85),
                })),
            ]}
          />

          {current.personal && (
            <>
              <PersonalCheck
                l={l}
                checked={options.skipPersonal}
                change={(skipPersonal) => update({ ...options, skipPersonal })}
                label={l(
                  "本场不使用个人资料及偏好",
                  "Skip personal context this time",
                )}
              />
              {canUse && !options.skipPersonal && (
                <label className="meInput">
                  {l("本场临时角色（选填）", "Temporary role (optional)")}
                  <input
                    maxLength={120}
                    value={options.temporaryRole}
                    onChange={(e) =>
                      update({ ...options, temporaryRole: e.target.value })
                    }
                  />
                  <small>
                    {l(
                      "仅本场发送至 DeepSeek，替代档案中的角色。",
                      "Sent to DeepSeek instead of your usual role for this session.",
                    )}
                  </small>
                </label>
              )}
            </>
          )}
          {missing && (
            <small role="status">
              {l(
                "资料已不可用，请重新选择。",
                "This source is unavailable. Choose another.",
              )}
            </small>
          )}
          <div className="sheetActions">
            <button type="button" onClick={() => show(false)}>
              {l("取消", "Cancel")}
            </button>
            <button
              type="button"
              disabled={missing}
              className="applyMeeting"
              onClick={() => {
                configure(options);
                if (pinned !== current.pinned || topic.trim() !== current.topic)
                  save({ topic: topic.trim(), pinned });
                show(false);
              }}
            >
              {l("完成", "Done")}
            </button>
          </div>
        </Sheet>
      )}
    </>
  );
}

interface StyleSource {
  title: string;
  sample: string;
}
interface StyleConflict {
  uid: string;
  revision: number;
  text: string;
}
interface Candidate {
  reviewKey?: string;
  project?: string;
  sources?: StyleSource[];
  id: string;
  title: string;
  text: string;
  sample?: string;
  origin?: string;
  scene?: StyleRule["scene"];
  lang?: StyleRule["lang"];
}

interface StyleRule {
  project?: string;
  sources?: StyleSource[];
  uid?: string;
  revision?: number;
  derived?: boolean;
  active?: boolean;
  text: string;
  scene: MobileState["scene"] | "";
  lang: MobileState["lang"] | "";
}

function StyleSources({ sources, l }: { sources: StyleSource[]; l: PickText }) {
  return (
    <details className="memoryEvidence">
      <summary>
        {l("核对转写原句", "Check original transcript")} · {sources.length}
      </summary>
      {sources.map((v, i) => (
        <blockquote key={i}>
          <small>{v.title}</small>
          <p>{v.sample}</p>
        </blockquote>
      ))}
    </details>
  );
}

function Styles({
  review,
  currentScene,
  outputLang,
  optedIn,
  revision,
  cue,
  ui,
  l,
  fail,
}: {
  review: boolean;
  currentScene: MobileState["scene"];
  outputLang: MobileState["lang"];
  optedIn: boolean;
  revision: number;
  cue: string;
  ui: "en" | "zh";
  l: PickText;
  fail: (v: string) => void;
}) {
  const [items, setItems] = useState<StyleRule[]>([]);
  const [scene, setScene] = useState<StyleRule["scene"]>("");
  const [lang, setLang] = useState<StyleRule["lang"]>("");
  function scope(rule?: StyleRule) {
    setScene(rule?.scene ?? "");
    setLang(rule?.lang ?? "");
  }
  const [candidates, setCandidates] = useState<Candidate[]>([]);
  const [selected, setSelected] = useState("");
  const [reviewKey, chooseReview] = useState<string>();
  const [editing, setEditing] = useState<StyleRule>();
  const [conflicts, setConflicts] = useState<StyleConflict[]>([]);
  const [message, setMessage] = useState("");
  const report = (code: string) =>
    setMessage(
      code === "CONFLICT"
        ? l(
            "同一范围有冲突的偏好，请先暂停原项或调整范围。",
            "Pause the conflicting preference first, or change its scope.",
          )
        : l(
            ...(errors[code === "STALE" ? "stale" : code] ??
              errors.operationFailed),
          ),
    );

  useEffect(() => {
    let current = true;
    if (!optedIn) {
      setCandidates([]);
      return;
    }
    void native<Candidate[]>("candidates")
      .then((v) => {
        if (current) setCandidates(v);
      })
      .catch((e: Error) => fail(e.message));
    return () => {
      current = false;
    };
  }, [optedIn, revision, fail]);
  const [adding, setAdding] = useState(false);
  const [old, setOld] = useState("");
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const t = translator(ui);

  useEffect(() => {
    let active = true;
    void native<StyleRule[]>("prefs", { details: true })
      .then((rows) => {
        if (active) setItems(rows);
      })
      .catch((e: Error) => {
        if (active) fail(e.message);
      });
    return () => {
      active = false;
    };
  }, [fail, revision]);

  async function control(rule: StyleRule, action: string) {
    if (busy) return;
    setBusy(true);
    setMessage("");
    try {
      setItems(
        await native<StyleRule[]>("pref.control", {
          uid: rule.uid,
          revision: rule.revision,
          expectedRevision: rule.revision,
          opId: crypto.randomUUID(),
          action,
          confirmed: action === "detach",
        }),
      );
    } catch (e) {
      report((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function change(prev: string, next: string, replace?: StyleConflict[]) {
    if (busy) return;
    setBusy(true);
    setMessage("");
    setConflicts([]);
    try {
      const candidate = next && !prev ? selected : "";
      const item = prev
        ? next
          ? editing
          : items.find((v) => v.text === prev)
        : undefined;
      const args = {
        old: prev,
        text: next,
        candidate,
        scene,
        lang,
        details: true,
        uid: item?.uid,
        expectedRevision: item?.revision ?? 0,
        reviewKey: candidate ? reviewKey : undefined,
      };
      if (review && next && item?.active !== false && !replace) {
        const existing = await native<StyleConflict[]>("pref.check", args);
        if (existing.length) {
          setConflicts(existing);
          return;
        }
      }
      setItems(
        await native<StyleRule[]>("pref", {
          ...args,
          opId: crypto.randomUUID(),
          replace: replace?.map(({ uid, revision }) => ({ uid, revision })),
        }),
      );
      setSelected("");
      setEditing(undefined);
      scope();
      if (candidate)
        setCandidates((rows) => rows.filter((row) => row.id !== candidate));
      setText("");
      setOld("");
      setAdding(false);
    } catch (e) {
      report((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function dismiss(v: Candidate) {
    if (busy) return;
    setBusy(true);
    setConflicts([]);
    setMessage("");
    try {
      setCandidates(
        await native<Candidate[]>("dismissCandidate", {
          id: v.id,
          candidate: v.id,
          reviewKey: v.reviewKey,
          opId: crypto.randomUUID(),
        }),
      );
      if (selected === v.id) {
        setSelected("");
        scope();
        setText("");
      }
    } catch (e) {
      report((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <fieldset disabled={busy} className="prefEditor">
      {candidates.length > 0 && (
        <div className="prefList">
          <strong>{l("待确认 · 尚未使用", "Pending · not in use")}</strong>
          {candidates.map((v) => (
            <div key={v.id} className="prefRow">
              <small>{v.title}</small>
              <small>
                {v.origin === "manual"
                  ? l("你已标注为本人发言", "You marked this as yours")
                  : v.origin === "matcher"
                    ? l("声纹匹配，请核对原句", "Voice match · check the quote")
                    : l("说话人未经确认", "Speaker not verified")}
              </small>
              {v.scene && v.lang && (
                <small>
                  {t(v.scene)} · {v.lang === "zh" ? "中文" : "English"}
                </small>
              )}
              {v.project && <small>{v.project}</small>}
              {v.sources?.length ? (
                <StyleSources sources={v.sources} l={l} />
              ) : (
                v.sample && (
                  <details>
                    <summary>
                      {l("核对转写原句", "Check original transcript")}
                    </summary>
                    <p>{v.sample}</p>
                  </details>
                )
              )}
              <p>{v.text}</p>
              <div className="prefActions">
                <button
                  type="button"
                  onClick={() => {
                    setOld("");
                    setMessage("");
                    chooseReview(v.reviewKey);
                    setSelected(v.id);
                    setScene(v.scene || currentScene);
                    setLang(v.lang || outputLang);
                    setText(v.text);
                  }}
                >
                  {l("查看并编辑", "Review and edit")}
                </button>
                <button type="button" onClick={() => void dismiss(v)}>
                  {l("忽略", "Dismiss")}
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
      {items.length > 0 && (
        <div className="prefList">
          {items.map((v) => (
            <div className="prefRow" key={v.text}>
              <small className="fieldHint">
                {v.scene ? t(v.scene) : l("所有场景", "All scenarios")} ·{" "}
                {v.lang
                  ? v.lang === "zh"
                    ? "中文"
                    : "English"
                  : l("中英文", "Both languages")}
                {v.active === false
                  ? l(" · 已暂停", " · Paused")
                  : (!v.scene || currentScene === v.scene) &&
                      (!v.lang || outputLang === v.lang)
                    ? l(" · 当前适用", " · Active")
                    : l(" · 当前不适用", " · Inactive")}
              </small>
              <p>{v.text}</p>
              {v.project && <small>{v.project}</small>}
              {!!v.sources?.length && (
                <StyleSources sources={v.sources} l={l} />
              )}
              <div className="prefActions">
                <button
                  type="button"
                  onClick={() => {
                    setMessage("");
                    setEditing(v);
                    setSelected("");
                    setOld(v.text);
                    setText(v.text);
                    scope(v);
                  }}
                >
                  {t("editPreference")}
                </button>
                {v.uid && v.derived && !v.active && !!v.sources?.length && (
                  <button
                    type="button"
                    onClick={() => void control(v, "resume")}
                  >
                    {l("恢复", "Resume")}
                  </button>
                )}
                {v.uid &&
                  (v.derived && !v.active ? (
                    <ConfirmAction
                      l={l}
                      label={l("转为手填", "Make independent")}
                      title={l(
                        "转为手填并恢复使用？",
                        "Resume as a manual preference?",
                      )}
                      hint={l(
                        "将与原会议脱钩，不再随原句更正或删除而停用。",
                        "This rule will no longer follow source changes or deletion.",
                      )}
                      confirm={l("确认转为手填", "Confirm")}
                      onConfirm={() => void control(v, "detach")}
                    />
                  ) : (
                    <button
                      type="button"
                      onClick={() =>
                        void control(v, v.active ? "pause" : "resume")
                      }
                    >
                      {v.active ? l("暂停", "Pause") : l("恢复", "Resume")}
                    </button>
                  ))}
                <ConfirmAction
                  l={l}
                  label={t("forgetPreference")}
                  title={l("忘记这条偏好？", "Forget this preference?")}
                  hint={v.text}
                  confirm={l("确认忘记", "Confirm removal")}
                  onConfirm={() => void change(v.text, "")}
                />
              </div>
            </div>
          ))}
        </div>
      )}
      {message && <p role="alert">{message}</p>}
      {!!conflicts.length && (
        <Sheet
          title={l("选择发言偏好", "Choose a speaking preference")}
          back={l("返回", "Back")}
          close={() => setConflicts([])}
          variant="mePanel"
        >
          <section className="meSummary">
            <strong>{l("当前使用", "Currently active")}</strong>
            {conflicts.map((v) => (
              <p key={v.uid}>{v.text}</p>
            ))}
          </section>
          <section className="meSummary">
            <strong>{l("准备采用", "New preference")}</strong>
            <p>{text.trim()}</p>
          </section>
          <small>
            {l(
              "替换会暂停上面的原偏好。也可以返回修改场景或提示语言。",
              "Replacing pauses the current preferences. You can also change the scenario or cue language.",
            )}
          </small>
          <button
            type="button"
            className="stagePrimary"
            onClick={() => void change(old, text.trim(), conflicts)}
          >
            {l("替换并暂停原偏好", "Replace and pause current")}
          </button>
          <button
            type="button"
            className="stageSecondary"
            onClick={() => setConflicts([])}
          >
            {l("返回修改范围", "Change scope")}
          </button>
          <button
            type="button"
            className="stageSecondary"
            onClick={() => {
              const v = candidates.find(
                (v) => v.id === selected && v.reviewKey === reviewKey,
              );
              if (v) void dismiss(v);
              else {
                setConflicts([]);
                setOld("");
                setText("");
                setAdding(false);
                setSelected("");
                scope();
              }
            }}
          >
            {selected
              ? l("保留原项并忽略建议", "Keep existing and dismiss")
              : l("保留原项", "Keep existing")}
          </button>
        </Sheet>
      )}
      {adding || old || selected || text ? (
        <>
          <label className="fieldBlock">
            <span className="fieldLabel">{t("speakingStyle")}</span>
            <textarea
              rows={2}
              maxLength={1375}
              value={text}
              onChange={(e) => setText(e.target.value)}
              placeholder={t("styleExample")}
            />
          </label>
          <div className="twoColFields">
            <Picker
              l={l}
              label={l("适用场景", "Use in")}
              value={scene}
              onChange={(v) => setScene(v as StyleRule["scene"])}
              options={[
                {
                  value: "",
                  label: l("所有场景", "All scenarios"),
                  icon: "session",
                },
                ...sceneOptions(ui),
              ]}
            />
            <Picker
              l={l}
              label={l("适用的提示语言", "Cue language")}
              value={lang}
              onChange={(v) => setLang(v as StyleRule["lang"])}
              options={[
                {
                  value: "",
                  label: l("中英文", "Both languages"),
                  icon: "globe",
                },
                ...languages,
              ]}
            />
          </div>
          <div className="inlineActions">
            <button
              type="button"
              className="emeraldBtn"
              disabled={!text.trim()}
              onClick={() => void change(old, text.trim())}
            >
              {t("rememberStyle")}
            </button>
            <button
              type="button"
              onClick={() => {
                setOld("");
                setAdding(false);
                setText("");
                setSelected("");
                scope();
              }}
            >
              {l("取消", "Cancel")}
            </button>
          </div>
        </>
      ) : (
        <div className="inlineActions">
          <button
            className="addStyle"
            type="button"
            onClick={() => setAdding(true)}
          >
            <Icon name="plus" size={18} />
            {l("添加发言偏好", "Add a preference")}
          </button>
          {cue && (
            <button
              type="button"
              onClick={() => {
                setBusy(true);
                void native<string>("suggest", { sample: cue })
                  .then((v) => {
                    setSelected("");
                    setOld("");
                    scope();
                    setText(v);
                  })
                  .catch((e: Error) => fail(e.message))
                  .finally(() => setBusy(false));
              }}
            >
              {l("从这一句提取偏好", "Suggest from this cue")}
            </button>
          )}
        </div>
      )}
    </fieldset>
  );
}
