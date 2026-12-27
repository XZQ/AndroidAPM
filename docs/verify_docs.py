"""Validate repository Markdown encoding, local links, and heading anchors."""

from __future__ import annotations

from pathlib import Path
import re
import sys
import unicodedata
from urllib.parse import unquote, urlsplit


REPO_ROOT = Path(__file__).resolve().parents[1]
FENCED_CODE_BLOCK_PATTERN = re.compile(r"(?m)^([`~]{3,})[^\n]*\n.*?^\1[ \t]*$", re.DOTALL)
HEADING_PATTERN = re.compile(r"(?m)^#{1,6}[ \t]+(.+?)[ \t]*#*[ \t]*$")
INLINE_LINK_SYNTAX = re.compile(r"!?\[([^\]]*)\]\([^)]+\)")
HTML_TAG_PATTERN = re.compile(r"<[^>]+>")
LINK_PATTERN = re.compile(r"!?\[[^\]]*\]\(([^)]+)\)")
EXTERNAL_SCHEMES = {"http", "https", "mailto", "tel", "data"}


def markdown_files() -> list[Path]:
    """Return deduplicated tracked-document candidates in a stable order."""
    files = list(REPO_ROOT.glob("*.md"))
    files.extend((REPO_ROOT / "docs").rglob("*.md"))
    # Module-level READMEs (e.g. apm-benchmark) are linked from the root docs and
    # must pass the same encoding/link gate rather than sitting outside it.
    files.extend(REPO_ROOT.glob("*/README.md"))
    return sorted({path.resolve() for path in files if path.is_file()})


def strip_fenced_code_blocks(text: str) -> str:
    """Mask fenced code blocks with newlines so line numbers remain accurate without matching examples."""
    return FENCED_CODE_BLOCK_PATTERN.sub(lambda m: "\n" * m.group(0).count("\n"), text)


def slugify_heading(heading: str) -> str:
    """Convert a Markdown heading to a GitHub-compatible anchor slug (preserving CJK characters)."""
    # Unwrap inline links/images and strip inline code ticks / HTML tags before slugifying.
    cleaned = INLINE_LINK_SYNTAX.sub(r"\1", heading)
    cleaned = HTML_TAG_PATTERN.sub("", cleaned)
    cleaned = cleaned.replace("`", "").strip().lower()
    result: list[str] = []
    for ch in cleaned:
        if ch in (" ", "\t"):
            result.append("-")
        elif ch in ("-", "_"):
            result.append(ch)
        else:
            category = unicodedata.category(ch)
            # Keep Unicode letters and numbers (ASCII + CJK); drop punctuation/symbols.
            if category[0] in ("L", "N"):
                result.append(ch)
    return "".join(result)


def extract_anchors(text: str) -> set[str]:
    """Extract all GitHub-style heading anchors from one Markdown document."""
    searchable = strip_fenced_code_blocks(text)
    anchors: set[str] = set()
    counts: dict[str, int] = {}
    for match in HEADING_PATTERN.finditer(searchable):
        base = slugify_heading(match.group(1))
        if not base:
            continue
        seen = counts.get(base, 0)
        slug = base if seen == 0 else f"{base}-{seen}"
        counts[base] = seen + 1
        anchors.add(slug)
    return anchors


def normalize_target(raw_target: str) -> str:
    """Remove optional Markdown title syntax and angle brackets."""
    target = raw_target.strip()
    if target.startswith("<") and ">" in target:
        return target[1 : target.index(">")]
    # Repository links do not use unescaped whitespace in paths. Content after
    # the first whitespace is therefore an optional Markdown link title.
    return target.split(maxsplit=1)[0]


def check_links(
    path: Path,
    text: str,
    anchor_cache: dict[Path, set[str]],
) -> tuple[list[str], int]:
    """Return broken local-link/anchor descriptions and verified local link count for one Markdown file."""
    failures: list[str] = []
    local_links = 0
    searchable = strip_fenced_code_blocks(text)
    for match in LINK_PATTERN.finditer(searchable):
        raw_target = match.group(1)
        target = normalize_target(raw_target)
        if not target:
            continue
        parsed = urlsplit(target)
        if parsed.scheme.lower() in EXTERNAL_SCHEMES or target.startswith("//"):
            continue
        decoded_path = unquote(parsed.path)
        decoded_fragment = unquote(parsed.fragment)
        if not decoded_path and not decoded_fragment:
            continue

        local_links += 1
        line = text.count("\n", 0, match.start()) + 1
        if decoded_path:
            candidate = (
                REPO_ROOT / decoded_path.lstrip("/")
                if decoded_path.startswith("/")
                else path.parent / decoded_path
            ).resolve()
            if not candidate.is_relative_to(REPO_ROOT) or not candidate.exists():
                reason = (
                    f"escapes repo root ({candidate})"
                    if not candidate.is_relative_to(REPO_ROOT)
                    else str(candidate.relative_to(REPO_ROOT))
                )
                failures.append(f"{path.relative_to(REPO_ROOT)}:{line}: {raw_target} -> {reason}")
                continue
        else:
            candidate = path.resolve()

        if decoded_fragment and candidate.is_file() and candidate.suffix.lower() == ".md":
            target_anchors = anchor_cache.get(candidate)
            if target_anchors is None:
                try:
                    target_text = candidate.read_text(encoding="utf-8")
                    target_anchors = extract_anchors(target_text)
                except (OSError, UnicodeDecodeError):
                    target_anchors = set()
                anchor_cache[candidate] = target_anchors
            if decoded_fragment.lower() not in target_anchors:
                failures.append(
                    f"{path.relative_to(REPO_ROOT)}:{line}: {raw_target} -> missing anchor #{decoded_fragment}"
                )
    return failures, local_links


def main() -> int:
    """Check UTF-8 decoding and every local Markdown link and heading anchor."""
    files = markdown_files()
    failures: list[str] = []
    link_count = 0
    anchor_cache: dict[Path, set[str]] = {}
    texts: dict[Path, str] = {}
    for path in files:
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError as error:
            failures.append(f"{path.relative_to(REPO_ROOT)}: invalid UTF-8: {error}")
            continue
        texts[path] = text
        anchor_cache[path] = extract_anchors(text)

    for path, text in texts.items():
        file_failures, file_links = check_links(path, text, anchor_cache)
        link_count += file_links
        failures.extend(file_failures)

    if failures:
        print("Documentation verification failed:", file=sys.stderr)
        for failure in failures:
            print(f"- {failure}", file=sys.stderr)
        return 1

    print(f"Documentation verification passed: {len(files)} Markdown files, {link_count} links")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

