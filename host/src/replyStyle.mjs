/**
 * Short answers (the app's "Short answers" switch, next to Voice mode): each /chat message
 * says whether it is on, so the note goes with that one message's prompt and the chat can
 * switch it on and off as it goes. A note in the prompt, not the system prompt, so the
 * cached prefix of the conversation stays the same either way.
 */

/**
 * The prompt's note for a reply kept short; "" when the switch is off. {@code spoken}: voice
 * mode will read the reply aloud, so it should also be easy to listen to.
 */
export function shortNote({ short = false, spoken = false } = {}) {
  if (short !== true) return "";
  const lines = [
    "[Inkside short answers: the user switched on short answers. Keep this reply as short as it can be while still answering:",
    "usually one to three sentences, the answer first; no preamble, no recap of the question, no closing offers or follow-up questions.",
    "Give the steps or details only when they are asked for, or the task cannot be done without them (code or a file you were asked to write is not shortened).",
  ];
  if (spoken === true) {
    lines.push(
      "Voice mode reads this reply aloud: plain spoken sentences, no tables, headings, bullet lists or code blocks; say a formula in words when it is short.",
    );
  }
  return "\n\n" + lines.join("\n") + "]";
}
