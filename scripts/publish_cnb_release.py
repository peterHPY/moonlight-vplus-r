#!/usr/bin/env python3
"""Mirror a release APK to this fork's CNB release repository.

CNB (cnb.cool) serves release assets from a domestic CDN, so the in-app
updater can check for and download new builds even when github.com is
unreachable. This script is called from the "Publish APK" workflow after the
GitHub release has been created; it is a no-op when CNB_TOKEN is not set.

Only the CNB OpenAPI is used (https://api.cnb.cool):

  1. POST /{repo}/-/releases                              create/reuse release
  2. POST /{repo}/-/releases/{id}/asset-upload-url        request upload URL
  3. PUT  <upload_url>                                    upload the APK bytes
  4. POST /{repo}/-/releases/{id}/asset-upload-confirmation/{token}/{path}
"""

import argparse
import hashlib
import json
import os
import pathlib
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

API_BASE = "https://api.cnb.cool"
ACCEPT = "application/vnd.cnb.api+json"
DEFAULT_REPO = "hpy-moonlight/moonlight-vplus-razer-release"
DEFAULT_TARGET = "main"


def _request(method, path, token, body=None, raw=None, timeout=300):
    url = path if path.startswith(("http://", "https://")) else API_BASE + path
    headers = {
        "Authorization": "Bearer " + token,
        "Accept": ACCEPT,
        "User-Agent": "moonlight-port-ci",
    }
    data = None
    if raw is not None:
        data = raw
        headers["Content-Type"] = "application/octet-stream"
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        payload = response.read()
        parsed = None
        if payload:
            try:
                parsed = json.loads(payload)
            except ValueError:
                parsed = payload.decode("utf-8", "replace")
        return response.status, parsed


def _create_or_get_release(token, repo, tag, title, notes, target):
    base = f"/{repo}/-/releases"
    try:
        status, release = _request(
            "POST",
            base,
            token,
            body={
                "tag_name": tag,
                "target_commitish": target or DEFAULT_TARGET,
                "name": title or tag,
                "body": notes or "",
                "draft": False,
                "prerelease": False,
                "make_latest": "true",
            },
        )
        print(f"CNB: created release {tag} (status {status})")
        return release
    except urllib.error.HTTPError as error:
        detail = error.read().decode("utf-8", "replace")[:400]
        print(f"CNB: create release {tag} failed ({error.code}): {detail}")
    encoded_tag = urllib.parse.quote(tag, safe="")
    status, release = _request("GET", f"{base}/tags/{encoded_tag}", token)
    print(f"CNB: reusing existing release {tag} (status {status})")
    return release


def _upload_asset(token, repo, release_id, apk_path, payload):
    base = f"/{repo}/-/releases/{release_id}"
    _, info = _request(
        "POST",
        f"{base}/asset-upload-url",
        token,
        body={
            "asset_name": apk_path.name,
            "size": len(payload),
            "overwrite": True,
            "ttl": 0,
        },
    )
    if not isinstance(info, dict):
        raise RuntimeError(f"unexpected asset-upload-url response: {info!r}")
    upload_url = info.get("upload_url")
    verify_url = info.get("verify_url") or ""
    if not upload_url:
        raise RuntimeError(f"asset-upload-url response misses upload_url: {info!r}")

    last_error = None
    for attempt in range(1, 4):
        try:
            status, _ = _request("PUT", upload_url, token, raw=payload)
            print(f"CNB: uploaded {apk_path.name} ({len(payload)} bytes, status {status})")
            last_error = None
            break
        except (urllib.error.URLError, urllib.error.HTTPError, OSError) as error:
            last_error = error
            print(f"CNB: upload attempt {attempt} failed: {error}")
            time.sleep(3 * attempt)
    if last_error is not None:
        raise last_error

    marker = "/asset-upload-confirmation/"
    if marker not in verify_url:
        raise RuntimeError(f"cannot parse verify_url: {verify_url!r}")
    tail = verify_url.split(marker, 1)[1].split("?", 1)[0]
    status, _ = _request(
        "POST",
        f"{base}/asset-upload-confirmation/{tail}?ttl=0",
        token,
        raw=b"",
    )
    print(f"CNB: confirmed upload (status {status})")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", default=os.environ.get("CNB_REPO", DEFAULT_REPO))
    parser.add_argument("--tag", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--title", default="")
    parser.add_argument("--notes-file", default="")
    parser.add_argument("--target", default="")
    args = parser.parse_args()

    token = (os.environ.get("CNB_TOKEN") or "").strip()
    if not token:
        print("CNB_TOKEN is not configured; skipping CNB mirror.")
        return 0

    repo = args.repo.strip("/")
    apk_path = pathlib.Path(args.apk)
    payload = apk_path.read_bytes()
    notes = (
        pathlib.Path(args.notes_file).read_text(encoding="utf-8")
        if args.notes_file
        else ""
    )
    sha256 = hashlib.sha256(payload).hexdigest()
    print(f"CNB: mirroring {apk_path.name} ({len(payload)} bytes, sha256 {sha256})")

    release = _create_or_get_release(
        token, repo, args.tag, args.title, notes, args.target
    )
    release_id = (release or {}).get("id")
    if not release_id:
        print(f"CNB: cannot resolve release id for {args.tag}: {release!r}")
        return 1

    _upload_asset(token, repo, release_id, apk_path, payload)

    download_url = (
        f"https://cnb.cool/{repo}/-/releases/download/{args.tag}/{apk_path.name}"
    )
    print(f"CNB: asset available at {download_url}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
