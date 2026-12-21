#!/usr/bin/env python3
"""Check local file targets in Markdown and HTML links."""
from pathlib import Path
import re
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[2]
MARKDOWN_LINK = re.compile(r"!?\[[^\]]*\]\((<[^>]+>|[^)\s]+)(?:\s+[^)]*)?\)")
HTML_LINK = re.compile(r"""(?:href|src)\s*=\s*["']([^"']+)["']""", re.IGNORECASE)
SKIP_DIRS = {".git", ".worktrees", ".idea", "node_modules", "build", "dist"}


def source_files():
    for path in ROOT.rglob("*"):
        if not path.is_file() or any(part in SKIP_DIRS for part in path.parts):
            continue
        if path.suffix.lower() in {".md", ".html"}:
            yield path


def targets(text):
    for match in MARKDOWN_LINK.finditer(text):
        target = match.group(1).strip("<>")
        yield target
    yield from HTML_LINK.findall(text)


def main():
    errors = []
    for source in source_files():
        try:
            text = source.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        source_parts = source.relative_to(ROOT).parts
        if source_parts[:3] == ("docs", "site", "docs"):
            link_base = ROOT / "docs"
        elif source_parts[:2] == ("docs", "site"):
            link_base = ROOT
        else:
            link_base = source.parent
        for target in targets(text):
            parsed = urlsplit(target)
            if parsed.scheme or parsed.netloc or not parsed.path or parsed.path.startswith("/"):
                continue
            if source_parts[:2] == ("docs", "site") and parsed.path == "site.css":
                local = (ROOT / "docs/site/site.css").resolve()
            elif source_parts[:3] == ("docs", "site", "docs") and parsed.path == "../site.css":
                local = (ROOT / "docs/site/site.css").resolve()
            else:
                local = (link_base / unquote(parsed.path)).resolve()
            if not local.exists():
                errors.append(f"{source.relative_to(ROOT)}: missing link target {target}")
    if errors:
        print("\n".join(errors))
        return 1
    print("Documentation links are valid.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
