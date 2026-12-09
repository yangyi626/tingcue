import type { Language } from "./types";
export const words = {
  speakingPreferences: ["我的发言偏好", "My speaking preferences"],
  editPreference: ["编辑", "Edit"],
  forgetPreference: ["忘记", "Forget"],
  speakingStyle: ["希望提示怎么说？", "How should the cue sound?"],
  styleExample: [
    "例如：先给结论，再用一句话说明理由。",
    "e.g. Lead with the decision, then give one reason.",
  ],
  rememberStyle: ["记住这个偏好", "Remember preference"],
  savedStyle: [
    "已记住，下次会中提示会参考这个偏好。",
    "Remembered for future in-ear cues.",
  ],
  forgotStyle: ["已忘记这个偏好。", "Preference forgotten."],
  suggestStyle: [
    "从最近一句提示提取偏好",
    "Suggest a preference from the latest cue",
  ],
  reviewStyle: [
    "请核对后点击「记住这个偏好」。",
    "Review the suggestion and select Remember preference.",
  ],
  styleLoading: ["正在读取偏好…", "Loading preferences…"],
  reloadStyle: ["重新读取偏好", "Reload preferences"],
  memoryOffline: [
    "Hermes 偏好暂不可用，请检查本地 Hermes 安装。",
    "Preferences unavailable. Check the local Hermes installation.",
  ],
  preferenceChanged: [
    "这条偏好已变更。请重新读取再编辑。",
    "This preference changed. Reload before editing.",
  ],
  preferenceRejected: [
    "未能保存，请精简偏好并检查内容。",
    "Could not save. Shorten or revise your preferences.",
  ],
  prepare: ["准备发言 · Hermes", "Prepare with Hermes"],
  preparing: [
    "正在根据笔记准备发言，随时可以开始聆听。",
    "Preparing from your notes. You can start listening now.",
  ],
  opening: ["建议开场白", "Suggested opening"],
  questions: ["可能的追问", "Likely follow-up questions"],
  prepSource: ["查看笔记原文", "View note excerpt"],
  noPrepNotes: [
    "没有找到相关笔记。请选择一篇笔记或更换主题。",
    "No matching notes. Select a note or change the topic.",
  ],
  hermesOffline: [
    "Hermes 尚未就绪，请检查后端安装和 DeepSeek 密钥。",
    "Hermes is unavailable. Check the backend installation and DeepSeek key.",
  ],
  hermesBusy: [
    "Hermes 正在处理另一份准备内容，请稍后重试。",
    "Hermes is preparing another brief. Try again shortly.",
  ],
  hermesFailed: [
    "未能生成带有效引用的准备内容，请重试。",
    "Could not generate a brief with valid citations. Try again.",
  ],
  hermesTimeout: [
    "发言准备超时，请重试。",
    "Preparation timed out. Try again.",
  ],
  streamingDraft: ["实时转写中", "Live draft"],
  streamFallback: [
    "流式连接中断，已切换为按句转写。",
    "Live transcription disconnected. Using turn-based transcription.",
  ],
  live: ["会话", "Session"],
  studio: ["实时会话", "Live session"],
  library: ["知识库", "Library"],
  mic: ["麦克风输入", "Microphone input"],
  latest: ["耳机提示", "In-ear cue"],
  playerDelay: ["句末到播放器启动", "Speech end to player start"],
  waiting: ["等待对话开始", "Waiting for the conversation"],
  start: ["开始聆听", "Start listening"],
  connecting: ["正在连接", "Connecting"],
  active: ["聆听中", "Listening"],
  idle: ["待机", "Ready"],
  ending: ["正在收尾", "Finishing"],
  stop: ["结束会话", "End session"],
  cancel: ["取消连接", "Cancel connection"],
  setup: ["会话设置", "Session settings"],
  phones: [
    "开始前请连接耳机，并确认系统声音输出。",
    "Connect your earbuds and check system audio output before starting.",
  ],
  scene: ["发言场景", "Scenario"],
  discussion: ["群面与小组讨论", "Group discussion"],
  briefing: ["向领导汇报", "Leadership briefing"],
  speech: ["即兴演讲", "Impromptu speech"],
  output: ["AI 回复语言", "AI response language"],
  reference: ["参考知识笔记", "Reference note"],
  none: ["不引用笔记", "No reference note"],
  topic: ["会话主题（选填）", "Session topic (optional)"],
  topicHint: ["如：支付项目复盘", "e.g. Payments retrospective"],
  found: ["会前参考", "Session references"],
  noneFound: ["本次没有找到相关笔记。", "No matching notes for this session."],
  knowledgeOffline: [
    "知识库暂不可用，继续实时提示。",
    "Library unavailable. Live coaching continues.",
  ],
  synced: ["已存入 WeKnora", "Saved to WeKnora"],
  pending: ["待同步至 WeKnora", "Pending WeKnora sync"],
  retry: ["重试同步", "Retry sync"],
  privacy: [
    "语音由后端配置的本地或云端服务转写。转写内容用于生成 AI 提示，保存在当前浏览器；会后笔记同步到 WeKnora。",
    "The configured local or cloud service transcribes speech. Transcripts inform AI cues and are saved in this browser. Session notes sync to WeKnora.",
  ],
  transcript: ["会话转写", "Session transcript"],
  room: ["现场", "Room"],
  coach: ["提示", "Cue"],
  emptyFeed: [
    "识别出的发言和给你的提示将显示在这里。",
    "Speech and coaching cues will appear here.",
  ],
  local: [
    "搜索此浏览器保存的笔记和转写。可在会话设置中引用已保存的笔记。",
    "Search notes and transcripts saved in this browser. Select a saved note in session settings to use it as context.",
  ],
  collections: ["按场景浏览", "Browse by scenario"],
  all: ["全部记录", "All entries"],
  cards: ["笔记卡片", "Cards"],
  map: ["主题地图", "Topic map"],
  noteTopic: ["笔记主题（选填）", "Note topic (optional)"],
  browserOnly: ["仅此浏览器", "This browser"],
  close: ["关闭", "Close"],
  noSource: [
    "原始转写保存在录音时使用的浏览器中。",
    "The transcript is kept in the browser used to record this session.",
  ],
  useNext: ["用于下次发言", "Use in next session"],
  sameTopic: ["同一主题下的记录", "More on this topic"],
  untitledTopic: ["未设主题", "Without a topic"],
  emptyShelf: ["知识库还没有记录", "Your library is empty"],
  emptyHelp: [
    "写下第一条笔记，或在会话结束后回来查看。",
    "Write your first note or return after a session.",
  ],
  loadingArchive: ["正在读取知识库…", "Loading archived notes…"],
  archiveOffline: [
    "WeKnora 暂时离线，仍可查看已载入的记录。",
    "WeKnora is offline. Loaded entries are still available.",
  ],
  retryLoad: ["重新加载", "Reload"],
  more: ["显示更多", "Show more"],
  add: ["写笔记", "Write a note"],
  content: ["笔记内容", "Note text"],
  save: ["保存笔记", "Save note"],
  search: ["搜索笔记与转写", "Search notes and transcripts"],
  noNotes: [
    "还没有笔记或会话。可以先写一条笔记。",
    "No notes or sessions yet. Write a note to get started.",
  ],
  noMatch: ["没有匹配的记录。", "No matching records."],
  manual: ["个人笔记", "Personal note"],
  extract: ["提炼知识笔记", "Extract a note"],
  working: ["正在提炼…", "Extracting…"],
  raw: ["查看转写", "View transcript"],
  noKey: [
    "实时 AI 需要在服务端配置服务商密钥。你可以先使用知识库。",
    "Set the provider API key on the server to use live AI. The library is ready to use.",
  ],
  balance: [
    "DeepSeek 账户余额不足。",
    "The DeepSeek account has insufficient balance.",
  ],
  busy: [
    "DeepSeek 请求过于频繁，请稍后重试。",
    "DeepSeek rate limit reached. Try again shortly.",
  ],
  keyDenied: [
    "服务商拒绝了当前密钥或模型权限，请检查服务端配置。",
    "The provider denied the key or model. Check the server configuration.",
  ],
  provider: [
    "AI 服务未能完成请求，请检查网络、模型权限或额度后重试。",
    "The AI request failed. Check connectivity, model access and billing, then retry.",
  ],
  invalid: [
    "请求内容无效，请重新开始。",
    "Invalid request. Please start again.",
  ],
  storage: [
    "本机存储不可用，记录可能未保存。",
    "Browser storage is unavailable. Records may be unsaved.",
  ],
  micDenied: [
    "未能使用麦克风，请检查设备和浏览器权限。",
    "Microphone unavailable. Check your device and browser permissions.",
  ],
  unsupported: [
    "请在支持实时音频的浏览器中通过 HTTPS 或 localhost 打开。",
    "Open over HTTPS or localhost in a browser with live audio support.",
  ],
  network: [
    "会话连接中断。请重新开始。",
    "Session disconnected. Start again to reconnect.",
  ],
  route: [
    "音频设备发生变化，会话已暂停。请确认耳机后重新开始。",
    "Audio devices changed. Check your earbuds and start a new session.",
  ],
  unmute: ["播放提示音频", "Enable cue audio"],
  transFail: [
    "部分现场语音转写失败。",
    "Some room audio could not be transcribed.",
  ],
  saved: ["笔记已保存。", "Note saved."],
  pendingNote: ["会话转写", "Session transcript"],
} as const;
export type Message = keyof typeof words;
export type Translate = (key: Message) => string;
export const translator =
  (language: Language): Translate =>
  (key) =>
    words[key][language === "en" ? 1 : 0];
export function knownError(
  error: unknown,
  fallback: Message = "provider",
): Message {
  return error instanceof Error && Object.hasOwn(words, error.message)
    ? (error.message as Message)
    : fallback;
}
