# SPDX-License-Identifier: AGPL-3.0-only
"""Diagnostic for 16 kHz mono synthesized fixtures, not an ASR accuracy metric."""
import array
import math
import sys
import statistics


def energy(pcm):
    samples = array.array("h", pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    return [int(math.sqrt(sum(v*v for v in samples[i:i+640]) / len(samples[i:i+640])))
            for i in range(0, len(samples), 640)]


def compare(pcm, capture):
    blocks = capture["blocks"]
    source = energy(pcm)
    if not blocks or max(source, default=0) < 600:
        raise ValueError("Need an audible synthetic question and microphone frames")
    # Align by the amplitude envelope, not a potentially changing host/guest clock.
    # Review missing runs separately. Silence and the optional quiet hum are below threshold.
    def curve(values):
        return [max(0, math.log(max(1, v) / 320)) for v in values]

    expected = curve(source)
    actual = curve([r[2] for r in blocks])

    def at(i):
        return actual[i] if 0 <= i < len(actual) else 0

    lag = max(range(-25, 76), key=lambda d: sum(v * at(i+d) for i,v in enumerate(expected)))
    den = math.sqrt(sum(v*v for v in actual) * sum(v*v for v in expected))
    similarity = sum(v * at(i+lag) for i,v in enumerate(expected)) / den if den else 0
    # With no reliable alignment, matching the largest background peak can
    # "find" a word in the hum and wrongly charge the decoder with losing it.
    report = dict(sourceMs=len(pcm)//32, correlation=round(similarity, 3),
                  maxReadIntervalMs=max((b[1]-a[1] for a,b in zip(blocks, blocks[1:])), default=0))
    # Peak is computed in the recorder callback before VAD or normalization.
    # RMS rounded to an integer cannot distinguish a few quiet samples from zero.
    texture = capture.get("texture", [])
    if texture and len(texture) == len(blocks):
        peak = max(frame[0] for frame in texture)
        report.update(inputPeak=peak, inputLevel="ZERO" if not peak else "FAINT" if peak <= 16 else "SIGNAL")
    if similarity < 0.8:
        return dict(report, aligned=False, lagMs=None, lostInputMs=None, lostDecoderMs=None,
                    missedSourceBlocks=None)
    # A low hum may be amplified by the emulator or AGC. Do not count
    # that background as evidence that the spoken signal reached the app.
    noise = statistics.median(sorted(b[2] for b in blocks)[:max(1,len(blocks)//3)])
    threshold = max(320, noise * 1.35)
    gaps = {"input": [], "decoder": []}
    for i, rms in enumerate(source):
        if rms < 600:
            continue
        # Allow 80 ms for sub-frame boundaries, resampling drift and VAD release.
        j = i + lag
        audible = [blocks[k][0] for k in range(max(j-2, 0), min(j+3, len(blocks)))
                   if blocks[k][2] > threshold]
        if not audible:
            gaps["input"].append(i*40)
        elif not any(clip["sentFrom"] < t+40 and t < clip["sentUntil"] for t in audible for clip in capture["clips"]):
            gaps["decoder"].append(i*40)
    return dict(report, aligned=True, lagMs=lag*40, lostInputMs=len(gaps["input"])*40,
                lostDecoderMs=len(gaps["decoder"])*40, missedSourceBlocks=gaps)


def _recording_clock(data):
    """Remove only codec overhead, independently inside each 30 s AAC part."""
    if len(data["parts"]) != len(data["decodedSamples"]):
        raise ValueError("Missing decoded recording part")
    result, delays = [], []
    pos = 0
    for count, samples in zip(data["parts"], data["decodedSamples"]):
        length = math.ceil(count / 640)
        frames = math.ceil(samples / 640)
        audio = data["decoded"][pos:pos + frames]
        pos += frames
        if len(audio) != frames or not 0 <= samples - count <= 8192:
            raise ValueError("Invalid AAC frame count")
        source = data["input"][len(result):len(result) + length]
        # The source length is fixed. Only the measured extra codec frames may
        # be removed. Do not stretch, pad, or borrow blocks from the next part.
        lag = max(range(frames - length + 1),
                  key=lambda d: sum(x * audio[i+d] for i,x in enumerate(source)))
        result.extend(audio[lag:lag+length])
        delays.append(lag * 40)
    if pos != len(data["decoded"]):
        raise ValueError("Unaccounted decoded audio")
    return result, delays


def compare_repetitions(question, data, loops):
    """Independently align each 5 s slot at the reader and after AAC playback.

    Synthetic fixtures only. Reusing the first lag would ignore codec priming
    at the next recording part. No adjacent question may substitute for a loss.
    """
    results = []
    long_run = loops > 8 and "decodedSamples" in data
    playback = data["decoded"]
    if long_run:
        reference = energy(question)
        playback, data["codecDelayMs"] = _recording_clock(data)
    # Apply the same guest clock to input and playback. A long run can drift
    # across seconds. Move the next window by at most one 40 ms frame per
    # successful 5 s slot. Never re-anchor across an absent question.
    offsets = [0] * loops
    for stage in ("input", "decoded"):
        signal = data[stage] if stage == "input" else playback
        for i in range(loops):
            # The driver gets a 1 s pre-roll, then one question every 5 s.
            # Allow 400 ms headroom and a bounded, per-slot delayed start.
            start = 15 + 125*i + offsets[i]
            values = signal[start:start+165]
            if not values:
                results.append(dict(stage=stage, turn=i+1, passed=False))
                continue
            # Check VAD coverage only on the original recording clock.
            spans = ([dict(sentFrom=c["sentFrom"] - start*40,
                           sentUntil=c["sentUntil"] - start*40) for c in data["clips"]]
                     if stage == "input" else [dict(sentFrom=0, sentUntil=len(values)*40)])
            blocks = [[j*40, j*40, v, 640] for j, v in enumerate(values)]
            check = compare(question, dict(blocks=blocks, clips=spans))
            ok = (check["aligned"] and -200 <= check["lagMs"] <= 1560 and
                  check["lostInputMs"] == 0 and check["lostDecoderMs"] == 0)
            if long_run:
                # A saturated noise burst with the same pauses can pass a log-energy
                # check. Also require the original within-speech amplitude pattern.
                shape = None
                if check["aligned"]:
                    at = check["lagMs"] // 40
                    matched = values[at:at + len(reference)]
                    if len(matched) == len(reference):
                        x, y = statistics.mean(reference), statistics.mean(matched)
                        scale = math.sqrt(sum((a-x)**2 for a in reference) *
                                          sum((b-y)**2 for b in matched))
                        if scale:
                            shape = sum((a-x)*(b-y) for a,b in zip(reference, matched)) / scale
                check["levelCorrelation"] = round(shape, 3) if shape is not None else None
                ok = ok and shape is not None and shape >= 0.8
                check["clockOffsetMs"] = offsets[i] * 40
                if stage == "input" and i + 1 < loops:
                    correction = (check["lagMs"] - 600) // 40 if ok else 0
                    offsets[i+1] = offsets[i] + max(-1, min(1, correction))
            results.append(dict(stage=stage, turn=i+1, passed=ok, **check))
    return results
