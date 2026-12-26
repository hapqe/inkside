/**
 * Editing a message the user already sent: the agent's conversation is taken back to just
 * before that message, so the edited text replaces it (and everything after it) in what the
 * agent remembers too — not only on the tablet.
 *
 * The device names the edited turn by its text as it showed it, and how many of its own
 * messages came after it. The session's user prompts are matched against that: a prompt
 * built by the host ends with "User request:\n<message>" (the lean prompt with the message
 * itself), so the text is searched for in each prompt. Of several matches (a message sent
 * twice), the one whose place from the end is closest to `after` wins. A retry right
 * before it with the same text (a send that failed and went again) goes too.
 *
 * Pure (no SDK): planRewind takes the session's messages as getSessionMessages returns them.
 */

/** Text of a session user message that is a prompt (not a tool result, not a marker); else null. */
export function promptText(m) {
  if (!m || m.type !== "user" || m.parent_tool_use_id) return null;
  const c = m.message && m.message.content;
  let text = null;
  if (typeof c === "string") text = c;
  else if (Array.isArray(c)) {
    if (c.some((b) => b && b.type === "tool_result")) return null;
    const parts = c.filter((b) => b && b.type === "text").map((b) => String(b.text || ""));
    // An images-only prompt is still a prompt.
    text = parts.length ? parts.join("\n") : c.some((b) => b && b.type === "image") ? "" : null;
  }
  if (text == null) return null;
  const t = text.trim();
  // Markers the CLI writes as user entries: an interrupt, a local command, a notification.
  if (/^\[Request interrupted/.test(t) || /^<(command-|local-command|task-notification|system-reminder)/.test(t)) {
    return null;
  }
  return text;
}

function norm(s) {
  return String(s || "").replace(/\r\n?/g, "\n").replace(/[ \t]+/g, " ").trim();
}

/** True when an assistant message with text lies between list[from] and list[to]. */
function answered(list, from, to) {
  for (let i = from + 1; i < to; i++) {
    const m = list[i];
    if (!m || m.type !== "assistant") continue;
    const c = m.message && m.message.content;
    if (typeof c === "string" ? c.trim() : Array.isArray(c) && c.some((b) => b && b.type === "text" && String(b.text || "").trim())) {
      return true;
    }
  }
  return false;
}

/** What the device said in a prompt: after the host's "User request:" line when there is one. */
function requestPart(text) {
  const t = String(text || "");
  const i = t.lastIndexOf("User request:\n");
  return i >= 0 ? t.slice(i + "User request:\n".length) : t;
}

/**
 * Where to cut the session so the edited turn and everything after it are gone.
 *
 * @param {Array<{type: string, uuid: string, message: any, parent_tool_use_id?: string|null}>} messages
 * @param {{ text?: string, after?: number }} edit the edited message as shown, and how many
 *   messages the device shows after it
 * @returns {{ action: "fork", upTo: string, dropped: number }
 *   | { action: "fresh", dropped: number }
 *   | { action: "none", reason: string }}
 *   fork: keep the session up to and including `upTo`; fresh: the edited turn was the first,
 *   start a new session; none: the turn is not there (already rewound, or never arrived).
 */
export function planRewind(messages, edit) {
  const list = Array.isArray(messages) ? messages : [];
  const after = Math.max(0, Math.floor(Number(edit && edit.after) || 0));
  const want = norm(edit && edit.text);
  /** Indexes into `list` of the user prompts, in order. */
  const prompts = [];
  for (let i = 0; i < list.length; i++) {
    if (promptText(list[i]) != null) prompts.push(i);
  }
  if (!prompts.length) return { action: "none", reason: "the conversation has no messages" };

  let pick = -1;
  if (want) {
    let best = Infinity;
    for (let p = 0; p < prompts.length; p++) {
      const said = norm(requestPart(promptText(list[prompts[p]])));
      if (!said.includes(want)) continue;
      const fromEnd = prompts.length - 1 - p;
      const d = Math.abs(fromEnd - after);
      // Ties go to the later one: the device's view is of the end of the conversation.
      if (d <= best) {
        best = d;
        pick = p;
      }
    }
    if (pick < 0) return { action: "none", reason: "the message is not in the conversation" };
  } else {
    // Nothing to match (an images-only message): by position alone.
    pick = prompts.length - 1 - after;
    if (pick < 0) return { action: "none", reason: "the conversation is shorter than the chat" };
  }
  // The same message right before it that got no answer (a failed send that went again) is
  // the same turn.
  const pickedText = norm(requestPart(promptText(list[prompts[pick]])));
  while (
    pick > 0 &&
    norm(requestPart(promptText(list[prompts[pick - 1]]))) === pickedText &&
    !answered(list, prompts[pick - 1], prompts[pick])
  ) {
    pick--;
  }

  const dropped = prompts.length - pick;
  const at = prompts[pick];
  if (at === 0) return { action: "fresh", dropped };
  return { action: "fork", upTo: list[at - 1].uuid, dropped };
}
