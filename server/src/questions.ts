import { normalize } from "./routing.js";

export interface Question {
  id: string;
  question: string;
  options?: { label: string; value?: string }[];
  multiSelect?: boolean;
  allowCustomAnswer?: boolean;
}
export interface Pending { requestId: string; questions: Question[] }

type Answers = Record<string, string | string[]>;
type Step = { prompt: string } | { answers: Answers };

export function ask(q: Question) {
  return q.question + (q.options?.length ? " " + q.options.map(o => o.label).join(" oder ") + "?" : "");
}

const ordinals = ["erste", "zweite", "dritte", "vierte", "fuenfte", "sechste", "siebte", "achte", "neunte", "zehnte"];

function choice(q: Question, text: string) {
  const clean = normalize(text);
  const match = q.options?.find(o => normalize(o.label) === clean || (o.value && normalize(o.value) === clean));
  if (match) return match.value ?? match.label;
  const number = clean.replace(/^(?:(?:ich nehme|nimm|bitte|die|das|option|nummer) )+/, "")
    .replace(/ (?:bitte|option|variante|moeglichkeit)$/, "");
  const index = /^\d{1,2}$/.test(number) ? Number(number) - 1 : ordinals.indexOf(number);
  const byIndex = q.options?.[index];
  return byIndex?.value ?? byIndex?.label;
}

function answer(q: Question, text: string): string | string[] | undefined {
  const full = choice(q, text);
  if (full) return q.multiSelect ? [full] : full;
  const custom = !q.options?.length || q.allowCustomAnswer !== false;
  if (!q.multiSelect) return custom ? text : undefined;
  const parts = text.split(/\s*(?:[,;]|\s+und\s+|\s+and\s+)\s*/i).filter(Boolean);
  const selected = parts.map(p => choice(q, p));
  if (selected.length && selected.every(x => x !== undefined)) return [...new Set(selected)];
  return custom ? [text] : undefined;
}

/** Collect a multi-part T3 question conversationally, then submit one atomic response. */
export class Questions {
  private drafts = new Map<string, { at: number; index: number; answers: Answers }>();

  respond(device: string, thread: string, pending: Pending, text: string): Step {
    const now = Date.now();
    for (const [k,v] of this.drafts) if (now - v.at > 30 * 60 * 1000) this.drafts.delete(k);
    const key = JSON.stringify([device, thread, pending.requestId]);
    const draft = this.drafts.get(key) || { at: now, index: 0, answers: {} };
    const q = pending.questions[draft.index];
    const value = answer(q, text);
    if (value === undefined) return { prompt: ask(q) };
    const answers: Answers = { ...draft.answers, [q.id]: value };
    const index = draft.index + 1;
    const next = pending.questions[index];
    if (next) {
      this.drafts.set(key, { at: now, index, answers });
      return { prompt: "Frage " + (index + 1) + " von " + pending.questions.length + ". " + ask(next) };
    }
    return { answers };
  }

  clear(device: string, thread: string, pending: Pending) {
    this.drafts.delete(JSON.stringify([device, thread, pending.requestId]));
  }
}
