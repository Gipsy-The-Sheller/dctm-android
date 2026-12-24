#!/usr/bin/env python3
"""Create/update a Gitee release and upload release assets (dual-source release).

Used by the Android release GitHub Actions workflow. Requires a Gitee personal
access token (scope ``projects``) in the ``GITEE_TOKEN`` environment variable.
The token is sent only in an Authorization header and is never printed.
Network calls are retried, and ambiguous POST/upload outcomes are reconciled
by re-reading the release/attachment list before failing.
"""
from __future__ import annotations

import argparse
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

API_BASE = "https://gitee.com/api/v5"
REQUEST_TIMEOUT = 120


class GiteeError(RuntimeError):
    def __init__(self, status: int, message: str):
        super().__init__(f"HTTP {status}: {message}")
        self.status = status


def _is_transient(exc: BaseException) -> bool:
    if isinstance(exc, GiteeError):
        return False
    return isinstance(exc, (urllib.error.URLError, TimeoutError, socket.timeout,
                            ConnectionError, OSError))


class GiteeClient:
    def __init__(self, token: str, owner: str, repo: str, retries: int = 3):
        self.token = token
        self.owner = owner
        self.repo = repo
        self.retries = max(1, retries)

    def _request_once(
        self,
        method: str,
        path: str,
        *,
        query: dict | None = None,
        form: dict | None = None,
        body: bytes | None = None,
        content_type: str | None = None,
        timeout: int = REQUEST_TIMEOUT,
    ) -> tuple[int, object]:
        url = API_BASE + path
        if query:
            url += "?" + urllib.parse.urlencode(query)
        headers = {
            "Authorization": f"token {self.token}",
            "Accept": "application/json",
            "User-Agent": "dctm-android-release-bot",
        }
        data = body
        if form is not None:
            data = urllib.parse.urlencode(form).encode("utf-8")
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        elif content_type:
            headers["Content-Type"] = content_type
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read()
                status = resp.status
        except urllib.error.HTTPError as err:
            raw = err.read()
            status = err.code
            msg = raw.decode("utf-8", "replace")[:500]
            try:
                parsed = json.loads(raw.decode("utf-8", "replace"))
                msg = parsed.get("message") or parsed.get("error") or msg
            except Exception:
                pass
            if self.token and self.token in msg:
                msg = msg.replace(self.token, "***")
            raise GiteeError(status, msg) from None
        if not raw:
            return status, None
        try:
            return status, json.loads(raw.decode("utf-8"))
        except Exception:
            return status, raw.decode("utf-8", "replace")

    def _request(
        self,
        method: str,
        path: str,
        *,
        query: dict | None = None,
        form: dict | None = None,
        body: bytes | None = None,
        content_type: str | None = None,
    ) -> tuple[int, object]:
        last_exc: BaseException | None = None
        for attempt in range(1, self.retries + 1):
            try:
                return self._request_once(
                    method, path, query=query, form=form, body=body,
                    content_type=content_type,
                )
            except GiteeError as e:
                # Retry idempotent methods / transient server-side failures only.
                if e.status >= 500 and attempt < self.retries:
                    last_exc = e
                    time.sleep(2 * attempt)
                    continue
                raise
            except BaseException as e:  # noqa: BLE001 - classify network failures
                if _is_transient(e) and attempt < self.retries:
                    last_exc = e
                    print(f"Transient Gitee API error ({e}); retrying {attempt + 1}/{self.retries}…",
                          file=sys.stderr)
                    time.sleep(3 * attempt)
                    continue
                raise
        if last_exc is not None:
            raise last_exc
        raise RuntimeError("unreachable")

    def repo_path(self, suffix: str = "") -> str:
        return f"/repos/{self.owner}/{self.repo}{suffix}"

    def get_repo(self) -> dict:
        _, data = self._request("GET", self.repo_path())
        return data if isinstance(data, dict) else {}

    def get_release_by_tag(self, tag: str) -> dict | None:
        try:
            _, data = self._request("GET", self.repo_path(f"/releases/tags/{urllib.parse.quote(tag, safe='')}"))
            return data if isinstance(data, dict) else None
        except GiteeError as e:
            if e.status == 404:
                return None
            raise

    def ensure_tag(self, tag: str, ref: str) -> None:
        try:
            status, _ = self._request("POST", self.repo_path("/tags"), form={
                "tag_name": tag,
                "refs": ref,
                "tag_message": f"DCTM Android {tag}",
            })
            print(f"Created Gitee tag {tag} from {ref} (HTTP {status})")
        except GiteeError as e:
            # Race or already exists -> verify via tags list instead of failing.
            if e.status in (400, 409, 422):
                _, tags = self._request("GET", self.repo_path("/tags"), query={"per_page": 100})
                names = {t.get("name") for t in tags if isinstance(t, dict)} if isinstance(tags, list) else set()
                if tag in names:
                    return
            raise

    def _create_release_once(self, tag: str, name: str, body: str, target: str) -> dict:
        _, data = self._request("POST", self.repo_path("/releases"), form={
            "tag_name": tag,
            "name": name,
            "body": body,
            "prerelease": "false",
            "target_commitish": target,
        })
        return data if isinstance(data, dict) else {}

    def create_release(self, tag: str, name: str, body: str, target: str) -> dict:
        try:
            return self._create_release_once(tag, name, body, target)
        except BaseException as e:  # noqa: BLE001 - reconcile ambiguous create
            existing = None
            try:
                existing = self.get_release_by_tag(tag)
            except Exception:
                existing = None
            if existing:
                return existing
            if isinstance(e, GiteeError) and e.status in (400, 404, 422):
                # Some Gitee API versions require the tag to exist beforehand.
                default_branch = self.get_repo().get("default_branch") or target
                self.ensure_tag(tag, default_branch)
                try:
                    return self._create_release_once(tag, name, body, default_branch)
                except BaseException:
                    existing = self.get_release_by_tag(tag)
                    if existing:
                        return existing
                    raise
            raise

    def update_release(self, release_id: int, tag: str, name: str, body: str) -> dict:
        _, data = self._request("PATCH", self.repo_path(f"/releases/{release_id}"), form={
            "tag_name": tag,
            "name": name,
            "body": body,
        })
        return data if isinstance(data, dict) else {}

    def list_attachments(self, release_id: int) -> list[dict]:
        try:
            _, data = self._request("GET", self.repo_path(f"/releases/{release_id}/attach_files"),
                                    query={"per_page": 100})
        except GiteeError as e:
            if e.status == 404:
                return []
            raise
        return data if isinstance(data, list) else []

    def delete_attachment(self, release_id: int, attach_id: int) -> None:
        self._request("DELETE", self.repo_path(f"/releases/{release_id}/attach_files/{attach_id}"))

    def upload_attachment(self, release_id: int, file_path: Path) -> dict:
        boundary = "----dctm" + uuid.uuid4().hex
        filename = file_path.name
        mime = "application/vnd.android.package-archive" if filename.endswith(".apk") else "application/octet-stream"
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {mime}\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        body = head + file_path.read_bytes() + tail
        size = file_path.stat().st_size
        last_exc: BaseException | None = None
        # Large APK uploads from overseas CI runners to Gitee can be slow;
        # allow up to 15 minutes for a single upload before reconciling.
        upload_timeout = 900
        for attempt in range(1, 3):
            try:
                print(f"Uploading {filename} ({size} bytes; timeout {upload_timeout}s)…", flush=True)
                _, data = self._request_once(
                    "POST",
                    self.repo_path(f"/releases/{release_id}/attach_files"),
                    body=body,
                    content_type=f"multipart/form-data; boundary={boundary}",
                    timeout=upload_timeout,
                )
                return data if isinstance(data, dict) else {}
            except BaseException as e:  # noqa: BLE001 - reconcile ambiguous upload
                last_exc = e
                print(f"Upload attempt {attempt} failed: {e}", file=sys.stderr, flush=True)
                time.sleep(3 * attempt)
                try:
                    for att in self.list_attachments(release_id):
                        if att.get("name") == filename and att.get("size") in (None, size):
                            print(f"Attachment {filename} already uploaded (reconciled after {e})", flush=True)
                            return att
                except Exception:
                    pass
                if attempt < 2:
                    print(f"Retrying upload of {filename}…", file=sys.stderr, flush=True)
                    continue
        assert last_exc is not None
        raise last_exc


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--owner", default=os.environ.get("GITEE_OWNER", "ZJXMolls"))
    parser.add_argument("--repo", default=os.environ.get("GITEE_REPO", "dctm-android"))
    parser.add_argument("--tag", required=True)
    parser.add_argument("--name", default=None, help="release title (default: DCTM Android <tag>)")
    parser.add_argument("--body-file", default=None, help="release notes file (markdown)")
    parser.add_argument("--body", default="")
    parser.add_argument("--target", default="master", help="branch/commit used if a tag must be created")
    parser.add_argument("--asset", action="append", default=[], help="file to upload (repeatable)")
    parser.add_argument("--replace", action="store_true", help="replace attachments with the same name")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    token = os.environ.get("GITEE_TOKEN", "").strip()
    if not token and not args.dry_run:
        print("error: GITEE_TOKEN is not set", file=sys.stderr)
        return 2
    assets = [Path(p) for p in args.asset]
    for asset in assets:
        if not asset.is_file():
            print(f"error: asset not found: {asset}", file=sys.stderr)
            return 2
    body = args.body
    if args.body_file:
        body = Path(args.body_file).read_text(encoding="utf-8")
    name = args.name or f"DCTM Android {args.tag}"

    if args.dry_run:
        print(json.dumps({
            "owner": args.owner, "repo": args.repo, "tag": args.tag,
            "name": name, "target": args.target,
            "assets": [{"name": p.name, "bytes": p.stat().st_size} for p in assets],
        }, ensure_ascii=False, indent=2))
        return 0

    client = GiteeClient(token, args.owner, args.repo)
    try:
        release = client.get_release_by_tag(args.tag)
        if release:
            release_id = int(release.get("id"))
            print(f"Updating existing Gitee release {args.tag} (id={release_id})")
            release = client.update_release(release_id, args.tag, name, body) or release
        else:
            print(f"Creating Gitee release {args.tag}")
            release = client.create_release(args.tag, name, body, args.target)
            release_id = int(release.get("id"))
        if not release_id:
            raise RuntimeError("Gitee release response has no id")

        existing = {a.get("name"): a for a in client.list_attachments(release_id) if isinstance(a, dict)}
        for asset in assets:
            old = existing.get(asset.name)
            if old and not args.replace:
                old_size = old.get("size")
                if old_size in (None, asset.stat().st_size):
                    print(f"Attachment already present, skipping: {asset.name}")
                    continue
            if old:
                client.delete_attachment(release_id, int(old.get("id")))
                print(f"Removed previous attachment: {asset.name}")
            uploaded = client.upload_attachment(release_id, asset)
            url = (uploaded.get("browser_download_url") or uploaded.get("download_url") or
                   uploaded.get("url") or "")
            print(f"Uploaded {asset.name} ({asset.stat().st_size} bytes)"
                  + (f" -> {url}" if url else ""))
        print(f"Gitee release ready: https://gitee.com/{args.owner}/{args.repo}/releases/tag/{args.tag}")
    except Exception as e:
        print(f"Gitee release failed: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
