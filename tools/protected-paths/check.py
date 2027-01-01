#!/usr/bin/env python3
"""保護パス検査。

PR の変更（base に対する変更ファイル一覧とパッチ）を GitHub API から取得し、
保護対象パスへの変更と既存テストの削除・無効化を検知する。検知した場合は、
リポジトリ所有者の承認コメント（``protected-path-approval: <diff-hash>``）が
現在の diff に対応しているときだけ成功とする。

この検査は pull_request_target から base 側のコードとして実行される前提であり、
PR head のファイルを読み込んだり実行したりしない。入力は GitHub API の
メタデータとパッチ（文字列として扱うだけ）に限る。

標準ライブラリのみを使う。
"""

from __future__ import annotations

import argparse
import dataclasses
import hashlib
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Callable, Iterable, Sequence

APPROVAL_RE = re.compile(r"^\s*protected-path-approval:\s*([0-9a-f]{64})\s*$", re.MULTILINE)
HASH_VERSION = "protected-paths-diff-v1"
DEFAULT_DEFINITION = Path(__file__).resolve().parents[2] / ".github" / "protected-paths.txt"
API_ROOT = "https://api.github.com"
# GitHub の「PR の変更ファイル一覧」API が返せる上限
FILES_API_LIMIT = 3000

KNOWN_SECTIONS = (
    "protected",
    "test-paths",
    "disable-markers",
    "disable-scan-exclude",
    "low-risk-docs",
    "low-risk-strings",
)


# ---------------------------------------------------------------------------
# 定義ファイル
# ---------------------------------------------------------------------------


@dataclasses.dataclass(frozen=True)
class Definition:
    protected: tuple[str, ...]
    test_paths: tuple[str, ...]
    disable_markers: tuple[re.Pattern[str], ...]
    disable_scan_exclude: tuple[str, ...]
    low_risk_docs: tuple[str, ...]
    low_risk_strings: tuple[str, ...]


def parse_definition(text: str) -> Definition:
    sections: dict[str, list[str]] = {name: [] for name in KNOWN_SECTIONS}
    current: str | None = None
    for lineno, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("[") and line.endswith("]"):
            name = line[1:-1].strip()
            if name not in sections:
                raise ValueError(f"定義ファイル {lineno} 行目: 未知の節 [{name}]")
            current = name
            continue
        if current is None:
            raise ValueError(f"定義ファイル {lineno} 行目: 節の外にパターンがある")
        sections[current].append(line)
    if not sections["protected"]:
        raise ValueError("定義ファイルに [protected] のパターンが無い")
    markers = []
    for pattern in sections["disable-markers"]:
        try:
            markers.append(re.compile(pattern))
        except re.error as exc:
            raise ValueError(f"[disable-markers] の正規表現が不正: {pattern!r}: {exc}") from exc
    return Definition(
        protected=tuple(sections["protected"]),
        test_paths=tuple(sections["test-paths"]),
        disable_markers=tuple(markers),
        disable_scan_exclude=tuple(sections["disable-scan-exclude"]),
        low_risk_docs=tuple(sections["low-risk-docs"]),
        low_risk_strings=tuple(sections["low-risk-strings"]),
    )


def load_definition(path: Path) -> Definition:
    return parse_definition(path.read_text(encoding="utf-8"))


# ---------------------------------------------------------------------------
# パスの照合
# ---------------------------------------------------------------------------

_GLOB_CACHE: dict[str, re.Pattern[str]] = {}


def glob_to_regex(pattern: str) -> re.Pattern[str]:
    cached = _GLOB_CACHE.get(pattern)
    if cached is not None:
        return cached
    pat = pattern.lstrip("/")
    out = []
    i = 0
    n = len(pat)
    while i < n:
        if pat.startswith("**/", i):
            out.append("(?:[^/]+/)*")
            i += 3
        elif pat.startswith("/**", i) and i + 3 == n:
            out.append("/.+")
            i += 3
        elif pat.startswith("**", i):
            out.append(".*")
            i += 2
        elif pat[i] == "*":
            out.append("[^/]*")
            i += 1
        elif pat[i] == "?":
            out.append("[^/]")
            i += 1
        else:
            out.append(re.escape(pat[i]))
            i += 1
    compiled = re.compile("^" + "".join(out) + "$")
    _GLOB_CACHE[pattern] = compiled
    return compiled


