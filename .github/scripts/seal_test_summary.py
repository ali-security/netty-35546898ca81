#!/usr/bin/env python3
# Prints the surefire results of this job as its last output: the totals, a
# per-module count, and every skipped test grouped under the reason it was skipped.
# A bare assumeTrue(x)/assumeFalse(x) carries no message, so for those the reason is
# the assume*(...) condition read from the test source that declares the test.
import collections
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

BARE_ASSUMPTIONS = (
    "",
    "Assumption failed: assumption is not true",
    "Assumption failed: assumption is not false",
)
ASSUME = re.compile(r"\bassume(?:True|False|That)\s*\(")
EXTENDS = re.compile(r"\bclass\s+\w+(?:<[^{]*?>)?\s+extends\s+(\w+)")

sources = collections.defaultdict(list)
for path in (glob.glob("**/src/test/java/**/*.java", recursive=True)
             + glob.glob("testsuite*/src/main/java/**/*.java", recursive=True)):
    sources[os.path.basename(path)[:-5]].append(path)
_text_cache = {}


def text_of(cls):
    if cls not in _text_cache:
        paths = sources.get(cls) or []
        _text_cache[cls] = open(paths[0], encoding="utf-8", errors="replace").read() if paths else None
    return _text_cache[cls]


def class_chain(cls):
    chain, seen = [], set()
    while cls and cls not in seen and text_of(cls) is not None:
        seen.add(cls)
        chain.append(cls)
        match = EXTENDS.search(text_of(cls))
        cls = match.group(1) if match else None
    return chain


def block_after(text, start):
    """Text of the {...} block that opens at or after start."""
    open_at = text.find("{", start)
    if open_at < 0:
        return ""
    depth = 0
    for i in range(open_at, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return text[open_at:i + 1]
    return text[open_at:]


def assumes_in(text):
    found = []
    for match in ASSUME.finditer(text):
        end = text.find(";", match.start())
        statement = " ".join(text[match.start():end].split())[:90]
        if statement not in found:
            found.append(statement)
    return found


def assumption_reason(cls, method):
    chain = class_chain(cls)
    if method:
        for name in chain:
            decl = re.search(r"\bvoid\s+%s\s*\(" % re.escape(method), text_of(name))
            if decl:
                found = assumes_in(block_after(text_of(name), decl.end()))
                if found:
                    return "unmet assumption: " + " ; ".join(found[:2])
                break
    for name in chain:
        found = assumes_in(text_of(name))
        if found:
            return "unmet assumption (class setup): " + " ; ".join(found[:2])
    return "unmet assumption in %s (condition not found in test source)" % cls


totals = collections.Counter()
modules = collections.OrderedDict()
skips = collections.OrderedDict()

for path in sorted(glob.glob("**/target/surefire-reports/TEST-*.xml", recursive=True)):
    module = path.split(os.sep + "target" + os.sep)[0].replace(os.sep, "/")
    root = ET.parse(path).getroot()
    counts = modules.setdefault(module, collections.Counter())
    for key in ("tests", "failures", "errors", "skipped"):
        value = int(root.get(key, "0") or 0)
        counts[key] += value
        totals[key] += value
    for case in root.iter("testcase"):
        skipped = case.find("skipped")
        if skipped is None:
            continue
        cls = case.get("classname", "").rsplit(".", 1)[-1]
        name = case.get("name", "")
        message = " ".join((skipped.get("message") or skipped.text or "").split())
        if message in BARE_ASSUMPTIONS or message.startswith("assumption was not met due to"):
            method = None if "." in name else name.split("{")[0].split("(")[0]
            message = assumption_reason(cls, method)
        skips.setdefault(message[:200], []).append("%s.%s" % (cls, name.split("{")[0]))

if len(sys.argv) > 1:
    print("NOTE: " + " ".join(sys.argv[1:]))

if not modules:
    print("No surefire reports found")
    sys.exit(1)

print("==== Test results per module ====")
for module, c in modules.items():
    passed = c["tests"] - c["failures"] - c["errors"] - c["skipped"]
    print("%-20s run=%d passed=%d failures=%d errors=%d skipped=%d"
          % (module, c["tests"], passed, c["failures"], c["errors"], c["skipped"]))

print("==== Skipped tests by reason ====")
for reason, names in skips.items():
    distinct = list(collections.OrderedDict.fromkeys(names))
    shown = ", ".join(distinct[:3]) + (" ... (+%d more)" % (len(distinct) - 3) if len(distinct) > 3 else "")
    print("SKIPPED %d: %s -> %s" % (len(names), reason, shown[:170]))

passed = totals["tests"] - totals["failures"] - totals["errors"] - totals["skipped"]
print("==== TOTAL: Tests run: %d, Passed: %d, Failures: %d, Errors: %d, Skipped: %d ===="
      % (totals["tests"], passed, totals["failures"], totals["errors"], totals["skipped"]))
