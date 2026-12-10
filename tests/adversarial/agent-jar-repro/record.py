#!/usr/bin/env python3
"""Writes the machine-readable record of one reproducibility run, and judges it.

verify-reproducibility.sh already fails when the rounds disagree (compare_archives.py names the first
divergence). This script produces the *evidence* that has to survive the run, in the shape the release
process needs to cite, and re-derives the same verdict from the archives so the record cannot claim
something the bytes do not support:

  VALIDATED-SHA            the commit the rounds were built from
  ROUND <name> whole_sha256=<...> entries=N content_hash_set=<...>
                           per-round whole-archive SHA-256, entry count, and a digest over the
                           ordered (entry name, entry content SHA-256) pairs
  ENTRY-CONTENT-HASHES-SAME  per-entry decompressed content identical across rounds
  ENTRY-ORDER-SAME           entry names in the same order across rounds
  ZIP-TIMESTAMP-VALUES       how many distinct DOS timestamps appear, and their values
  ZIP-TIMESTAMPS-SAME        per-entry date_time identical across rounds
  COMPRESSION-METADATA-SAME  compress_type / CRC / compressed size identical across rounds

`--entries FILE` writes the canonical `sha256<TAB>entry` manifest of the first round, so the
per-entry content hashes are kept as an artefact instead of only as a yes/no.

Exit 0 only when every layer agrees. Read-only: it opens the copied archives and writes the record.

Usage: record.py --dirs r1 r2 r3 [--jar-name agent.jar] [--sha <commit>] [--entries FILE]
"""
import argparse
import hashlib
import os
import sys
import zipfile


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def read_round(path):
    entries = []
    with zipfile.ZipFile(path) as zf:
        for info in zf.infolist():
            content = zf.read(info.filename)
            entries.append({
                "name": info.filename,
                "content": sha256_bytes(content),
                "date_time": info.date_time,
                "compress_type": info.compress_type,
                "flag_bits": info.flag_bits,
                "compress_size": info.compress_size,
                "crc": info.CRC,
            })
    return {
        "path": path,
        # the round directory is what identifies a build ("r1", "r2", ...), not the jar file name
        "label": os.path.basename(os.path.dirname(os.path.abspath(path))) or path,
        "whole": sha256_bytes(open(path, "rb").read()),
        "entries": entries,
    }


def content_hash_set(entries):
    """Digest over the ordered (name, content-hash) pairs: one number for 'the entry hashes'."""
    digest = hashlib.sha256()
    for entry in entries:
        digest.update(("%s\t%s\n" % (entry["name"], entry["content"])).encode("utf-8"))
    return digest.hexdigest()


def diff_count(rounds, field):
    """Number of entries whose `field` differs from the first round (missing entries count too)."""
    ref = {entry["name"]: entry for entry in rounds[0]["entries"]}
    differing = 0
    for other in rounds[1:]:
        seen = {entry["name"]: entry for entry in other["entries"]}
        for name, entry in ref.items():
            if name not in seen or seen[name][field] != entry[field]:
                differing += 1
        for name in seen:
            if name not in ref:
                differing += 1
    return differing


def build_record(rounds, validated_sha):
    labels = [item["label"] for item in rounds]
    lines = ["VALIDATED-SHA %s" % (validated_sha or "unknown"), "ROUNDS %d" % len(rounds)]
    for label, item in zip(labels, rounds):
        lines.append("ROUND %s whole_sha256=%s entries=%d content_hash_set=%s" % (
            label, item["whole"], len(item["entries"]), content_hash_set(item["entries"])))

    ok = True
    content_same = all(r["entries"] and content_hash_set(r["entries"]) == content_hash_set(rounds[0]["entries"])
                       for r in rounds[1:])
    lines.append("ENTRY-CONTENT-HASHES-SAME %s (%d entries in %s)"
                 % ("yes" if content_same else "no", len(rounds[0]["entries"]), labels[0]))
    ok = ok and content_same

    order_same = all([e["name"] for e in r["entries"]] == [e["name"] for e in rounds[0]["entries"]]
                     for r in rounds[1:])
    lines.append("ENTRY-ORDER-SAME %s" % ("yes" if order_same else "no"))
    ok = ok and order_same

    distinct = sorted({entry["date_time"] for item in rounds for entry in item["entries"]})
    shown = ", ".join("%04d-%02d-%02dT%02d:%02d:%02d" % value for value in distinct[:4])
    lines.append("ZIP-TIMESTAMP-VALUES %d (%s)" % (len(distinct), shown if shown else "no entries"))
    timestamps_same = all(diff_count([rounds[0], item], "date_time") == 0 for item in rounds[1:])
    lines.append("ZIP-TIMESTAMPS-SAME %s (differing entries: %s)" % (
        "yes" if timestamps_same else "no", diff_count(rounds, "date_time")))
    ok = ok and timestamps_same

    compression_fields = ("compress_type", "crc", "compress_size", "flag_bits")
    compression_differing = {field: diff_count(rounds, field) for field in compression_fields}
    compression_same = not any(compression_differing.values())
    lines.append("COMPRESSION-METADATA-SAME %s (differing entries per field: %s)" % (
        "yes" if compression_same else "no",
        ", ".join("%s=%d" % (field, count) for field, count in compression_differing.items())))
    ok = ok and compression_same

    lines.append("RESULT %s" % ("PASS" if ok else "FAIL"))
    return "\n".join(lines) + "\n", ok


def write_entries(path, entries):
    with open(path, "w", encoding="utf-8") as handle:
        for entry in entries:
            handle.write("%s\t%s\n" % (entry["content"], entry["name"]))


def main(argv):
    ap = argparse.ArgumentParser(description="record + judge a reproducibility run")
    ap.add_argument("--dirs", nargs="+", required=True, help="round directories, each holding the jar")
    ap.add_argument("--jar-name", default="agent.jar")
    ap.add_argument("--sha", default=None, help="the commit the rounds were built from")
    ap.add_argument("--entries", default=None, help="write the canonical sha256<TAB>entry manifest here")
    ap.add_argument("--out", default=None, help="write the record here as well as to stdout")
    args = ap.parse_args(argv)

    if len(args.dirs) < 2:
        print("record.py: need at least 2 round directories to compare (got %d)" % len(args.dirs),
              file=sys.stderr)
        return 2
    rounds = []
    for directory in args.dirs:
        path = os.path.join(directory, args.jar_name)
        if not os.path.isfile(path):
            print("record.py: missing archive %r (a round without its artefact is not a reading)"
                  % path, file=sys.stderr)
            return 2
        rounds.append(read_round(path))

    text, ok = build_record(rounds, args.sha)
    sys.stdout.write(text)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            handle.write(text)
    if args.entries:
        write_entries(args.entries, rounds[0]["entries"])
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
