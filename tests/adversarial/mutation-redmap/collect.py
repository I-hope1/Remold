#!/usr/bin/env python3
"""Print the failing test cases of the *last* Gradle test run, from the JUnit XML.

Line 1: "<failed> <total> <skipped>"; then one "classname#method" per failure.
The XML written by the Gradle `test` task is the authoritative structured result - the
console log is not parsed for this.
"""
import glob
import sys
import xml.etree.ElementTree as ET

d = sys.argv[1] if len(sys.argv) > 1 else "tests/build/test-results/test"
files = sorted(glob.glob(d + "/*.xml"))
names, total, skipped = [], 0, 0
for path in files:
	root = ET.parse(path).getroot()
	total += int(root.get("tests", 0) or 0)
	skipped += int(root.get("skipped", 0) or 0)
	for tc in root.iter("testcase"):
		if tc.find("failure") is not None or tc.find("error") is not None:
			names.append("%s#%s" % (tc.get("classname", "?"), tc.get("name", "?")))
print("%d %d %d" % (len(names), total, skipped))
for n in names:
	print(n)
