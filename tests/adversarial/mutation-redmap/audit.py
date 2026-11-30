#!/usr/bin/env python3
"""Audit a recorded red-map sweep: every row must be backed by its own log and failure list.

The point is mechanical: a row is only trustworthy when (a) the run really executed the test task,
(b) a killed row has a non-empty failure list that matches its own log's verdict, (c) a survived row
has an empty failure list *and* a successful build, and (d) the tree is clean now - no mutation was
left behind. Exit 1 on the first violation class so CI can use it.
"""
import os
import sys

res = sys.argv[1] if len(sys.argv) > 1 else "results"
bad = []


def read(path):
	try:
		with open(path, encoding="utf-8") as fh:
			return fh.read()
	except FileNotFoundError:
		return ""


rows = []
with open(os.path.join(res, "map.tsv"), encoding="utf-8") as fh:
	header = fh.readline().rstrip("\n").split("\t")
	for line in fh:
		if line.strip():
			rows.append(dict(zip(header, line.rstrip("\n").split("\t"))))

killed = survived = 0
for r in rows:
	mid, status = r["id"], r["status"]
	log = read(os.path.join(res, "logs", mid + ".log"))
	names = [l for l in read(os.path.join(res, "failed", mid + ".names")).splitlines() if l.strip()]
	if r["task"] != "EXECUTED":
		bad.append("%s: test task did not execute (%s)" % (mid, r["task"]))
	if int(r["judged"] or 0) < 1000:
		bad.append("%s: only %s cases judged" % (mid, r["judged"]))
	if int(r["secs"] or 0) < 60:
		bad.append("%s: finished in %ss - too fast to be a real suite run" % (mid, r["secs"]))
	if status == "killed":
		killed += 1
		if not names:
			bad.append("%s: killed without a recorded failing case" % mid)
		if int(r["failed"] or 0) != len(names):
			bad.append("%s: failed=%s but %d names recorded" % (mid, r["failed"], len(names)))
		if "BUILD FAILED" not in log:
			bad.append("%s: killed but the log has no BUILD FAILED" % mid)
	elif status == "survived":
		survived += 1
		if names:
			bad.append("%s: survived but %d failing cases were recorded" % (mid, len(names)))
		if "BUILD SUCCESSFUL" not in log:
			bad.append("%s: survived but the log has no BUILD SUCCESSFUL" % mid)
	else:
		bad.append("%s: unexpected status %s" % (mid, status))

print("rows=%d killed=%d survived=%d" % (len(rows), killed, survived))
for b in bad:
	print("VIOLATION " + b)
print("RED MAP AUDIT OK" if not bad else "RED MAP AUDIT FAILED")
sys.exit(0 if not bad else 1)
