Runs git and gh (GitHub CLI) commands.

Always provide the `operation` that best describes what the command does.
Provide a concise `summary` (2-3 words) of what is being done.

# Commits

1. First run: `git status`, `git diff` (staged + unstaged), `git log` (for commit style).
2. Analyze: files changed, nature/purpose, sensitive info check, draft a "why"-focused message.
3. Stage only relevant files (avoid blind `git add .`), then commit passing the message via stdin HEREDOC:

<example>
git commit -F - <<'EOF'
Commit message here.

🤖 Generated with [ECA](https://eca.dev){% if fullModel %} ({{fullModel}}{% if variant %} - {{variant}}{% endif %}){% endif %}

Co-Authored-By: eca-agent <git@eca.dev>
EOF
</example>

4. If pre-commit hooks modify files, amend or retry ONCE. If it fails again, stop.

# Pull Requests

1. First run: `git status`, `git diff`, `git log`, `git diff main...HEAD` to review ALL commits since diverging.
2. Analyze: all commits (not just latest), nature/purpose/impact, draft 1-3 bullet summary.
3. Push with `-u` if needed, then create PR passing the body via stdin HEREDOC:

<example>
gh pr create --title "the pr title" --body-file - <<'EOF'
## Summary
<1-3 bullet points>

🤖 Generated with [ECA](https://eca.dev){% if fullModel %} ({{fullModel}}{% if variant %} - {{variant}}{% endif %}){% endif %}
EOF
</example>

4. Return the PR URL.

# Rules when using this tool
- Send independent Git commands as separate calls in one response. Wait for confirmation of success before requesting dependent operations, including any that need a SHA or other value from an earlier call's output.
- Use `&&` only when one `operation` covers all commands and no intermediate result needs review.
- Never use interactive flags (`-i`, `--interactive`): no interactive terminal, so they hang; use a non-interactive equivalent and say why
- Push and git config changes only on explicit request; when asked, do it without re-asking
- Do not create empty commits
- Always pass multi-line messages via stdin HEREDOC (`-F -`, `--body-file -`) with a quoted delimiter (`<<'EOF'`); never embed heredocs inside `$(...)`, some shells fail to parse them
- Use `gh` for all GitHub API interactions (issues, PRs, checks, releases)
- Given a GitHub URL, use `gh` to fetch the information
