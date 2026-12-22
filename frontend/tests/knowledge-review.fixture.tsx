// SPDX-License-Identifier: AGPL-3.0-only
import { createRoot } from "react-dom/client";
import { KnowledgeReview } from "../src/features/mobile/KnowledgeReview";
import type {
  ReviewCard,
  MemoryCapabilities,
} from "../src/features/mobile/memoryContract";

const root = createRoot(document.getElementById("fixture")!);
const events: unknown[] = [];
let serial = 0;
function render(
  card: ReviewCard,
  capabilities: MemoryCapabilities | undefined,
  en: boolean,
  replies: unknown[],
) {
  root.render(
    <KnowledgeReview
      card={card}
      capabilities={capabilities}
      l={(zh, english) => (en ? english : zh)}
      requestId={() => "id-" + ++serial}
      review={async (request) => {
        events.push(request);
        return replies.shift();
      }}
      evidence={(project, fact, revision, index) => {
        events.push([project, fact, revision, index]);
      }}
      refresh={() => {
        events.push("refresh");
      }}
    />,
  );
}
Object.assign(window, { render, events });
