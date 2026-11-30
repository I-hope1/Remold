#!/usr/bin/env python3
"""Summarise a mutation red-map sweep.

Reads <results>/map.tsv plus <results>/failed/<id>.names and prints
  1. the matrix (mutation, status, how many tests turned red, which ones)
  2. co-red clusters: tests that go red under >= 2 different mutations
  3. survived mutations: no test turned red - candidate real gap

"Co-red" is a candidate for redundancy, not proof of duplication: a test that asserts a
downstream oracle can legitimately observe two upstream gates. The human call is in the report.
"""
import os
import sys
from collections import defaultdict

res = sys.argv[1] if len(sys.argv) > 1 else "results"
rows = []
with open(os.path.join(res, "map.tsv"), encoding="utf-8") as fh:
	header = fh.readline().rstrip("\n").split("\t")
	for line in fh:
		if not line.strip():
			continue
		rows.append(dict(zip(header, line.rstrip("\n").split("\t"))))

red = {}
for r in rows:
	path = os.path.join(res, "failed", r["id"] + ".names")
	names = []
	if os.path.exists(path):
		with open(path, encoding="utf-8") as fh:
			names = [l.rstrip("\n") for l in fh if l.strip()]
	red[r["id"]] = names

print("== mutation red map ==")
print("%-24s %-9s %6s %6s  %s" % ("mutation", "status", "red", "judged", "notes"))
for r in rows:
	note = "" if r["task"] == "EXECUTED" else "task=" + r["task"]
	print("%-24s %-9s %6s %6s  %s" % (r["id"], r["status"], r["failed"], r["judged"], note))

killed = [r["id"] for r in rows if r["status"] == "killed"]
survived = [r["id"] for r in rows if r["status"] == "survived"]
print()
print("killed=%d survived=%d other=%d" % (len(killed), len(survived),
      len(rows) - len(killed) - len(survived)))

by_test = defaultdict(set)
for mid, names in red.items():
	for n in names:
		by_test[n].add(mid)
clusters = sorted(((len(v), k, v) for k, v in by_test.items() if len(v) >= 2), reverse=True)

print()
print("== co-red clusters (a test red under >=2 mutations) ==")
if not clusters:
	print("  (none)")
for cnt, test, muts in clusters:
	print("  %-72s %d  %s" % (test, cnt, ",".join(sorted(muts))))

print()
print("== survived (no test turned red) ==")
if not survived:
	print("  (none)")
for mid in survived:
	print("  " + mid)
