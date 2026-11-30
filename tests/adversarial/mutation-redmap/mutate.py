#!/usr/bin/env python3
"""Apply / verify one literal mutation; byte-exact, refuses ambiguity.

Usage:
  mutate.py apply  <file> <find> <replace>   # exactly one occurrence, else exit 3
  mutate.py count  <file> <find>             # print the occurrence count
  mutate.py diff   <file>                    # print a <=5 line unified diff of the working copy

`\\n` and `\\t` escapes in <find>/<replace> are decoded, so a multi-line anchor can
live on one line of mutations.tsv.
"""
import io
import subprocess
import sys


def decode(s):
	return s.encode("utf-8").decode("unicode_escape")


def main(argv):
	if len(argv) < 3:
		print(__doc__, file=sys.stderr)
		return 2
	mode, path = argv[1], argv[2]
	text = io.open(path, encoding="utf-8").read()
	if mode == "count":
		print(text.count(decode(argv[3])))
		return 0
	if mode == "apply":
		find, replace = decode(argv[3]), decode(argv[4])
		hits = text.count(find)
		if hits != 1:
			print("mutation anchor occurs %d times in %s (exactly one required)" % (hits, path), file=sys.stderr)
			return 3
		io.open(path, "w", encoding="utf-8", newline="").write(text.replace(find, replace, 1))
		return 0
	if mode == "diff":
		out = subprocess.run(["git", "diff", "-U0", "--", path], capture_output=True, text=True).stdout
		lines = [l for l in out.splitlines() if l[:1] in "+-" and not l.startswith(("+++", "---"))]
		print("\n".join(lines[:5]))
		return 0
	print("unknown mode: " + mode, file=sys.stderr)
	return 2


if __name__ == "__main__":
	sys.exit(main(sys.argv))
