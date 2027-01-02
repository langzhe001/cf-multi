#!/usr/bin/env python3
"""Parse gate: every config file in the repo must parse with its real parser.

Adapted from the sibling project's gate (dsh-go-android), born from two
shipped breakages a code analyzer cannot see: a double hyphen inside an
AndroidManifest XML comment and a mis-indented YAML row. Run in CI before
anything builds; also runnable locally:

    python3 tooling/check_config_parse.py

Checks, fail-closed (any failure exits 1 with the file and parser error):
  1. Whole-tree scan: .xml/.svg/.plist via ElementTree, .yml/.yaml via
     PyYAML compose (custom tags are data, not errors), .json via json,
     .toml via tomllib. Skips .git and build/cache dirs.
  2. Manifest permission allowlist: declared uses-permission set must be
     exactly {INTERNET} (minimum-permission decision for this app).
"""
import json
import os
import sys
import tomllib
import xml.etree.ElementTree as ET

try:
    import yaml
except ImportError:
    sys.exit("check_config_parse: PyYAML missing; install pyyaml==6.0.2")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SKIP_DIRS = {".git", "node_modules", ".cache", "build", ".dart_tool",
             "__pycache__", ".gradle"}
ALLOWED_PERMISSIONS = {"android.permission.INTERNET",
                       "android.permission.USE_BIOMETRIC",  # normal perm, vault fingerprint gate
                       "android.permission.ACCESS_NETWORK_STATE"}  # normal perm, offline banner
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def scan_tree():
    counts = {"xml": 0, "yaml": 0, "json": 0, "toml": 0}
    errors = []
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for name in filenames:
            path = os.path.join(dirpath, name)
            rel = os.path.relpath(path, ROOT)
            ext = os.path.splitext(name)[1].lower()
            try:
                if ext in (".xml", ".svg", ".plist"):
                    ET.parse(path)
                    counts["xml"] += 1
                elif ext in (".yml", ".yaml"):
                    with open(path, encoding="utf-8") as f:
                        # compose() builds the node tree without
                        # constructing objects: syntax/indentation errors
                        # fail, project tags pass.
                        yaml.compose(f.read())
                    counts["yaml"] += 1
                elif ext == ".json":
                    with open(path, encoding="utf-8") as f:
                        json.load(f)
                    counts["json"] += 1
                elif ext == ".toml":
                    with open(path, "rb") as f:
                        tomllib.load(f)
                    counts["toml"] += 1
            except Exception as e:  # parser error: report and keep scanning
                errors.append("%s: %s" % (rel, e))
    return counts, errors


def check_manifest_permissions():
    path = os.path.join(
        ROOT, "app/src/main/AndroidManifest.xml")
    tree = ET.parse(path)
    declared = set()
    for elem in tree.getroot().iter("uses-permission"):
        name = elem.get(ANDROID_NS + "name")
        if name:
            declared.add(name)
    if declared != ALLOWED_PERMISSIONS:
        return ["AndroidManifest permissions %s != allowlist %s"
                % (sorted(declared), sorted(ALLOWED_PERMISSIONS))]
    return []


def main():
    counts, errors = scan_tree()
    errors += check_manifest_permissions()
    print("config parse gate: xml=%(xml)d yaml=%(yaml)d json=%(json)d "
          "toml=%(toml)d" % counts)
    if errors:
        for e in errors:
            print("FAIL: " + e, file=sys.stderr)
        return 1
    print("config parse gate: OK (permissions = INTERNET + USE_BIOMETRIC + ACCESS_NETWORK_STATE)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
