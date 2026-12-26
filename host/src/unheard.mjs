/**
 * Chat messages the agent never got: one stopped before it
 * ran. The next message often builds on it, so it goes along with that one as context (handleChatRequest in server.mjs).
 */

/** How many messages the agent never got are carried to the next one, at most. */
const MAX_UNHEARD = 3;

/**
 * The chat's messages before this one that never reached the agent: the last turn if it was
 * stopped before it ran or failed before it ran, with those
 * that it carried itself. [] when the last turn reached the agent.
 * @returns {{ text: string, why: string, at: number }[]}
 */
export function unheardBefore(prev) {
  if (!prev || prev.reached !== false || !String(prev.request || "").trim()) return [];
  const why = prev.status === "cancelled"
      ? "stopped by the user before it reached you"
      : "it never reached you (an error on the way)";
  return [...(Array.isArray(prev.unheard) ? prev.unheard : []), { text: String(prev.request), why, at: prev.startedAt || 0 }]
    .slice(-MAX_UNHEARD);
}

/** The prompt's note about them: context for what the new message refers to, nothing to answer. */
export function unheardNote(list) {
  if (!Array.isArray(list) || !list.length) return "";
  const lines = list.map((u) => `- "${String(u.text).replace(/\s+/g, " ").trim()}" (${u.why})`).join("\n");
  return (
    "\n\n[Earlier in this chat the user wrote these messages, which you did not get at the time:\n" +
    lines +
    "\nThe message above may refer to them (\"also as a to-do\", \"do that\"): read it with them in mind. " +
    "Do not answer them on their own; use it only to understand the new message.]"
  );
}
