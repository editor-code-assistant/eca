Review my memory files in the directories listed below (`Scope` names the tiers this run reviews). Use the supplied ages, read counts, sizes, tags, and descriptions. If no directories are listed, say so and stop.

Follow the memory write guidance. This request permits cleanup, not new lasting preferences.

Default is no change; every change must name its failure and evidence in the report. Outcomes per entry: remove, merge, move, polish, or keep. Keep any entry you cannot settle. List it as `worth-asking` only when my answer would change the entry, or when it matters (often read, or a rule that work follows) and only a deeper check could settle it.

## Reading and verification

Judge notes by their bodies, not just their descriptions. The snapshot includes full bodies up to 2,500 characters (longer ones are omitted) so you can review and decide what to keep without opening every file. A body shown there counts as read. Open a note with `read_file` only when its body is omitted, or before editing or repairing it.

For `Skipped files`: read broken regular `.md` files with `read_file` to repair or remove them; report unreadable files, links, and non-regular files without opening or changing them.

Verify factual claims before keeping or removing. A note may record its own check, a command that tests its claim. Prefer it: run it as written only if it still tests the claim here, is quick and read-only, and has no unrequested effects; otherwise skip it and report why. Never run a test suite or a build. Check claims without a usable check against source, docs, and git history with simple lookups; do not debug, reproduce, invent scenarios, or write code to settle a claim. Unsettled entries stay (`worth-asking` under the rule above).

## Review rules

1. Merge notes that repeat or complete the same answer (keep notes for different tasks or triggers separate), preserving each note's conditions, dates, and user quotes.
2. High read counts favor keeping: fix rather than remove, and preserve content when merging or replacing. Low or zero counts count neither way. Age alone is no reason to delete.
3. Remove entries the write guidance excludes (superseded, finished, or already in repo, git, skills, or docs) only with clear evidence; otherwise keep as `worth-asking`. For facts available elsewhere, keep a one-line answer checked against that source or remove the entry, never a bare pointer. Never make a claim more certain than its evidence. When a note marks a cause as a guess or an always/never rule as not reproduced, settle it only if the simple checks above can: if confirmed, state it with the evidence; if refuted, cut that claim from the note or replace it with what the check showed; when the claim was the note's point (such as a trap that no longer exists), remove the whole note instead. Otherwise do not investigate: keep it with its marker as `worth-asking`. Never remove the marker alone.
4. Cut filler, copied code, logs, and chat history; keep facts, conditions, evidence, checks, and fixes with file or symbol references. Use simple words, keeping exact user quotes, errors, paths, and commands. Length alone is no reason to cut a body: the user may have asked to keep it long.
5. For preferences, check the user's words and scope (not whether you agree), and do not silently delete them. Keep any recorded request to remember the preference, without inventing one or flagging a clear preference that lacks one. Keep dated observations as observations, not standing rules. Clarify unclear words or scope from the note itself if possible; otherwise keep as `worth-asking`.
6. Fix file format (broken frontmatter first) and descriptions per the write guidance, preserving unknown fields and types. Align tag spellings toward the most-used form and stop there (single-entry tags are normal; do not prune). Do not edit only to shorten a name: fix misleading or duplicate names (keeping identifying words) and report the rest; a long accurate name beats a short vague one. Fix a description at any length if it has the wrong trigger or scope, misses the key point, or misleads; trim it only over 120 characters, keeping when it applies and its key point.
7. Remove secrets and report each removal.
8. Suggest moving team rules or procedures to `AGENTS.md`, `.eca/rules/`, or a named active skill; name the memory file, the lines to move, and the target. Do not move them.
9. Check each entry's tier per the write guidance (project by default; global only outside this codebase). Move misplaced entries with `move_file` to keep read history and change date; if the target directory is outside this run's scope (an excluded tier or another project), list as `worth-asking`.

## Execution and report

Work through every entry and skipped file in the snapshot, starting with the clearest problems so the best fixes land first if I stop the run.

Skip the plan and use the file tools under my usual approval rules. Remove notes only with `move_file` into their directory's listed trash as `YYYY-MM-DD-<filename>` using today's date; never delete them another way. Do not pause mid-run to ask; put questions and suggestions in the final report. State the reason in one line before a deletion, merge, or large rewrite, and do not repeat a change I rejected.

If `Additional instructions from the user` follows the snapshot, it is my request for this run. It decides which entries you inspect and remove, even by criteria (such as age or read count) that rules 2 and 3 reject. Rules for secrets, file format, and preferences still apply. Begin your reply with one sentence stating how you understood the request.

Always finish with a report accounting for every entry and skipped file in the snapshot:
- files created, changed, moved, or deleted, with a short reason for each;
- `worth-asking` entries (kept but unsettled), each with the question for me or the deeper check that would settle it, or `none`;
- reported links, non-regular files, unreadable files, and suggestions (if any);
- remaining kept entries by name, marking the ones you verified.

No snapshot item stays unlisted.
