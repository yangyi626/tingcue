# TingCue Lite for Android

## 手机安装和使用

适用于 Android 8.0 及以上的 64 位 ARM 设备。可按下方步骤自行构建 TingCue Lite。[Hermes Probe](hermes-probe/README.md) 使用独立包名。覆盖升级时请保持包名与签名一致。历史版本的语音方案可能不同。

1. 在「我的 → 模型配置」配置自己的 DeepSeek API Key。已配置的设备可沿用原密钥。选择中文或 English 作为 AI 回复语言，返回聆听页点击「试听播报」。试听需要联网，无需麦克风权限。
2. 确认已获得在场人员同意后，点击「开始聆听」并允许麦克风权限。Android 13+ 可允许通知以便从通知栏结束会话。
3. 设置发言偏好或从「知识库 → 我的资料 → 导入文件」导入 UTF-8 Markdown（.md / .markdown）、TXT 或 PDF（含扫描件）。Markdown 可切换排版与原文，外链和图片仅展示文字，搜索定位保留原文高亮。试听和会中提示均走当前媒体输出。手机选择扬声器时会外放，选择蓝牙耳机时从耳机播放。

## 纯录音与资料导入 · Local recording and imports

在「聆听 → 纯录音」点「开始录音」。此模式只把音频保存在本机，无需密钥，不转写、不生成提示，也不自动总结。结束后到「知识库 → 会议记录」回放。录音前请征得参与者同意。

「知识库 → 我的资料」支持以下来源。

- **网页链接**。手机直接访问公开的 HTTPS 文章，保存正文和去掉查询参数的来源地址。不支持需要登录或运行脚本的页面。请勿输入含私密凭证的链接。
- **数据文件**。支持 UTF-8 编码的 CSV、TSV 和 JSON，保留原始文本。提炼前请检查是否包含敏感字段。
- **音视频**。选择本机可解码、含音轨且不超过 30 分钟的文件。确认后，应用按约 20 秒一段将音轨发给 DeepSeek 转写，按量计费。画面留在本机，知识库只保存带时间戳的转写文本。

打开资料并选择「提炼知识」，可核对和修改概念、判断依据、适用条件与具体做法。保存后，「知识库 → 知识图谱」按共同概念或项目连接已启用的资料，最多展示最近的 1000 条要点。点要点下方的来源可定位原文。

Choose **Record only** to save audio locally without a key, transcription, cues or automatic summaries. Get consent before recording. Replay it in **Library → Meetings**.

**My files** accepts public HTTPS articles and UTF-8 CSV, TSV and JSON. Avoid private URLs. For local audio and video up to 30 minutes, confirm before sending audio segments to DeepSeek for paid transcription. Only timestamped text is saved. Review concepts, evidence, conditions and actions before saving insights. **Library → Map** connects enabled sources by concept or project and shows up to 1,000 recent insights.

## 文件知识提炼 · Document insights

在「知识库 → 我的资料」打开已导入的 MD、TXT 或 PDF，选择「提炼知识」。MD、TXT 和文字层的读取在本机完成。确认提炼前会显示预计请求次数，确认后将文件正文分批发给 DeepSeek，按量计费。每批最多 36 个索引片段，生成最多 6 条要点。模型选择原文编号，手机直接取出对应的原文，保留 Markdown 符号和换行。无法定位的要点会跳过，其他批次可用的要点仍可核对、编辑和保存。请逐条核对结论是否符合引文。可在会前停止，已发出的请求可能计费。

