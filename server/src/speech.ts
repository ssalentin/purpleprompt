import { invalid, PublicError } from "./errors.js";

export type VoiceAuth = "chatgpt" | "api";
export const live12 = "gpt-live-1.2";
export const liveModels: Record<VoiceAuth, string[]> = {
  chatgpt: [live12, "gpt-live-1.1-codex"],
  api: [live12, "gpt-live-1.1", "gpt-live-1"],
};

// Built-in names from /v1/live/sessions and the Live conversation guide.
// ChatGPT uses its own, account-specific catalogue.
const accents: Record<string, string> = {
  Deutsch: "nuri juni flitz", "Englisch · USA": "marin cedar gleam meridian delta cinder",
  "Englisch · Australien": "pearl quartz ripple", "Englisch · UK": "halo vesper",
  "Englisch · Indien": "aabha", "Englisch · Irland": "willow stone", "Englisch · Philippinen": "beacon",
  "Französisch": "brise sillage", "Spanisch · Argentinien": "calandria compas hornero",
  "Spanisch · Mexiko": "luciernaga destello", "Spanisch · Spanien": "senda lino",
  "Portugiesisch · Brasilien": "bossa tempo", "Arabisch · Ägypten": "yomna nader",
  Hindi: "nira", Japanisch: "harema shida", Koreanisch: "noeul sandeul",
  "Chinesisch · Mandarin": "bailin tanyang", Türkisch: "yaz orkun",
  "Weitere API-Stimmen": "alloy ash ballad coral echo sage shimmer verse",
};
const names: Record<string, string> = { compas: "Compás", luciernaga: "Luciérnaga" };
export type Voice = { id: string; name: string; accent: string; preview?: string };
export type VoiceList = { scope: "account" | "session"; selected: string; voices: Voice[] };
export const apiVoices: VoiceList = {
  scope: "session", selected: "nuri",
  voices: Object.entries(accents).flatMap(([accent, ids]) => ids.split(" ").map(id => ({
    id, accent, name: names[id] || id[0].toUpperCase() + id.slice(1),
  }))),
};
export const voices = { chatgpt: ["default"], api: apiVoices.voices.map(v => v.id) };

const languages = {
  de: "German (Deutsch, natürliches Hochdeutsch, duze mich)", "de-AT": "Austrian German (österreichisches Deutsch)",
  "de-CH": "Swiss German (Schweizerdeutsch)", en: "English", fr: "French", es: "Spanish",
  it: "Italian", nl: "Dutch", pt: "Portuguese", pl: "Polish", tr: "Turkish", hi: "Hindi",
  ja: "Japanese", ko: "Korean", zh: "Mandarin Chinese", "ar-EG": "Egyptian Arabic", auto: "",
  "en-AU": "Australian English", "en-GB": "British English", "en-IE": "Irish English",
  "en-IN": "Indian English", "es-ES": "Spanish (Spain)",
};
const styles = {
  natural: "Speak naturally, clearly and conversationally.", warm: "Sound warm, friendly and reassuring.",
  calm: "Use a calm, composed and soft delivery.", lively: "Be upbeat, energetic and expressive.",
  concise: "Speak directly and precisely. Keep answers very short and skip filler.",
};
const reactions = {
  quiet: "Stay silent during the user's turn. Avoid listening noises, fillers and spoken acknowledgements.",
  natural: "Give occasional, varied, very short audible listening cues while the speaker holds the floor. A soft mhm or a little thinking pause can fit longer stories. Use natural hesitations sparingly.",
  lively: "During longer turns react frequently with brief, varied, audible listening cues and natural hesitations. In German, vary mhm, ah, ach so and an occasional ähm. Let your tone follow the story. Avoid repeating a stock phrase.",
};
const tempos = { normal: "", slow: "Speak a little more slowly, with clear pauses.", fast: "Speak briskly, with shorter pauses." };
const pitches = { normal: "", low: "Use a relaxed, lower vocal register.", high: "Use a lighter, higher vocal register." };
const replyTiming = {
  low: "Wait through thinking pauses, especially between names, numbers and parts of an instruction.",
  medium: "",
  high: "Respond promptly at short pauses in a complete request. Yield immediately if the caller continues.",
};

export type Speech = {
  language: keyof typeof languages; style: keyof typeof styles; pace: keyof typeof tempos;
  pitch: keyof typeof pitches; reactions: keyof typeof reactions; interject: boolean;
  custom: string; model: string; eagerness: keyof typeof replyTiming;
};

function choice<T extends Record<string, string>>(v: unknown, table: T, fallback: keyof T): keyof T {
  if (v === undefined) return fallback;
  if (typeof v !== "string" || !Object.hasOwn(table, v)) invalid("Unbekannte Sprachoption.");
  return v;
}

