#!/usr/bin/env python3
"""Update AltStore / SideStore / Feather source JSON from a built unsigned IPA."""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import plistlib
import shutil
import zipfile
from pathlib import Path


def inspect_ipa(ipa_path: Path) -> dict:
    raw = ipa_path.read_bytes()
    sha256 = hashlib.sha256(raw).hexdigest()
    size = len(raw)

    with zipfile.ZipFile(ipa_path, "r") as zf:
        plist_names = [
            n for n in zf.namelist()
            if n.startswith("Payload/") and n.endswith(".app/Info.plist") and n.count("/") == 2
        ]
        if not plist_names:
            raise RuntimeError(f"Info.plist not found inside {ipa_path}")
        pl = plistlib.loads(zf.read(plist_names[0]))

    return {
        "bundleIdentifier": str(pl.get("CFBundleIdentifier", "com.sjtu.classmic")),
        "version": str(pl.get("CFBundleShortVersionString", "1.0.0")),
        "buildVersion": str(pl.get("CFBundleVersion", "1")),
        "minOSVersion": str(pl.get("MinimumOSVersion", "16.0")),
        "micUsage": str(
            pl.get(
                "NSMicrophoneUsageDescription",
                "用于录制高精度课堂双轨音频，主轨保留讲台远场细节供离线转录，辅轨实时降噪供清晰回听。",
            )
        ),
        "size": size,
        "sha256": sha256,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Update AltStore/SideStore source JSON and Pages site.")
    parser.add_argument("--source-json", type=Path, default=Path("altstore-source.json"))
    parser.add_argument("--ipa", type=Path, help="Optional new IPA file to register.")
    parser.add_argument("--tag", type=str, help="Release tag such as v1.0.0 (required when --ipa is set).")
    parser.add_argument("--repo", type=str, default="missionspinning/ClassMicRecorder")
    parser.add_argument("--notes", type=str, default="")
    parser.add_argument("--date", type=str, default="")
    parser.add_argument("--site-dir", type=Path, default=Path("site"))
    parser.add_argument("--web-template", type=Path, default=Path("scripts/source_index.html"))
    args = parser.parse_args()

    source_data = json.loads(args.source_json.read_text(encoding="utf-8"))
    owner, repo_name = args.repo.split("/", 1)
    pages_base_url = f"https://{owner.lower()}.github.io/{repo_name}"
    pages_source_url = f"{pages_base_url}/source.json"
    pages_icon_url = f"{pages_base_url}/icon.png"
    source_data["sourceURL"] = pages_source_url
    source_data["iconURL"] = pages_icon_url
    source_data["website"] = f"https://github.com/{args.repo}"

    app = source_data["apps"][0]
    app["iconURL"] = pages_icon_url

    if args.ipa:
        if not args.tag:
            raise ValueError("--tag is required when --ipa is provided")
        meta = inspect_ipa(args.ipa)
        pub_date = args.date or dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        download_url = (
            f"https://github.com/{args.repo}/releases/download/{args.tag}/{args.ipa.name}"
        )
        desc = args.notes.strip() or f"版本 {meta['version']}（Build {meta['buildVersion']}）自动构建更新。"

        new_entry = {
            "version": meta["version"],
            "buildVersion": meta["buildVersion"],
            "date": pub_date,
            "localizedDescription": desc,
            "downloadURL": download_url,
            "size": meta["size"],
            "sha256": meta["sha256"],
            "minOSVersion": meta["minOSVersion"],
        }

        existing = [
            v for v in app.get("versions", [])
            if not (v.get("version") == meta["version"] and str(v.get("buildVersion")) == meta["buildVersion"])
        ]
        app["versions"] = [new_entry] + existing

        # Keep top-level keys synchronized for SideStore / Feather / ESign compatibility
        app["bundleIdentifier"] = meta["bundleIdentifier"]
        app["version"] = meta["version"]
        app["versionDate"] = pub_date
        app["versionDescription"] = desc
        app["downloadURL"] = download_url
        app["size"] = meta["size"]
        app["sha256"] = meta["sha256"]
        app.setdefault("appPermissions", {"entitlements": [], "privacy": {}})
        app["appPermissions"].setdefault("privacy", {})[
            "NSMicrophoneUsageDescription"
        ] = meta["micUsage"]

        args.source_json.write_text(
            json.dumps(source_data, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )

    # Emit GitHub Pages static bundle
    args.site_dir.mkdir(parents=True, exist_ok=True)
    formatted_json = json.dumps(source_data, ensure_ascii=False, indent=2) + "\n"
    (args.site_dir / "source.json").write_text(formatted_json, encoding="utf-8")
    (args.site_dir / "altstore-source.json").write_text(formatted_json, encoding="utf-8")
    (args.site_dir / ".nojekyll").write_text("", encoding="utf-8")

    icon_src = Path("ios/ClassMicRecorder/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png")
    if icon_src.exists():
        shutil.copy2(icon_src, args.site_dir / "icon.png")

    if args.web_template.exists():
        html = args.web_template.read_text(encoding="utf-8")
        html = (
            html.replace("__SOURCE_URL__", pages_source_url)
            .replace(
                "__RAW_SOURCE_URL__",
                f"https://raw.githubusercontent.com/{args.repo}/main/altstore-source.json",
            )
            .replace("__REPO_URL__", f"https://github.com/{args.repo}")
            .replace("__RELEASE_URL__", f"https://github.com/{args.repo}/releases/latest")
            .replace("__APP_VERSION__", str(app.get("version", "1.0.0")))
            .replace("__IPA_URL__", str(app.get("downloadURL", "")))
        )
        (args.site_dir / "index.html").write_text(html, encoding="utf-8")


if __name__ == "__main__":
    main()
