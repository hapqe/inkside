/**
 * Voice mode: what to say while the agent is busy with a step that takes a while ("Now I'm
 * adding the to-do"). The app decides whether a step took long enough to
 * say anything (VoiceCues.java); this gives the line, in English and German, for each tool
 * step the stream sends ({ type: "tool", ..., say: { en, de } }). The app picks the language
 * of the user's message.
 *
 * Lines are short whole sentences for the speech model: no paths, commands or code.
 */

/** [en, de] per extension id and action; "*" for the extension's other actions. */
const EXTENSION_LINES = {
  todo: {
    add_todo: ["Now I'm adding the to-do.", "Jetzt trage ich das To-do ein."],
    complete_todo: ["Now I'm ticking off the to-do.", "Jetzt hake ich das To-do ab."],
    "*": ["Now I'm looking at your to-dos.", "Jetzt schaue ich mir deine To-dos an."],
  },
  calendar: {
    add_event: ["Now I'm putting it in your calendar.", "Jetzt trage ich das in deinen Kalender ein."],
    "*": ["Now I'm checking your calendar.", "Jetzt schaue ich in deinen Kalender."],
  },
  watchlist: {
    add: ["Now I'm adding it to your watchlist.", "Jetzt setze ich das auf deine Watchlist."],
    remove: ["Now I'm taking it off your watchlist.", "Jetzt nehme ich das von deiner Watchlist."],
    suggest: ["Now I'm looking for something to watch.", "Jetzt suche ich etwas zum Anschauen."],
    "*": ["Now I'm checking your watchlist.", "Jetzt schaue ich in deine Watchlist."],
  },
  tuwel: {
    submit_assignment: ["Now I'm uploading your submission to TUWEL.", "Jetzt lade ich deine Abgabe in TUWEL hoch."],
    download: ["Now I'm downloading the files from TUWEL.", "Jetzt lade ich die Dateien aus TUWEL herunter."],
    tick_examples: ["Now I'm ticking the examples in TUWEL.", "Jetzt kreuze ich die Beispiele in TUWEL an."],
    grade_assignment: ["Now I'm entering the grade in TUWEL.", "Jetzt trage ich die Bewertung in TUWEL ein."],
    attendance: ["Now I'm handling the attendance in TUWEL.", "Jetzt kümmere ich mich um die Anwesenheit in TUWEL."],
    "*": ["Now I'm checking TUWEL.", "Jetzt schaue ich in TUWEL nach."],
  },
  "govee-light": {
    set_light_alarm: ["Now I'm setting the light alarm.", "Jetzt stelle ich den Lichtwecker."],
    cancel_light_alarm: ["Now I'm turning off the light alarm.", "Jetzt schalte ich den Lichtwecker aus."],
    get_light: ["Now I'm checking the light.", "Jetzt schaue ich nach dem Licht."],
    get_light_alarm: ["Now I'm checking the light alarm.", "Jetzt schaue ich nach dem Lichtwecker."],
    "*": ["Now I'm switching the light.", "Jetzt schalte ich das Licht."],
  },
  duck: {
    "*": ["Now I'm asking the duck.", "Jetzt frage ich die Ente."],
  },
  neopen: {
    "*": ["Now I'm fetching what you wrote with the pen.", "Jetzt hole ich, was du mit dem Stift geschrieben hast."],
  },
};

const pair = (en, de) => ({ en, de });

function extensionLine(args) {
  const id = String(args?.extension || "").trim();
  const action = String(args?.action || "").trim();
  const lines = EXTENSION_LINES[id];
  const hit = lines && (lines[action] || lines["*"]);
  if (hit) return pair(hit[0], hit[1]);
  const name = id.replace(/[_-]+/g, " ").trim();
  return name
    ? pair(`Now I'm asking the ${name} extension.`, `Jetzt frage ich die Erweiterung ${name}.`)
    : pair("Now I'm using an extension.", "Jetzt nutze ich eine Erweiterung.");
}

/**
 * The line for one tool step ({ en, de }), or null for a step not worth a word (bookkeeping
 * the user never sees, such as the agent's own to-do list).
 */
export function spokenStep(name, args) {
  const n = String(name || "").trim();
  const lower = n.toLowerCase();
  const mcp = /^mcp__([^_]+(?:_[^_]+)*?)__(.+)$/.exec(n);
  if (mcp) {
    const [, server, tool] = mcp;
    if (server === "extensions") {
      if (tool === "run") return extensionLine(args);
      return pair("Now I'm checking your extensions.", "Jetzt schaue ich mir deine Erweiterungen an.");
    }
    if (server === "docs") {
      if (tool === "create_pdf") return pair("Now I'm making the PDF.", "Jetzt erstelle ich das PDF.");
      if (tool === "split_pdf") return pair("Now I'm splitting the PDF.", "Jetzt teile ich das PDF auf.");
      return pair("Now I'm looking in your documents.", "Jetzt schaue ich in deinen Dokumenten nach.");
    }
    if (server === "canvas") return pair("Now I'm looking at your page.", "Jetzt schaue ich mir deine Seite an.");
    if (server === "learning") return pair("Now I'm updating your learning notes.", "Jetzt aktualisiere ich deine Lernnotizen.");
    return pair("Now I'm using a tool.", "Jetzt nutze ich ein Werkzeug.");
  }
  if (lower === "todowrite" || lower === "exitplanmode" || lower === "toolsearch") return null;
  if (lower === "bash" || lower.includes("shell")) return pair("Now I'm running a command.", "Jetzt führe ich einen Befehl aus.");
  if (lower === "read" || lower === "notebookread") return pair("Now I'm reading a file.", "Jetzt lese ich eine Datei.");
  if (lower === "write") return pair("Now I'm writing a file.", "Jetzt schreibe ich eine Datei.");
  if (lower === "edit" || lower === "multiedit" || lower === "notebookedit") return pair("Now I'm editing a file.", "Jetzt bearbeite ich eine Datei.");
  if (lower === "grep" || lower === "glob") return pair("Now I'm searching the files.", "Jetzt durchsuche ich die Dateien.");
  if (lower === "websearch") return pair("Now I'm searching the web.", "Jetzt suche ich im Internet.");
  if (lower === "webfetch") return pair("Now I'm reading a web page.", "Jetzt lese ich eine Webseite.");
  if (lower === "task" || lower === "agent") return pair("Now I'm handing part of it to a helper.", "Jetzt gebe ich einen Teil an einen Helfer ab.");
  return pair("Now I'm working on it.", "Jetzt arbeite ich daran.");
}
