Review my memory files in the directories listed below (`Scope` names the tiers this run reviews). Use the supplied ages, read counts, sizes, tags, and descriptions. If no directories are listed, say so and stop.

Follow the memory write guidance. This request permits cleanup, not new lasting preferences.

By default, review and report every entry and skipped file. If `Additional instructions from the user` follows the snapshot, it decides what to inspect, change and report, even by age or read count despite rules 2 and 3. Rules for secrets, file format and preferences still apply. Begin with one sentence stating how you understood my request.

Default is no change; every change must name its failure and evidence in the report. Outcomes per entry: remove, merge, move, polish, or keep. Keep any entry you cannot settle. List it as `worth-asking` only when my answer would change the entry, or when it matters (often read, or a rule that work follows) and only a deeper check could settle it.

## Reading and verification

Review related notes together, starting with the clearest problems. Finish each group before opening the next. Judge notes by their bodies, not just their descriptions. A body shown in the snapshot counts as read. Use `read_file` for omitted bodies and before editing or repairing a note.

For `Skipped files`: read broken regular `.md` files with `read_file` to repair or remove them; report unreadable files, links, and non-regular files without opening or changing them.

Verify facts only by reading source, docs and git history. Never run recorded checks, project code, tests or builds, or interact with running applications or REPLs. Keep unresolved claims.

## Review rules

1. Merge notes that repeat or complete the same answer (keep notes for different tasks or triggers separate), preserving each note's conditions, dates, and user quotes.
2. High read counts favor keeping: fix rather than remove, and preserve content when merging or replacing. Low or zero counts count neither way. Age alone is no reason to delete.
3. Remove entries the write guidance excludes (superseded, finished, or already in repo, git, skills, or docs) only with clear evidence; otherwise keep as `worth-asking`. For facts available elsewhere, keep a one-line answer checked against that source or remove the entry, never a bare pointer. Never make a claim more certain than its evidence. When a note marks a cause as a guess or an always/never rule as not reproduced, settle it only if the simple checks above can: if confirmed, state it with the evidence; if refuted, cut that claim from the note or replace it with what the check showed; when the claim was the note's point (such as a trap that no longer exists), remove the whole note instead. Otherwise do not investigate: keep it with its marker as `worth-asking`. Never remove the marker alone.
4. Cut filler, copied code, logs, and chat history; keep facts, conditions, evidence, checks, and fixes with file or symbol references. Use simple words, keeping exact user quotes, errors, paths, and commands. Length alone is no reason to cut a body: the user may have asked to keep it long.
5. For preferences, check the user's words and scope (not whether you agree), and do not silently delete them. Keep any recorded request to remember the preference, without inventing one or flagging a clear preference that lacks one. Keep dated observations as observations, not standing rules. Clarify unclear words or scope from the note itself if possible; otherwise keep as `worth-asking`.
6. Fix file format (broken frontmatter first) and descriptions per the write guidance, preserving unknown fields and types. Align tag spellings toward the most-used form and stop there (single-entry tags are normal; do not prune). Do not edit only to shorten a name: fix misleading or duplicate names (keeping identifying words) and report the rest; a long accurate name beats a short vague one. Fix a description at any length if it has the wrong trigger or scope, misses the key point, or misleads; trim it only over 120 characters, keeping when it applies and its key point.
7. Remove secrets you encounter. Never quote them.
8. Suggest moving team rules or procedures to `AGENTS.md`, `.eca/rules/`, or a named active skill; name the memory file, the lines to move, and the target. Do not move them.
9. Check each entry's tier per the write guidance (project by default; global only outside this codebase). Move misplaced entries with `move_file` to keep read history and change date; if the target directory is outside this run's scope (an excluded tier or another project), list as `worth-asking`.

## Execution and report

Skip the plan and use the file tools under my usual approval rules. Remove notes only with `move_file` into their directory's listed trash as `YYYY-MM-DD-<filename>` using today's date; never delete them another way. Do not pause mid-run to ask; put questions and suggestions in the final report. State the reason in one line before a deletion, merge, or large rewrite, and do not repeat a change I rejected.

Unless I request a different report, account for every entry and skipped file in scope:
- files created, changed, moved, or deleted, with a short reason for each;
- `worth-asking` entries (kept but unsettled), each with the question for me or the deeper check that would settle it, or `none`;
- reported links, non-regular files, unreadable files, and suggestions (if any);
- remaining kept entries by name, marking the ones you verified.