def path_matches(path: str | None, patterns: Iterable[str]) -> str | None:
    """一致したパターンを返す。一致しなければ None。"""
    if not path:
        return None
    for pattern in patterns:
        if glob_to_regex(pattern).match(path):
            return pattern
    return None


# ---------------------------------------------------------------------------
# diff の扱い
# ---------------------------------------------------------------------------


def changed_lines(patch: str | None) -> list[str]:
    """パッチから追加・削除行だけを取り出す（ハンクヘッダの行番号は含めない）。"""
    if patch is None:
        return []
    return [line for line in patch.split("\n") if line[:1] in ("+", "-")]


def added_lines(patch: str | None) -> list[str]:
    return [line[1:] for line in changed_lines(patch) if line.startswith("+")]


def compute_diff_hash(files: Sequence[dict]) -> str:
    """変更ファイル一覧と各ファイルの追加・削除行から正規化ハッシュを作る。

    head SHA とハンクの行番号は含めない。したがって rebase で head が変わっても、
    変更の中身が同じならハッシュは変わらない。パッチを取得できないファイル
    （バイナリや巨大な差分）は GitHub が返す blob SHA で内容を代表させる。
    """
    entries = []
    for f in files:
        patch = f.get("patch")
        entry = {
            "filename": f.get("filename", ""),
            "previous_filename": f.get("previous_filename") or "",
            "status": f.get("status", ""),
        }
        if patch is None:
            entry["blob"] = f.get("sha") or ""
        else:
            entry["changes"] = changed_lines(patch)
        entries.append(entry)
    entries.sort(key=lambda e: (e["filename"], e["previous_filename"]))
    canonical = json.dumps(
        {"version": HASH_VERSION, "files": entries},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------------------
# 判定
# ---------------------------------------------------------------------------


@dataclasses.dataclass(frozen=True)
class Finding:
    filename: str
    reason: str


def find_protected(files: Sequence[dict], definition: Definition) -> list[Finding]:
    findings = []
    for f in files:
        for key in ("filename", "previous_filename"):
            pattern = path_matches(f.get(key), definition.protected)
            if pattern is not None:
                label = "変更" if key == "filename" else "移動元"
                findings.append(Finding(f[key], f"保護対象（{label}、パターン `{pattern}`）"))
                break
    return findings


def find_test_tampering(files: Sequence[dict], definition: Definition) -> list[Finding]:
    """既存テストの削除と無効化の追加を検知する（v1）。"""
    findings = []
    for f in files:
        name = f.get("filename", "")
        status = f.get("status", "")
        previous = f.get("previous_filename")
        in_tests = path_matches(name, definition.test_paths) is not None
        if status == "removed" and in_tests:
            findings.append(Finding(name, "テストファイルの削除"))
            continue
        if (
            status == "renamed"
            and path_matches(previous, definition.test_paths) is not None
            and not in_tests
        ):
            findings.append(Finding(name, f"テストファイルをテスト対象外へ移動（移動元 `{previous}`）"))
        if status == "removed":
            continue
        if f.get("patch") is None:
            if in_tests:
                findings.append(Finding(name, "テストファイルの差分を取得できず内容を確認できない"))
            continue
        if path_matches(name, definition.disable_scan_exclude) is not None:
            continue
        for line in added_lines(f.get("patch")):
            for marker in definition.disable_markers:
                if marker.search(line):
                    findings.append(Finding(name, f"テストの無効化の追加（`{marker.pattern}`）"))
                    break
            else:
                continue
            break
    return findings


@dataclasses.dataclass(frozen=True)
class LowRisk:
    low_risk: bool
    categories: tuple[str, ...]
    note: str


def classify_low_risk(
    files: Sequence[dict],
    definition: Definition,
    protected: Sequence[Finding],
    tampering: Sequence[Finding],
) -> LowRisk:
    """低リスク判定（v1 では参考情報のみ。成否や承認要否は変えない）。"""
    if protected:
        return LowRisk(False, (), "保護対象を含むため低リスクにしない")
    if tampering:
        return LowRisk(False, (), "既存テストの削除・無効化を含むため低リスクにしない")
    if not files:
        return LowRisk(False, (), "変更が無い")
    categories: set[str] = set()
    for f in files:
        name = f.get("filename", "")
        previous = f.get("previous_filename")
        status = f.get("status", "")
        if _all_paths_in(name, previous, definition.low_risk_docs):
            categories.add("文書")
        elif _all_paths_in(name, previous, definition.low_risk_strings):
            categories.add("文言リソース")
        elif status == "added" and path_matches(name, definition.test_paths) is not None:
            categories.add("テストの追加")
        else:
            return LowRisk(False, (), f"低リスクの区分に当たらない変更がある（`{name}`）")
    ordered = tuple(c for c in ("文書", "文言リソース", "テストの追加") if c in categories)
    return LowRisk(True, ordered, "低リスク（" + "・".join(ordered) + "のみ）")


def _all_paths_in(name: str, previous: str | None, patterns: Sequence[str]) -> bool:
    if path_matches(name, patterns) is None:
        return False
    return previous is None or path_matches(previous, patterns) is not None


@dataclasses.dataclass(frozen=True)
class Approval:
    found: bool
    comment_url: str | None
    stale_count: int
    ignored_other_accounts: int


def find_approval(comments: Sequence[dict], owner: str, diff_hash: str) -> Approval:
    """所有者アカウントの、現在の diff ハッシュと一致する承認コメントを探す。"""
    stale = 0
    others = 0
    for c in comments:
        hashes = APPROVAL_RE.findall(c.get("body") or "")
        if not hashes:
            continue
        user = c.get("user") or {}
        if user.get("login") != owner or user.get("type") != "User":
            others += 1
            continue
        if diff_hash in hashes:
            return Approval(True, c.get("html_url"), stale, others)
        stale += 1
    return Approval(False, None, stale, others)


@dataclasses.dataclass
class Result:
    success: bool
    diff_hash: str
    protected: list[Finding]
    tampering: list[Finding]
    low_risk: LowRisk
    approval: Approval | None
    errors: list[str]

    @property
    def needs_approval(self) -> bool:
        return bool(self.protected or self.tampering)


def evaluate(
    pr: dict,
    files: Sequence[dict],
    comments: Sequence[dict],
    definition: Definition,
    owner: str,
) -> Result:
    errors: list[str] = []
    expected = pr.get("changed_files")
    if not isinstance(expected, int) or expected != len(files) or len(files) >= FILES_API_LIMIT:
        errors.append(
            f"変更ファイル一覧を完全に取得できない（PR の changed_files={expected!r}、取得 {len(files)} 件）"
        )
    diff_hash = compute_diff_hash(files)
    protected = find_protected(files, definition)
    tampering = find_test_tampering(files, definition)
    low_risk = classify_low_risk(files, definition, protected, tampering)
    approval = None
    if protected or tampering:
        head_repo = ((pr.get("head") or {}).get("repo") or {}).get("full_name")
        base_repo = ((pr.get("base") or {}).get("repo") or {}).get("full_name")
        if not head_repo or head_repo != base_repo:
            errors.append("フォーク（または取得できないリポジトリ）からの PR では承認を照合しない")
            approval = Approval(False, None, 0, 0)
        else:
            approval = find_approval(comments, owner, diff_hash)
    success = not errors and (approval is None or approval.found)
    return Result(success, diff_hash, protected, tampering, low_risk, approval, errors)


# ---------------------------------------------------------------------------
# 結果の出力
# ---------------------------------------------------------------------------


def _code(text: str) -> str:
    cleaned = text.replace("`", "'").replace("\n", " ").replace("\r", " ")
    return f"`{cleaned}`"


def _md_finding(f: Finding) -> str:
    return f"- {_code(f.filename)}: {f.reason}"


def render_summary(result: Result, owner: str) -> str:
    lines = ["## 保護パス検査", ""]
    lines.append("結果: " + ("成功" if result.success else "失敗"))
    lines.append("")
    lines.append(f"現在の diff ハッシュ: `{result.diff_hash}`")
    lines.append("")
    if result.errors:
        lines.append("### 検査できない事情")
        lines.extend(f"- {e}" for e in result.errors)
        lines.append("")
    if result.protected:
        lines.append("### 保護対象への変更")
        lines.extend(_md_finding(f) for f in result.protected)
        lines.append("")
    if result.tampering:
        lines.append("### 既存テストの削除・無効化（v1 の機械検知）")
        lines.extend(_md_finding(f) for f in result.tampering)
        lines.append("")
    if result.needs_approval:
        lines.append("### 承認の照合")
        approval = result.approval
        if approval is not None and approval.found:
            lines.append(f"- 現在の diff に対応する承認あり: {approval.comment_url}")
        else:
            lines.append("- 現在の diff に対応する承認が無い。")
            lines.append(
                f"- 承認する場合は、{owner} アカウントで PR に次の1行を含むコメントを投稿し、この検査を再実行する:"
            )
            lines.append("")
            lines.append("```")
            lines.append(f"protected-path-approval: {result.diff_hash}")
            lines.append("```")
        if approval is not None and approval.stale_count:
            lines.append(f"- 古い diff への承認コメント {approval.stale_count} 件は無効として扱った。")
        if approval is not None and approval.ignored_other_accounts:
            lines.append(
                f"- 所有者以外のアカウントによる承認コメント {approval.ignored_other_accounts} 件は無効として扱った。"
            )
        lines.append("")
    else:
        lines.append("保護対象への変更と既存テストの削除・無効化は無い（承認の照合は不要）。")
        lines.append("")
    lines.append("### 低リスク判定（参考情報。成否と承認要否には影響しない）")
    lines.append(f"- {result.low_risk.note}")
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# GitHub API
# ---------------------------------------------------------------------------


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # noqa: D401
        return None


class GitHubClient:
    def __init__(self, token: str, api_root: str = API_ROOT, opener: Callable | None = None):
        self._token = token
        self._api_root = api_root.rstrip("/")
        self._opener = opener or urllib.request.build_opener(NoRedirect()).open

    def get(self, path: str, params: dict | None = None):
        url = self._api_root + path
        if params:
            url += "?" + urllib.parse.urlencode(params)
        request = urllib.request.Request(
            url,
            headers={
                "Accept": "application/vnd.github+json",
                "Authorization": f"Bearer {self._token}",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "protected-paths-check",
            },
        )
        with self._opener(request, timeout=60) as response:
            return json.loads(response.read().decode("utf-8"))

    def get_paginated(self, path: str, limit: int) -> list[dict]:
        items: list[dict] = []
        page = 1
        while len(items) < limit:
            batch = self.get(path, {"per_page": 100, "page": page})
            if not isinstance(batch, list):
                raise RuntimeError(f"一覧の応答が配列でない: {path}")
            items.extend(batch)
            if len(batch) < 100:
                break
            page += 1
        return items


def fetch_and_evaluate(client: GitHubClient, repo: str, number: int, owner: str, definition: Definition) -> Result:
    pr_path = f"/repos/{repo}/pulls/{number}"
    pr = client.get(pr_path)
    files = client.get_paginated(f"{pr_path}/files", FILES_API_LIMIT)
    comments = client.get_paginated(f"/repos/{repo}/issues/{number}/comments", 100000)
    result = evaluate(pr, files, comments, definition, owner)
    # 取得の途中で head が動いた場合は、混在した状態で判定しない
    latest_head = (client.get(pr_path).get("head") or {}).get("sha")
    if latest_head != (pr.get("head") or {}).get("sha"):
        result.errors.append("取得の途中で PR の head が更新された。検査を再実行すること")
        result.success = False
    return result


# ---------------------------------------------------------------------------
# エントリポイント
# ---------------------------------------------------------------------------


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="保護パス検査")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY"), help="owner/repo")
    parser.add_argument("--pr", type=int, default=_env_int("PR_NUMBER"), help="PR 番号")
    parser.add_argument(
        "--owner",
        default=os.environ.get("REPO_OWNER"),
        help="承認コメントを有効とするアカウント（既定: owner/repo の owner）",
    )
    parser.add_argument("--definition", type=Path, default=DEFAULT_DEFINITION)
    args = parser.parse_args(argv)

    if not args.repo or not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", args.repo):
        parser.error("--repo（または GITHUB_REPOSITORY）が必要")
    if not args.pr or args.pr <= 0:
        parser.error("--pr（または PR_NUMBER）が必要")
    owner = args.owner or args.repo.split("/", 1)[0]
    token = os.environ.get("GITHUB_TOKEN")
    if not token:
        parser.error("環境変数 GITHUB_TOKEN が必要")

    definition = load_definition(args.definition)
    try:
        result = fetch_and_evaluate(GitHubClient(token), args.repo, args.pr, owner, definition)
    except (urllib.error.URLError, RuntimeError, ValueError) as exc:
        print(f"保護パス検査: GitHub API から変更を取得できなかった: {exc}", file=sys.stderr)
        return 2

    summary = render_summary(result, owner)
    print(summary)
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as fh:
            fh.write(summary + "\n")
    return 0 if result.success else 1


def _env_int(name: str) -> int | None:
    value = os.environ.get(name)
    if value is None or not value.strip():
        return None
    try:
        return int(value)
    except ValueError:
        return None


if __name__ == "__main__":
    sys.exit(main())
