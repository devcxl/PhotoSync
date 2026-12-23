#!/usr/bin/env python3
"""Verify that package dependencies never point to a higher layer.

Reads docs/architecture/package-layers.json and scans production Kotlin/Java
sources of every configured module. Exits non-zero when a package is missing
from the manifest, an unknown package exists, or an import points upward.
"""

import json
import os
import re
import sys
from collections import Counter, defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MANIFEST = os.path.join(ROOT, "docs", "architecture", "package-layers.json")
IMPORT_RE = re.compile(r"^\s*import\s+([\w.]+)(?:\s+as\s+\w+)?\s*$", re.M)
GENERATED_RE = re.compile(r"\.(R|databinding|BuildConfig)(\.|$)")


def load_manifest():
    with open(MANIFEST, encoding="utf-8") as stream:
        return json.load(stream)


def collect_sources(manifest):
    packages = defaultdict(list)
    for module in manifest["modules"]:
        base = os.path.join(ROOT, module, "src", "main", "java")
        if not os.path.isdir(base):
            continue
        for directory, _, names in os.walk(base):
            for name in names:
                if name.endswith((".kt", ".java")):
                    package = os.path.relpath(directory, base).replace(os.sep, ".")
                    packages[package].append(os.path.join(directory, name))
    return packages


def resolve_package(symbol, known):
    for candidate in known:
        if symbol == candidate or symbol.startswith(candidate + "."):
            return candidate
    return None


def build_edges(manifest, sources):
    known = sorted(sources, key=len, reverse=True)
    root = manifest["rootPackage"]
    edges = defaultdict(Counter)
    unresolved = defaultdict(set)
    for package, paths in sources.items():
        for path in paths:
            with open(path, encoding="utf-8", errors="ignore") as stream:
                text = stream.read()
            for match in IMPORT_RE.finditer(text):
                symbol = match.group(1)
                if not symbol.startswith(root) or GENERATED_RE.search(symbol):
                    continue
                target = resolve_package(symbol, known)
                if target is None:
                    unresolved[package].add(symbol)
                elif target != package:
                    edges[package][target] += 1
    return edges, unresolved


def main():
    manifest = load_manifest()
    sources = collect_sources(manifest)

    layer_of = {}
    for layer in manifest["layers"]:
        for package in layer["packages"]:
            if package in layer_of:
                print(f"duplicate layer assignment: {package}")
                return 1
            layer_of[package] = layer["level"]

    errors = []
    for package in sorted(sources):
        if package not in layer_of:
            errors.append(f"unassigned package: {package}")
    for package in sorted(layer_of):
        if package not in sources:
            errors.append(f"manifest package has no sources: {package}")

    edges, unresolved = build_edges(manifest, sources)
    violations = []
    for source in sorted(edges):
        source_level = layer_of.get(source)
        for target, count in sorted(edges[source].items()):
            target_level = layer_of.get(target)
            if source_level is None or target_level is None:
                continue
            if target_level > source_level:
                violations.append(
                    f"layer inversion: {source} (L{source_level}) -> "
                    f"{target} (L{target_level}) x{count}"
                )
    for source, symbols in sorted(unresolved.items()):
        for symbol in sorted(symbols):
            errors.append(f"unresolved internal import in {source}: {symbol}")

    total_edges = sum(len(targets) for targets in edges.values())
    print(f"packages: {len(sources)}, manifest packages: {len(layer_of)}")
    print(f"layers: {len(manifest['layers'])}, internal package edges: {total_edges}")
    for layer in manifest["layers"]:
        print(f"  L{layer['level']} {layer['name']}: {len(layer['packages'])} packages")

    if errors or violations:
        for error in errors:
            print(f"ERROR: {error}")
        for violation in violations:
            print(f"ERROR: {violation}")
        print(
            f"FAILED: {len(errors)} manifest errors, {len(violations)} layer inversions"
        )
        return 1

    print(
        "OK: every package is assigned to one layer and all cross-layer edges point downward"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