export function speechOptions(input: unknown, mode: VoiceAuth): Speech {
  if (input === undefined) input = {};
  if (!input || typeof input !== "object" || Array.isArray(input)) invalid("Ungültige Sprachoptionen.");
  const { language, style, pace, pitch, eagerness, reactions: reaction, interject = false, custom = "", model = liveModels[mode][0] } = input as Record<string, unknown>;
  if (typeof interject !== "boolean") invalid("Ungültige Unterbrechungseinstellung.");
  if (typeof custom !== "string" || custom.length > 800 || custom.includes("\0")) invalid("Ungültiger Sprechwunsch.");
  if (typeof model !== "string" || !liveModels[mode].includes(model)) invalid("Dieses Live-Modell ist nicht verfügbar.");
  return {
    language: choice(language, languages, "de"), style: choice(style, styles, "natural"),
    reactions: choice(reaction, reactions, "natural"), interject,
    eagerness: choice(eagerness, replyTiming, "medium"),
    pace: choice(pace, tempos, "normal"), pitch: choice(pitch, pitches, "normal"), custom: custom.trim(), model,
  };
}

export function spokenLanguage(input: unknown) {
  const language = choice(input, languages, "de");
  return language === "auto" ? "de" : language.split("-")[0];
}

export function delivery(s: Speech) {
  const language = languages[s.language];
  return [
    language ? "Your selected spoken language is " + language +
      ". Use it from the very first word, including greetings, acknowledgements, progress and results, even if the request or the tools use another language. Switch only if explicitly asked."
      : "Match the language of the speaker. If unsure, start in German.",
    styles[s.style], tempos[s.pace], pitches[s.pitch], s.model === live12 && replyTiming[s.eagerness],
    "When the caller says goodbye, respond once with a short, warm farewell in their language. In German, for example 'Tschüss, bis bald!' or 'Mach’s gut!'. Skip descriptions of ending the call, follow-up questions and tool requests.",
    s.custom && "Personal speaking preferences: " + s.custom,
    "Backchannel policy: " + reactions[s.reactions],
    "Interruption policy: " + (s.interject
      ? "You may briefly interject during the user's turn when a timely clarifying question, correction or important fact would help. Then immediately yield. Do not cut off routine dictation."
      : "Let the speaker finish, including short thinking pauses. Save substantive replies and questions for the end of their turn.") +
      " If the user talks over you or asks you to stop speaking, yield immediately and listen. Stopping speech does not cancel any work.",
  ].filter(Boolean).join("\n");
}

const translations: Record<string, string> = {
  German: "Deutsch", French: "Französisch", Japanese: "Japanisch", Korean: "Koreanisch",
  "English (United States)": "Englisch · USA", "English (United Kingdom)": "Englisch · UK",
  "English (Australia)": "Englisch · Australien", "English (Ireland)": "Englisch · Irland",
  "English (India)": "Englisch · Indien", "Arabic (Egypt)": "Arabisch · Ägypten",
  "Mandarin Chinese": "Chinesisch · Mandarin", Turkish: "Türkisch", "Spanish (Spain)": "Spanisch · Spanien",
  Seasonal: "Saisonale Stimme",
  "Spanish (Argentina)": "Spanisch · Argentinien", "Spanish (Mexico)": "Spanisch · Mexiko",
  "Portuguese (Brazil)": "Portugiesisch · Brasilien",
};

/** Project just the public voice metadata. Never expose a raw account response. */
export function accountVoices(input: unknown): VoiceList {
  const data = input as { selected?: unknown; voices?: Record<string, unknown>[] } | null;
  const list: Voice[] = [];
  if (Array.isArray(data?.voices)) for (const option of data.voices) {
    if (!option || typeof option.voice !== "string" || !/^[a-zA-Z0-9_-]{1,64}$/.test(option.voice)) continue;
    const id = option.voice;
    const name = typeof option.name === "string" ? option.name.slice(0, 60) : id;
    const accent = typeof option.accent === "string" ? option.accent.slice(0, 70) : "";
    const url = option.previewUrl;
    const preview = typeof url === "string" && /^https:\/\/persistent\.oaistatic\.com\/voice\/previews\/[\w.-]+\.m4a$/.test(url) ? url : undefined;
    list.push({ id, name, accent: translations[accent] || accent, ...(preview ? { preview } : {}) });
  }
  if (!list.length || typeof data?.selected !== "string") {
    throw new PublicError(502, "voices", "ChatGPT hat keine Stimmen zurückgegeben.");
  }
  return { scope: "account", selected: data.selected, voices: list };
}