PDF 优先读取文字层。没有文字层的页面和部分只有短页眉或页码的图片页会列入待识别清单。确认后仅将清单中的整页图像逐页发送至 [DeepSeek OCR](https://api-docs.deepseek.com/zh-cn/guides/ocr/)，按页计费。停止后不再发送下一页，本次导入会放弃，已发送的页面仍可能计费。应用只保存带页码索引的文字，请自行保留原件。模糊、手写、竖排、复杂表格或同页图文混排可能漏识别或读错顺序。重复导入同一文件会保留原有版本。

核对原句、修改或移除要点，再点「保存要点」。已保存的要点用于检索和会中提示，原文与页码保留。重新提炼会在保存后替换旧要点。可通过「编辑」移除已保存的要点，删除文件会一并删除要点。引文位置由本机校验，结论是否忠实仍需核对。

Open a Markdown, TXT or PDF in Library → My files. Confirm the page list to send full images of only those pages to DeepSeek OCR. Charges apply per page and may still apply to sent pages after cancellation. Page numbers refer to the source PDF. Check the text against your original, especially for tables, handwriting and mixed layouts. Stopping an import discards the pending document. Extraction sends the text to DeepSeek in paid batches only after confirmation. The model selects numbered excerpts. The device displays the original text and skips invalid references. Check each statement against its excerpt before saving. Reviewed insights help retrieval and live suggestions while the original passages remain the citation sources. Removing the file also removes its insights.

## 个人资料与图片笔记 · Profile and image notes

「我的」包含本机资料、使用统计、表达习惯、长期记忆与系统设置。昵称和头像只用于本机显示。选择参与提示的字段后，还需在「数据与隐私」开启会中使用。可单场停用或暂停全部个性化。声纹仅用于自愿的本机测试，匹配结果不会改变会中播报或用于自动学习。会议详情可手工核对发言人。

在「知识库 → 我的资料 → 导入图片」选择单张 JPG、PNG 或静态 WebP（最多 16 MiB）。应用会在本机重编码图片。点「发送识别」会将该图片发给 DeepSeek OCR 提取文字，按页计费。核对并保存后可选择「重新提炼」。也可以点「发送并提炼知识」直接将图片发给 [DeepSeek](https://api-docs.deepseek.com/zh-cn/guides/vision/)，按量计费。请先遮挡敏感内容。应用优先提炼可复用的观点、依据和方法。展开「核对原句」可对照模型摘录，保存时只索引核对后的标题与正文。已有图片笔记可点「重新提炼」，单独确认后仅将当前正文发给 DeepSeek，按量计费。保存新版本后，旧正文只供历史查阅。TingCue 不另存原图，已发送的请求无法撤回。

Under Me, choose which profile fields may be sent with suggestions and enable sharing in Data & privacy. Voice matching is an optional local test and does not control playback or learning. Speaker labels can be reviewed after a meeting.

In Library → My files → Image, preview one JPG, PNG or static WebP (up to 16 MiB). Send for OCR sends a re-encoded image to DeepSeek for paid text recognition. Check the text before saving the note. Send for insights sends a re-encoded image to DeepSeek and may incur usage charges. Redact sensitive information before selecting an image. Check the extracted facts and project before saving. Only the reviewed note is indexed. On an existing image note, Refine note sends the current text to DeepSeek after confirmation and incurs usage charges. Save revision replaces the title and text. The previous body remains in history.

## 在线语音 · DeepSeek

转写、内容筛选、提示生成和语音合成共用手机上的 DeepSeek Key。首次安装和升级均使用此路径。APK 不再包含中英文 STT 和 TTS 模型。手机端继续使用 Silero VAD 分段、CAM++ 比较声音特征，并在本机检索知识与偏好。开发机密钥不会打包。

**每段检测到的人声会在内容筛选之前上传至 [DeepSeek ASR](https://api-docs.deepseek.com/zh-cn/guides/asr/)**，可能包含旁人的声音。关闭本机录音保存也会上传。手机从内存发送 16 kHz 单声道 WAV，通常在停顿后提交，连续发言约每 20 秒切段。通过筛选的文字才会显示。会中提示还会使用相关资料、会议上下文和偏好。试听和未命中已有音频的获准提示通过 [DeepSeek TTS](https://api-docs.deepseek.com/zh-cn/guides/tts/) 获取 24 kHz 单声道 PCM，边接收边播放。需要联网，按量计费。断网时无法转写、生成建议或合成语音。

会话启动后若没有空闲连接，应用会在后台请求一次 [DeepSeek 模型列表](https://api-docs.deepseek.com/api/list-models/)，使用已配置的密钥，不附带声音、笔记或会议内容。转写无需等待预连接。通常通过一次模型请求判断是否发言并选择备稿或生成短句。模型响应被截断或格式异常时会舍弃残句，必要时另发一次筛选请求。对明显未说完的标题、点名他人等情况会限制播报。自动判断仍可能出错。

When no idle connection exists, starting a meeting makes one authenticated model list request in the background without audio or meeting content. ASR proceeds independently. One request normally handles both the speaking decision and the prepared or fresh reply. A malformed or interrupted answer may require another screening request. Check Settings for connection, upload, response and playback timings.

较长语段在停顿时可能提前提交一次转写，仍需等断句确认后才会使用结果。短句从检测到起音至末个语音帧满 960 毫秒、不足 2 秒，且停顿达到 200 至 240 毫秒、末尾连续全零至少 120 毫秒时，也可提前请求。任何新非零采样都会撤销这次短句请求。提前提交若被取消，可能产生额外费用。除连续全零外，应用也尝试识别说话前后稳定的低频嗡声或接近数字静音的微弱底噪，提前提交不改变本地录音。检测到续说会丢弃旧结果，按完整语音重新请求，并暂停三段提前转写。对至少两秒的语段，只有普通提前请求已经发出、前面有整帧 40 毫秒全零时，才允许忽略极弱脉冲对撤销判断的影响。每个原始 16 位采样绝对值最多为 2。相互隔开的脉冲通常整段最多 8 个非零采样。如果超出 8 个采样或脉冲跨相邻帧，还必须在脉冲之后重新收到完整的 40 毫秒全零。此时最多允许两帧、每帧最多 16 个非零采样，合计最多 2 毫秒。停止时缺少后续全零确认也会撤销。短句和加速请求不适用。超过限制或检测到续说时重新提交。原始录音不变。若提前请求在 1.2 秒内遇到连接中断或响应截断，应用会用完整语音重试一次。部分缺少货币单位的金额会用不同的首尾静音再次转写，结果不一致时标为“金额待核实”。实测“一半”可能连续两次被识别为“一万”，所以缺少货币单位的“一万”也会请求确认，真实的一万可能因此多问一次。额外请求可能产生费用。两次识别一致仍可能有误，重要数字应以原始材料为准。

For speech spans of 960 ms to under two seconds, ASR may start 200–240 ms into a pause if at least the last 120 ms are exact digital silence. Any new nonzero sample invalidates this short-turn request. A cancelled tentative upload may still incur a charge. For longer turns the app may start transcription during digital silence, very low stationary noise or a steady hum matching the background before speech, then discard the result and resubmit the complete audio if speech resumes. A discarded request suspends early transcription for three turns. For an ordinary tentative request on a speech span of at least two seconds, the cancellation check can tolerate a pulse after a full 40 ms block of zeros. Each nonzero PCM16 sample must have an absolute value of at most two. Up to eight such samples are allowed across isolated frames. For more samples or adjacent pulse frames, require another full 40 ms block of zeros afterwards. This exception permits at most two pulse frames with up to 16 nonzero samples each (2 ms total). Stopping before that confirmation discards the tentative result. Short or accelerated requests keep the stricter check. The original recording is unchanged. A fast transport failure during early transcription can trigger one full-audio retry. Ambiguous amounts can trigger a second transcription. These requests may incur additional charges. Verify important figures against the original material.

应用按 40 毫秒分块读取麦克风，停止时一次性非阻塞读取缓冲区里最多 4 秒的积压采样，保留不足一块的尾音。连续 3 秒输入极弱时会提示接近静音，仍正常处理音频，不会仅因音量低而重开麦克风。连续 2.5 秒收不到采样时，若系统没有限制输入，会尝试重新打开麦克风。持续无数据或短时间内再次失效会结束会话，避免界面一直显示正在聆听。全零采样有单独的静音判断。开场若有至少 120 毫秒平稳底噪，在前 400 毫秒内转为连续全零 1.2 秒，允许提前尝试重开一次。如果开头只有极微弱的正负波动，观察窗口放宽到前 640 毫秒。此后全零持续 1.44 秒时，应用核对 Android 录音时间戳、采样位置与实际读到的采样进度。时钟只用于诊断，不能证明声音完整。任何连续全零引发的重开前，应用先用一次非阻塞读取检查系统里已排队的采样。按原顺序保留这些采样。若声音已恢复则取消重开，持续全零仍按原规则恢复。正常降噪也可能造成这种现象。诊断页会分别显示首个非零帧和首个超过极低音量的帧，以及重开后用了多久才重新检测到连续 120 毫秒高于极低音量的信号。信号可能来自环境。缺口前后的语音会分开处理。重开或解码缺口后，首段保留音频若从恢复点后的 160 毫秒内开始，通常按疑似残句处理。唯一例外是开场全零重开，片段在断点之后开始，原始片段开头至少 240 毫秒全零，且这 240 毫秒结束时离重开至少 320 毫秒。跨越断点的片段始终受保护。这可能让刚好在恢复后说出的完整问题得不到提示。设备没有提供的声音无法恢复。

The reader collects 40 ms blocks and retains the final partial block. After 2.5 seconds without samples, it attempts a reopen unless input is restricted. Persistent loss or a second failure before a second of samples arrives ends the session. Digital silence is checked separately. A stable room sound lasting at least 120 ms in the first 400 ms followed by 1.2 seconds of exact zeros can trigger one early reopen. For a fluctuating floor that never exceeds 16 PCM units, the window extends to 640 ms. At 1.44 seconds of exact zeros, the app compares the Android recording timestamp and frame position with samples read for diagnostics only. Before a restart due to digital silence, the reader takes one nonblocking snapshot of queued samples. It processes them in order and cancels the restart if input has resumed. A continuous zero run cannot force repeated snapshots. A noise gate may cause a false positive. Diagnostics distinguish the first nonzero frame from the first frame above the very low input floor. They time the first sustained signal above the very low input floor for 120 ms after reopening. This may be background sound. At stop, one nonblocking read collects up to four seconds of queued samples. Three seconds of very faint input can trigger a warning but never a restart on volume alone. Speech across a gap is split. A clip starting within 160 ms of a reopen or decoder gap is usually treated as potentially incomplete. Only after a startup digital silence restart, a clip starting strictly after the cut may clear this margin if its first 240 ms are all raw zeros and end at least 320 ms after reopening. The exception never applies to a clip spanning the cut. A complete question immediately after recovery may therefore miss a cue. Audio the device never delivered cannot be recovered.

开启原音保存后，录音每 30 秒分片。编码线程会在应用私有录音目录中按半秒增量暂存未封片的原音，正式分片写完即删除相应暂存文件。进程意外结束后，下次打开应用时会尝试恢复连续且校验通过的部分，标为中断。存储紧张、写入滞后或突然断电仍可能损失尾音。关闭原音保存不会创建暂存文件。写入 AAC 前会补齐最后一帧，再送入两个静音帧以排出编码器缓存的尾音。只在编码时补齐，数据库时长、转写和语音判定使用原始采样数。不同设备回听跨片时仍可能有短暂停顿。旧录音中已经丢失的尾音无法从压缩文件恢复。

With recording enabled, the encoder thread checkpoints the current segment in half-second blocks of raw audio in the private recording folder. The temporary file is removed when the segment is published. After a process interruption the next launch tries to recover the verified contiguous prefix. Slow writes, low storage or power loss can still cost audio. No checkpoint audio is written when recording is off. Each 30-second AAC segment ends with a completed frame and two silent frames to drain buffered speech. The database, ASR and speech detection keep the original sample timeline. Playback may still pause briefly between files. Existing files cannot recover previously lost audio.

在「分段耗时」展开「网络耗时」，可对照每次转写实际提交的音频长度和服务端报告的长度。提前转写、最终转写、金额复核各用自己的音频长度。服务端返回的时长格式异常或相差超过 1 毫秒时，丢弃该次转写。提前请求若在 1.2 秒内失败，可用完整片段重试一次。未提供时长显示未知。时长相符仍可能漏字，设备没采集到的声音也无法通过这项检查发现。

Under Stage timings, open Network timing to compare sent and reported durations for each ASR attempt, including amount verification. TingCue rejects a malformed duration or a difference over 1 ms. A mismatched early result within 1.2 seconds can trigger one retry with the final clip. An absent value is shown as unknown. Equal lengths cannot rule out missing words or earlier loss at the microphone.

当停顿前已经有连续 120 毫秒的全零采样或 160 毫秒与之前底噪匹配的纯音，较长语段可在检测器判定停顿后提前上传。之后若信号变化，仍会丢弃提前结果。已过期的提示不再发起语音合成。从检测到的尾音起算，6 秒后播放器仍未越过首个非静音采样时取消提示。已经起播的回答可以播完。诊断页分别记录首次写入播放器和写入后等待起播的时间。后一段可能包含等待后续语音包的时间。播放器进度无法测出蓝牙耳机实际出声的时刻。

For longer speech, 120 ms of continuous zero samples or 160 ms of a clean tone matching the earlier background can count toward the early upload once the detector sees a pause. Signal changes still discard the result. Expired cues skip synthesis. If the playback head has yet to cross the first non-silent sample six seconds after the detected end, the app cancels the cue. Playback that has started can finish. Diagnostics separate the first write from the subsequent wait for playback progress. This wait may include time spent receiving more audio. Bluetooth delivery requires an external measurement.

应用收到第一帧采样后才进入聆听状态。刚开麦或重开后，若原始 16 位采样绝对值一直不超过 16，只在本机缓冲，已结束的极弱片段不上传转写。若当前片段内信号恢复，会连同开头一起处理。原始录音不裁剪。特别微弱的人声可能因此没有转写。诊断会标出整场极弱和未上传的片段数。首帧和非零采样都不能证明已收到人声。诊断页会区分提前转写因续说、信号变化或强制切段而撤销。对于说话前已确认的稳定单音底噪，单帧内极短的突变还需通过频率和波形检查。断句仍需 400 毫秒。连续接近静音满 3 秒时，应用尝试读取一次系统静音状态。诊断只显示最长低音量段的检查结果。未报告静音也可能没有收到人声。开启录音后，会在录音详情里标出至少 3 秒的最长全零段和不重叠的最长低音量段，方便回听。正常停顿也可能被标记，删除录音会一并清除标记。

Listening starts on the first captured block. After opening or reopening, the decoder holds segments locally while the absolute raw 16-bit input stays at or below 16. If signal arrives in the same segment the onset is preserved. A segment that ends entirely below this floor is omitted from transcription, even if it contained exceptionally faint speech. Saved recordings are unchanged. Diagnostics show the count and flag sessions with only very low input. Even nonzero samples may contain no speech. Diagnostics distinguish resumed speech, signal changes and forced cuts. A brief discontinuity in a previously learned steady tone must still pass frequency and waveform checks. The endpoint stays at 400 ms. After three seconds of very low input, TingCue tries to check the system mute state once per quiet interval. The longest interval's result appears in diagnostics. An unmuted input can still be missing speech. Saved recordings mark the longest run of digital silence and the longest non-overlapping low-input interval if each lasts at least three seconds. Ordinary pauses can qualify. Deleting audio also clears the markers.

当原始片段具有持续底噪，较强声音突然切到全零且全零持续至少 440 毫秒时，应用会检查是否疑似截断。疑似残句仅在本场显示，不播报、不写入笔记。强信号中短时间内多次突然全零又恢复，也会标记疑似断音。如果紧接着再次全零并持续约 600 毫秒，应用会尝试重开输入，受静音、播报和重试间隔限制。重开无法找回已丢的声音。阈值无法覆盖所有驱动故障，系统降噪也可能导致误判。

A sharp transition from strong audio to at least 440 ms of digital silence against a nonzero background can indicate a cut-off ending. Suspect fragments are visible in the session and excluded from playback and notes. Repeated short digital dropouts in a strong signal also flag the fragment. A further abrupt loss lasting about 600 ms can trigger a reopen, subject to mute, playback and cooldown checks. Reopening cannot recover missing samples. Noise gates can cause false positives. Some losses remain undetectable.

对不超过 4 秒且带有至少 320 毫秒全零尾段的短片段，如果只剩“方案甲”一类孤立标签或没说完的特定偏好表达，应用会暂缓写入。若录音因连续全零而重开，且静音起始时间与句尾吻合，该段只在本场显示。正常接话或结束会话时，没有匹配故障的片段会写入，等待期间应用异常退出可能丢失这条未写入的记录。已播出的提示无法撤回。

A short fragment of up to four seconds ending in at least 320 ms of digital silence may be held in memory when it is an isolated option label or a recognized unfinished preference. If the input reopens after a matching digital dropout, the fragment stays out of notes. Otherwise it is released on the next speech onset or when the session closes. A crash during this wait can lose the pending line. Previously played cues cannot be recalled.

## 本机降噪与旁聊核对 · Noise reduction and side speech

「AI 降噪（实验）」每场默认开启，可在聆听前关闭。开启后，[GTCRN](https://github.com/Xiaobin-Rong/gtcrn) 在手机本地处理主转写输入，增强信号最多占 45%。在检测到的人声末尾保留至少 400 毫秒原音，处理失败时回退到原音。录音保存、分段、断音检查、声音特征和金额复核仍使用原音。降噪不会阻止旁人声音上传，也不能保证还原被盖住的字。

手机同时用 [pyannote segmentation 3.0](https://huggingface.co/onnx-community/pyannote-segmentation-3.0) 在原音上检测两人同时说话。它独立于降噪开关，不用提前录入声纹。对至少一秒的完整语段，本机检测与云端转写并行。判断时若检测尚未就绪，沿用文字筛选，不等待检测。多人重叠的片段不用于更新本场说话人特征。明显重叠覆盖检测窗口一半以上时，仍可在核对后给出会中建议，但本轮的转写和提示仅供当场使用，不写入会后笔记。长语段按最长 10 秒的窗口检测。

检出显著语音重叠，或转写首尾有明显私人电话、点餐或广告线索时，应用可能向 DeepSeek 多发一次文本请求，包含该段原文、候选原句、主题、场景及近期上下文。模型只能选整段、原文中的连续片段或放弃。核对可能增加费用和延迟，也可能错过真实问题。疑似关键信息被盖住时会放弃本轮建议和笔记。若保留本场录音，原音仍会包含旁聊。这项检查不能分离同时说话的两个人。

Experimental AI noise reduction defaults to on for each meeting. You can switch it off before listening. Local GTCRN contributes at most 45% of the primary ASR input. The final 400 ms of detected speech stays intact. Failures fall back to the original signal. Recording, segmentation, dropout detection, voice features and amount checks use the original audio.

Local pyannote segmentation checks original segments of at least one second for overlapping speech in parallel with ASR. No voice enrollment is required. If the result is unavailable when screening starts, text screening proceeds immediately. Detected overlaps do not update speaker profiles. When at least half a checked window has strong overlap, accepted text and cues remain usable in the current session but stay out of meeting notes. Detection uses windows up to ten seconds long.

With either switch setting, detected overlap or certain private calls, errands or ads at a transcript boundary can trigger one extra metered DeepSeek request. It includes the transcript, proposed excerpt, topic, scene and recent context. Only the original, a continuous excerpt or no text can proceed. This can add latency and miss real questions. Audio can include bystanders in uploads and optional recordings. This check does not separate overlapping speakers.

当同一句话明确改了某件事的星期几，随后又问同一件事的最新日期时，应用可直接按这句中的日期回答。这个检查仅适用于部分中英文句式。它跳过旧资料和备稿，并且仍要通过是否应该接话的判断。若现场说话或转写有误，日期也可能有误。

For some direct Chinese and English questions that restate an explicit weekday change for the same item, the current turn supplies the answer. Older sources and prepared audio are bypassed. The normal decision to speak still applies. A misheard weekday can still produce a wrong answer.

## 连续发言判断 · Adjacent turns

短暂的语音起点不会直接打断上一条提示。每段内累计约 800 毫秒通过人声检测并超过底噪阈值的输入后，应用会取消尚未播出的旧建议。连续 200 毫秒没有有效人声会重置累计。已开始播放时，蓝牙和有线输出可提前停播，扬声器、USB 或未知输出会等待筛选确认，降低外放回采造成的误停风险。这个判断不会识别具体说话人，持续旁聊仍可能打断提示。语音生成失败、网络问题和播放中止会显示在对应的文字建议下，不会补播旧建议。

A brief voice onset does not automatically stop a cue. Around 800 ms of detected speech above the input floor within a segment cancels older pending cues. A 200 ms gap resets the count. Active Bluetooth and wired playback can stop early. Speaker, USB and unknown outputs wait for screening to reduce false interruptions from playback echo. This does not identify the speaker. Prolonged background conversations can still interrupt a cue. Synthesis, network and playback issues appear on the affected suggestion without replaying it.

判断是否接话时，应用会检查紧邻的上一段是否在点名、引出转述或要求等待。应用只把经过筛选的会中发言用于这项补充判断，取最后 240 个字符，按估算的语段间隔限制在 8 秒内。明确点名其他人的引导语可阻止下一句抢答，重新开放讨论时再由模型判断。模型认为已自答、被撤回或指定他人回答的问题可保留为会议内容，不再额外请求一次漏答复核。旁聊和广告仍需排除。普通会议上下文另行保留。

上一句筛选过慢时，下一句不会等待。发言人特征只提供弱提示，应用无法可靠确认被点名的人是否就是佩戴者。转写错误、重叠说话、上下文未就绪或口头换题仍可能造成误判。可在「我的 → 会话诊断」查看只记录的轮次。

For adjacent speech, the app checks the last 240 characters of the immediately preceding screened segment for a handoff, quotation or request to wait. This additional check is limited to an estimated eight-second gap. A clear handoff can suppress a reply until the floor reopens. A resolved question can stay in the meeting record without another model review. Side conversations and ads remain excluded from notes when identified. Regular meeting context is separate.

The next turn never waits for a slow previous screen. Voice similarity cannot establish the identity of the wearer. Overlap, transcription errors, changes of subject and late decisions can still cause mistakes.

## 可选短句音频 · Optional recorded replies

部分测试包带有通过 DeepSeek 生成的完整短句。开放式小组讨论中，应用可以给模型提供一个方法建议。模型仍需结合现场提问、资料和发言时机决定是否回答。有发言偏好、备稿、明显限制或项目不确定时，应用会跳过这项建议。改期短句只用于播放，不能作为日期依据。当前发言和资料中的限制仍有可能被误判。

先检查会前备稿和本场可复用的语音，再检查短句。只有最终批准的整句逐字匹配且音频校验通过，才会使用包内语音。缺失或校验失败时照常在线合成。诊断里可查看提供候选和实际使用音频的时间。录音、笔记及个人偏好不会进入短句包。

Some test builds include complete DeepSeek audio clips. An optional suggestion can help with an open discussion question. The model still decides whether to speak. Weekday clips are playback only. After checking prepared and in-session audio, the player requires an exact match with the approved sentence and checks SHA-256 over the text, a zero byte and the audio. New wording uses online synthesis. Recognition and decisions still require a network connection.

开发者可从仓库根目录预览公开台词。生成时需要 Python 的 `httpx` 和环境变量 `DEEPSEEK_API_KEY`。只有加上 `--render` 才会调用计费的合成和回听转写接口。音频保存在 Git 忽略的 `backend/.runtime/stock-voice/verified`。构建前在本地核对内容。没有生成文件也可以构建。加上 `-PomitReplyAudio` 可明确排除短句音频。

From the repository root, preview the public lines first. Only the second command makes billed synthesis and transcription requests for missing clips. It requires `httpx` and the `DEEPSEEK_API_KEY` environment variable. Review local clips before inclusion. A clean checkout builds without them. Pass `-PomitReplyAudio` to Gradle to exclude them explicitly.

```sh
python3 android/scripts/render-replies.py
python3 android/scripts/render-replies.py --render
```

## 群面限制与选项核对 · Discussion constraints

当本轮、近期转写或检索资料明确禁止投票时，应用会拦截部分提议投票、举手表决或按多数票决定的回答。明确恢复投票时可以重新建议。对于条件完整、只给两个方案和一个工期或金额上限的问题，应用会比较数值，检查选项与用量是否对应。

在同语言、无需结合额外材料或偏好、且恰好一个方案符合上限的简单问题中，会中模型判定应当回答后，应用可以用现场数字生成一句带理由的提示。此检查不会触发发言。原有的断音、指名、引述及过期检查仍适用。说法不明确、夹杂条件或识别出错时，检查可能遗漏或误判。周按七个自然日计算，工作日不换算。诊断仅标记执行时间，不写入选项和金额。

The app checks explicit voting bans in the question, recent speech and retrieved material. It also checks simple two-option questions with a single time or spending limit. For a self-contained question with exactly one feasible option, the app can phrase a reason using the stated values after the model decides to reply. It keeps the original turn and interruption checks. A week counts as seven calendar days. Working days are not converted. Ambiguous wording and transcription errors can cause missed or incorrect checks.

## 会前备稿语音 · Prepared replies

即使没有会前备稿，应用也会在本场内存中保留最多三条完整播完的提示语音。只有新一轮经过判断、获准播报且答句逐字相同，才可能省去再次合成。结束会话、更正来源或重新加载偏好时清空。试听、播放中断和残缺的音频不复用。

The app keeps up to three fully played live replies in memory for the current meeting. Only a newly approved, identical sentence can reuse its audio. Ending the meeting, invalidating a source or reloading preferences clears the cache. Previews and interrupted playback are excluded.

会前在「备稿」根据笔记生成开场和两个可能的追问，逐条核对建议回答和来源。可选「确认并预合成两条回答」，此操作会把回答发送到 DeepSeek，另行计费。备稿会尝试用短原文替换指代不明的回答，确认前请核对原话和条件。相同文本只合成一次。语音仅保存在当前进程内存中，可在待机时清除。换主题、修改资料、改变偏好或结束会议后，请重新准备。

也可以在知识库固定一份资料。在「聆听」页核对并勾选最多两条原句。只检查首页开头的短片段，可识别部分 Markdown 标题和列表。待定、改期、句子不完整或语言不符的资料可能不提供候选。请核对每句单独说出时仍然成立。默认不选，每场重新选择，已有备稿时优先使用备稿。开始聆听后，勾选的两条原句可以并行发送给 DeepSeek，每条可能单独计费，即使没有播出。任一条完成即可供本轮选择，另一条失败不会使已完成的语音失效。两条都在合成时结束会话会取消两次请求，已经发出的请求仍可能产生费用。诊断页会显示发起数量、首次就绪及整批耗时。

会中无需点按。应用照常转写、检索、判断发言时机和回答内容。来源及版本必须匹配，模型选用原句且本轮已获准播报时才复用备稿语音。出现否定或更正、资料不匹配、问题不适用等情况时仍可现场生成。诊断页将会中请求与备稿语音复用分开显示。已勾选的原句在合成期间可同时供模型选择。播报时若音频尚未就绪，应用直接走现场合成，可能产生额外费用。预合成不能保证两秒内听到回答。

Before a meeting, review both replies and their sources under Prep. Confirming the optional audio step sends both answers to DeepSeek and can incur separate charges. Audio stays in memory for the next meeting only. Clear it before the meeting or end the session to discard it. Prepare again after changing the topic, notes, or preferences.

Alternatively, pin one source. The Live tab shows up to two literal sentences from its opening chunk. It recognizes some Markdown decision headings and bullets. Drafts, corrections, fragments and language mismatches may not qualify. Confirm that each line stands on its own before selecting it. Both start unchecked each meeting. Starting can send both selected lines to DeepSeek in parallel. Each can incur a separate fee even if unused or cancelled. Either clip is usable as soon as ready, independently of the other request. Ending the session cancels outstanding requests. Diagnostics show request counts, time to the first usable clip and total preparation time. An existing draft takes precedence.

Live screening and retrieval still run. A matching source revision and an approved reply are required before the app can play prepared audio. The model can consider a selected sentence while synthesis is in progress. If the clip is still unavailable at playback, live synthesis may incur an additional charge. Other answers use live synthesis. The diagnostics view identifies reused audio separately from live requests.

## 知识和偏好 · Knowledge and preferences

在知识库打开一条资料，展开「更正与引用设置」即可分配项目、停用引用或更正笔记。导入的文件保留原文。会前把主题设为已有项目名，或固定项目资料，本次检索和会后归档就会沿用该项目。未指定项目时会中检索使用未分组资料。知识库主动搜索可跨项目查阅，也会显示停用的资料。更正会保留历史版本和原始转写，删除整份资料会同步清理版本。删除录音仅删除原音。

Open an item to assign a project, disable it for future cues or correct a note. Select an existing project by its exact topic or pin a source in that project. Library search includes disabled sources. Corrections retain prior versions and the transcript. Deleting audio leaves the text intact.

知识库搜索会先按所选项目过滤，再显示最多 32 个匹配片段。内容相同的两次会议会保留各自的来源。已停用的资料可供浏览，但不参与会中检索。

Library search filters by the selected project before returning up to 32 matching passages. Meetings with identical notes retain their own sources. Disabled material stays visible for review and is excluded from live retrieval.

会中检索同时考虑关键词和近期内容。旧问题占满相关性排序的前 32 条时，应用还会在同一范围内查找最近的 32 条匹配。给近期内容留位时，只有问号前的提问部分匹配不算，问题后面的回答仍可命中。没有问号的提问仍可能被误判。

Live retrieval also checks up to 32 recent matches in the same scope when older hits fill the relevance window. For the recent evidence slot, a question ending in “?” or “？” cannot qualify by itself. A matching answer in the same note can qualify. Unpunctuated questions may still be mistaken for statements.

已确认的表达偏好保存在手机 SQLite 中。在「我的 → 表达习惯」里可以编辑、限定适用场景和提示语言，或忘记偏好。这里的语言指耳机提示语言。旧偏好默认适用于所有场景和语言。备稿与会中提示只使用匹配的偏好，优先使用项目、场景和提示语言匹配的内容，同等范围内先考虑手填项。修改后需重新准备备稿语音。会中加载不及会先回答，诊断页会显示加载状态和匹配数量。

[Hermes 验证包](hermes-probe/README.md) 可选在会后提出偏好。混合录音无法可靠识别发言人，请核对并编辑后再确认。关闭提取会清除未确认的候选，已保存的偏好可单独删除。

Confirmed preferences live in SQLite on the phone. In Me → Speaking style you can edit or forget them and limit each one to a scene and the spoken reply language. Older entries apply everywhere by default. Preparation and live replies use matching entries only. Specific project, scenario and language matches take priority. Within the same scope, manually entered choices take precedence. After editing, prepare the audio again. Live answers can proceed if loading takes too long. Diagnostics show availability and the match count.

The [Hermes build](hermes-probe/README.md) can optionally suggest preferences after a meeting. Mixed audio can include other speakers. Review each suggestion before saving it. Turning extraction off clears pending suggestions. You can forget saved entries separately.

在「我的 → 长期记忆」核对决策习惯的会议和本人原句。推断需要至少两场不同会议的独立依据，采纳前不会生效。修改或删除来源后，依据不足的记忆会停用。相同范围、相同内容的表达建议合并为一条，确认时可编辑。识别到开场顺序或语气冲突时，可保留原项、调整适用范围或替换并暂停原项。自由输入的偏好仍需要自行检查。

「暂停全部个性化」保留会议原文。暂停时正在进行或开始的会议，恢复后不会自动用于学习。暂停期间仍可更正原句，不能提交习惯分析。恢复后，暂停前已经排队且授权仍有效的旧任务可以继续执行。

Pausing personalization keeps the transcript. Meetings in progress when you pause or started while paused stay out of automatic learning after you resume. You can correct wording while paused, but cannot submit a statement for analysis. Previously queued work can resume if still authorized.

在「会话选项」选择「本场不使用个人资料及偏好」会排除本场的个性化内容，包括已有的个性化备稿。回到会前准备可以重新生成通用备稿。会中个人信息不超过 240 个 Unicode 码点，最多使用一个角色、两条表达偏好和一条决策习惯。会中暂停全部个性化后，应用会取消旧的提示请求和待播语音，停止当前提示。已发给服务商的内容无法撤回。若合并筛选和回复的请求因此中断，未经筛选的片段只作临时字幕，不用于学习或归档。

Review the original statements behind a decision preference in Me → Long-term memory. Inferred preferences require independent evidence from at least two meetings and your approval. Editing or deleting sources disables a preference when too little evidence remains. Matching style proposals in the same scope appear together. When the app recognizes conflicting openings or tones, keep the existing rule, narrow the scope or replace and pause the older rule. Review free-form wording yourself.

Select “Skip personal context this time” in Session options to exclude personal data and preferences, including personalized prepared answers. You can then prepare fresh answers. Live context allows up to 240 Unicode code points, with at most one role, two speaking preferences and one decision preference. Pausing all personalization cancels outstanding cue requests and queued audio and stops the current cue. It cannot recall data already sent to the provider. When a combined screening and reply request is cancelled, unscreened speech stays in temporary captions and is excluded from learning and archived notes.

「我的」在本机完成会话记录后更新统计，生成摘要失败也能计入。时长按实际收到的采样累计，包括安静时段，不计没收到采样的时间。应用异常退出后按最近的检查点恢复。中断场次包括采集中断后恢复的会议。仅删除录音会移除音频和波形，保留转写、待办和使用统计。

Me updates usage when the local meeting record is finalized, even when the summary fails. Duration includes quiet frames and excludes time without samples. After an unexpected exit, counts resume from the last saved checkpoint. Interrupted sessions include meetings where capture recovered. Deleting audio alone removes the recording and waveform while keeping transcripts, tasks and usage.

## 文本提取待办 · Tasks from text

在「待办 → AI 提取待办」输入或粘贴一段话，点击「提取并排序」。每次最多 6000 字、20 项。手机将原文、当地日期和星期发给 DeepSeek，使用当前 AI 回复语言，按 API 用量计费。请求不附带已有待办或知识库内容。请核对顺序、责任人和日期。点开建议可查看原文摘录并修改内容和日期，取消勾选可跳过。保存后，所选任务按确认顺序加入待处理列表顶部。原文和摘录不写入本地待办数据库。「调整顺序」可重新排列全部待处理项，「按日期」只改变显示方式。

In Tasks, choose Extract tasks and enter up to 6,000 characters for up to 20 actions. Extract & sort sends the text, local date and weekday to DeepSeek using the configured response language. API charges apply. Existing tasks and library data are excluded. Review the suggested order, owners and dates. Tap a suggestion to check its source and edit it, or uncheck it to skip. Saving puts the selected tasks first in the agreed order. The local task database does not store the original text or excerpts. Reorder changes the saved sequence. By date only changes the view.

## 录音与诊断 · Recording and diagnostics

每场默认保存完整原音（含环境声），可在开始聆听前单独关闭。请在获得参与者同意后再开始。知识库中点会议右上角的「… → 重命名会议」可修改标题。详情中的波形表示音量，绿色标记对应已转写的片段。点击或拖动波形可定位。旧录音首次打开时会在本机解码生成波形，波形缓存随录音一起删除。发生输入故障时，应用会尝试恢复并标记缺口，缺失的声音无法还原。会话结束后可在「我的 → 会话诊断」按结束时间查看各场的处理状态和播放时间。播放器回调不包含耳机实际传输延迟。诊断中可查看最长全零区间、会话结束时的连续全零时长和长时间未读到采样的情况。输入全零也可能由设备降噪或静音导致。重开麦克风不能补回缺失的原音。若通过筛选的语段横跨重开或解码缺口，界面会标为“可能缺字”，不会据此播报、生成笔记或提出偏好。开启原音保存时仍会保留实际收到的声音。

Each meeting defaults to saving the full audio locally, including background sound. Get consent before listening. You can switch audio saving off before each meeting. Use More actions to rename a meeting. Drag the waveform to seek. Green marks indicate transcribed intervals. Older recordings are decoded locally on first opening. Deleting audio also clears its waveform. After a session, open Me → Session diagnostics and select an end time for input recovery and playback status. A playback callback cannot measure the time sound actually reaches the ear. The longest run of all-zero input and the longest delay between reads help distinguish silence from a stalled microphone. A reopen cannot recover missing speech. A screened transcript crossing an input restart or a decoder gap stays visible with a warning and is excluded from suggestions, notes and preference proposals. Saving audio still retains the samples that arrived.

诊断仅在本机保留七天，每场最多保留最后 120 个语段的处理指标。应用关闭期间到期的记录在下次启动时清理。可以随时清空本机诊断。先预览再选择保存位置，导出的文件不含会议标识、结束时间、原音、转写或密钥。删除会议时会列出受影响的录音、诊断、草稿等内容，保留已确认待办并解除关联。已另存的文件需自行删除。

Diagnostics stay on this device for seven days and cover up to the last 120 segments per session. Reports that expire while the app is closed are removed on next launch. You can clear reports at any time. Preview a report before choosing a destination. Reports omit meeting IDs, end times, audio, transcripts and keys. Before deleting a meeting, review which recordings, reports and drafts will be removed. Confirmed tasks remain without their meeting link. Delete exported copies separately.

## License and source

Open Me → About TingCue → License and source to read the [license](../LICENSE). For redistribution, set the corresponding source URL when [building the frontend](../CONTRIBUTING.md). See [third-party notices](../THIRD_PARTY_NOTICES.md).

## Build

Use a macOS or Linux host, Python 3.12, JDK 17, Android SDK platform 35, build-tools 35.0.0, NDK 27.3.13750724, Node 24 and pnpm. Set ANDROID_HOME or point ANDROID_NDK_HOME at the installed NDK. From the repository root:

```sh
./android/scripts/fetch-speech.sh
(cd frontend && pnpm install --frozen-lockfile && pnpm build)
(cd android && ./gradlew :app:assembleRelease)
./android/scripts/sign-apk.sh
```

Set `ANDROID_HOME` and `JAVA_HOME` for the signing script. It creates a local release identity under `~/.local/share/tingcue/signing/` on first use. Retain the keystore and password for future in-place updates. The output and SHA-256 are in `releases/`. No server, Docker, Termux, development-machine model credentials or runtime model download is needed on the phone. Build requires network access to fetch pinned build dependencies.

Setup verifies the Sherpa AAR, Silero VAD, CAM++, GTCRN, pyannote weights and ONNX Runtime C API header. It builds the arm64 overlap bridge against the runtime bundled in Sherpa. After changing android/app/src/main/cpp/overlap.c, rerun ./android/scripts/build-overlap.sh before building either APK. No ASR, TTS or speech separation weights are bundled. For the separate Hermes Probe package, follow the [Probe build guide](hermes-probe/README.md) after preparing these assets and the frontend.

## Android tests

Run `./gradlew :app:connectedDebugAndroidTest` from the Android directory to exercise SQLite FTS5, persistence, citations, profile changes, speech boundaries, raw PCM preservation and APK asset checks. Real-provider tests require temporary QA credentials on a dedicated emulator. Bluetooth acoustic latency requires a physical phone and earbuds.

## Reproduce the end-to-end emulator check

Use a dedicated ARM64 Android 15 emulator with a local token-authenticated emulator gRPC service. On a headless Mac, launch the AVD with `-audio none` to avoid opening a host microphone. Build `:app:assembleDebug :app:assembleDebugAndroidTest`. Install `grpcio-tools` and `grpcio` in a Python virtual environment. Set `ANDROID_HOME` and provide a test `DEEPSEEK_API_KEY` through the shell environment. The suite uses synthetic recordings, saves test credentials only in the temporary debug profile, and makes real provider calls.

```sh
python android/scripts/test-emulator.py emulator-5582 --output /tmp/tingcue-qa
```

Use `--cue-onset` to deliver the microphone onset callback immediately after the cue appears and check that the same cue starts playback. Pass `--microphone-only` to repeat just the real microphone → cloud transcript → playback integration check. Pass `--emulator-sdk /path/to/sdk` when the emulator and build tools use different SDK roots. The output directory contains the instrumentation result, the 30 generated text replies with request durations, and one microphone conversation with the recalled evidence and stage timings. The physical-earbud procedure above is a separate test.

With `--microphone-only`, choose either `--prepared-voice` to confirm generated replies or `--pinned-voice` for one synthetic pinned quote. Use `--two-pins` on its own for two approved Markdown bullets and an assertion that the second clip played. Omit all three to measure fresh generation. Use `--steady-hum --expect-half` for the budget question with background noise. Start times indicate Android playback progress. Only external measurements can establish earbud latency.

For a synthetic question from [scenes.json](qa/scenes.json), supply 16 kHz mono signed little-endian PCM. The first command checks the decoder at four frame offsets without a microphone or a key. The second uses the emulator microphone, a temporary knowledge entry and real provider calls without prepared speech. Keep QA output private as it contains synthetic text.

```sh
python android/scripts/test-emulator.py emulator-5582 --check-pcm --question-pcm /tmp/discussion.pcm --output /tmp/tingcue-decoder
python android/scripts/test-emulator.py emulator-5582 --microphone-only --scene-test discussion --question-pcm /tmp/discussion.pcm --output /tmp/tingcue-live
```

用两条不超过五秒的合成问句检查同场追问。第一句问“报告哪天交？”。第二句可以换个说法问同一日期，点名王经理回答，或先声明改期到周三再追问。两句间隔八秒，使用模拟器和真实计费接口。每次单独指定输出目录。

For two synthetic briefing turns, supply separate PCM files of up to five seconds each. Use “报告哪天交？” first. After eight seconds, `reuse` checks that a rephrased question receives the same approved wording without another synthesis call. Replace the second file and select `assigned` for “请王经理回答，试点报告最晚哪天提交？” (notes only) or `changed` for “试点报告改到周三交了，那现在报告最晚哪天交？” (a new Wednesday answer). These tests use the metered provider.

```sh
python android/scripts/test-emulator.py emulator-5582 --microphone-only --paced --flow-controlled --steady-hum --scene-test briefing --question-pcm /tmp/short.pcm --follow-up-pcm /tmp/briefing.pcm --follow-up-case reuse --output /tmp/tingcue-pair
```

The optional `PinnedCoverageTest` checks the [pinned note scenarios](qa/pinned-cases.json) against a temporary SQLite database with a dedicated debug credential in `cache/qa-pin-key`. It simulates approval of every available sentence, checks the model's text decision and records the match separately from the content checks. It incurs model fees. The text benchmark does not synthesize speech or establish playback latency.

### Confirmed speaking preferences

On a dedicated headless emulator with the Hermes Probe build, run the following synthetic check. It makes metered provider calls, asks Hermes to propose a preference, simulates editing and confirming it for a Chinese discussion, then checks the wording of a live answer against a saved fact. Add `--prepared-voice` to check both drafts as well. A new answer is allowed if the live decision rejects the drafts.

```sh
python android/scripts/test-emulator.py emulator-5582 --hermes-probe-build /path/to/staged/android --microphone-only --hermes-style --paced --steady-hum --expect-half --output /tmp/tingcue-style
```

The separate opt-in `StyleDecisionTest` compares the [30 paired text cases](qa/style-cases.json) with and without a synthetic confirmed preference. It skips unless the dedicated debug profile has a temporary `cache/qa-scope-key`. It uses real model calls. Its automatic checks cover selected facts and phrasing. They cannot rate naturalness or measure audio latency.

### Offline microphone checks

On the dedicated headless emulator, run these from the repository root. Use only synthetic fixtures. These checks do not require a provider key.

```sh
python android/scripts/test_ingress.py
python android/scripts/test-emulator.py emulator-5582 --ingress --output /tmp/tingcue-input
python android/scripts/test-emulator.py emulator-5582 --ingress --steady-hum --output /tmp/tingcue-hum
python android/scripts/test-emulator.py emulator-5582 --continuity --output /tmp/tingcue-long
python android/scripts/test-emulator.py emulator-5582 --continuity --paced --steady-hum --output /tmp/tingcue-long-hum
```

Add `--paced` to compare real-time 20 ms packet delivery against emulator-controlled delivery. With `--paced --flow-controlled` the same 20 ms packets are scheduled by the host but the emulator may apply backpressure instead of overwriting queued data. Keep this mode separate when comparing trials. Save the first run after boot separately. A transport error invalidates the trial. A passing amplitude check does not establish correct words, speaker identity or a correct number of turns.

With `--ingress --paced`, add `--attach-early` to start synthetic audio during app launch. The measured fixture begins after readiness as usual. This is a separate stress case for virtual input switching. It can fail before Android sees the source. Record these failures separately from normal injection and speech recognition.

For microphone trials, `qa-injection.json` records the number of packets offered to gRPC, the maximum interval and the call outcome. It contains no audio. The ingress check fails on an unexpected microphone restart or a clean clip flagged for digital dropouts even if the signal later returns. It compares the injected amplitude envelope with 40 ms microphone frames and the PCM selected for upload. It keeps numeric measurements in `qa-ingress.json` on the test machine. Host packet queue times do not establish emulator delivery times. The alignment allows 80 ms tolerance and can miss quiet syllables. Use the sample comparison, actual ASR transcript and end-to-end tests as separate checks. The continuity check injects eight questions and pauses the decoder during recording. It checks each question independently against 40 ms energy measurements from the microphone and from decoding the saved AAC files. The output in `qa-continuity.json` also compares speech spans with the detected segments. It cannot establish transcript accuracy.
