export type Language = "zh" | "en";
export const scenarios = ["discussion", "briefing", "speech"] as const;
export type Scenario = (typeof scenarios)[number];
export type Role = "room" | "coach";
export interface Line {
  id?: string;
  role: Role;
  text: string;
}
export interface Note {
  id: string;
  started: number;
  scene?: Scenario;
  lang?: Language;
  topic?: string;
  note: string;
  lines: Line[];
  sync?: "pending" | "saved";
  knowledgeId?: string;
  remote?: boolean;
  playbackDelay?: number;
}
export interface SessionNote extends Note {
  scene: Scenario;
  lang: Language;
  topic: string;
}
export interface Reference {
  id: string;
  title: string;
  text: string;
}

export interface PreparationItem {
  answer?: string;
  text: string;
  source: number;
  quote: string;
}
export interface Preparation {
  draftId?: string;
  opening: PreparationItem;
  questions: PreparationItem[];
  sources: Reference[];
}
