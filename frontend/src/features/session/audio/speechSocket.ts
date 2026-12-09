interface Events {
  partial: (turn: number, text: string) => void;
  candidate: (turn: number, text: string, attempt: number) => void;
  offline: () => void;
}
export async function openSpeechSocket(signal: AbortSignal, events: Events) {
  const url = new URL("/api/speech/stream", location.href);
  url.protocol = location.protocol === "https:" ? "wss:" : "ws:";
  let socket: WebSocket;
  try {
    socket = new WebSocket(url);
  } catch {
    if (!signal.aborted) events.offline();
    return;
  }
  const waiting = new Map<number, (text: string | null) => void>();
  let resolveReady!: (ready: boolean) => void;
  const ready = new Promise<boolean>((resolve) => {
    resolveReady = resolve;
  });
  let stopped = false;
  function stop(failure = false) {
    if (stopped) return;
    stopped = true;
    resolveReady(false);
    for (const done of waiting.values()) done(null);
    waiting.clear();
    signal.removeEventListener("abort", aborted);
    socket.close();
    if (failure && !signal.aborted) events.offline();
  }
  function aborted() {
    stop();
  }
  signal.addEventListener("abort", aborted, { once: true });
  if (signal.aborted) stop();
  socket.onclose = socket.onerror = () => stop(true);
  socket.onmessage = ({ data }) => {
    if (stopped) return;
    try {
      const msg = JSON.parse(data);
      if (msg.type === "ready") {
        resolveReady(true);
        return;
      }
      if (!Number.isInteger(msg.turn) || typeof msg.text !== "string") {
        stop(true);
        return;
      }
      if (msg.type === "final") {
        waiting.get(msg.turn)?.(msg.text);
        waiting.delete(msg.turn);
      } else if (msg.type === "partial") events.partial(msg.turn, msg.text);
      else if (msg.type === "candidate")
        events.candidate(msg.turn, msg.text, msg.attempt);
    } catch {
      stop(true);
    }
  };
  const handshake = setTimeout(() => stop(true), 1500);
  const connected = await ready;
  clearTimeout(handshake);
  if (!connected) return;
  function send(data: string | ArrayBuffer) {
    if (stopped) return false;
    if (socket.readyState !== WebSocket.OPEN || socket.bufferedAmount > 64000) {
      stop(true);
      return false;
    }
    try {
      socket.send(data);
      return true;
    } catch {
      stop(true);
      return false;
    }
  }
  return {
    send,
    close: () => stop(),
    finish(turn: number): Promise<string | null> {
      if (!send("end")) return Promise.resolve(null);
      return new Promise((resolve) => {
        const timer = setTimeout(() => stop(true), 1500);
        waiting.set(turn, (text) => {
          clearTimeout(timer);
          resolve(text);
        });
      });
    },
  };
}
