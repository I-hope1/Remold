#!/usr/bin/env python3
"""Entry-by-entry comparison of the released agent jar across several forced rebuilds.

A whole-file sha256 says "different"; it does not say *what* is different, and the answer decides
whether a build is unreproducible or a product byte actually changed. So every layer is compared
separately and the first divergence is named with its category:

  * entry count, entry names and entry ORDER;
  * decompressed content sha256 per entry (this is the product content, independent of deflate);
  * compressed size / CRC (a "same content, different compression" reading shows up here);
  * ZIP metadata per entry: date_time, compress_type, flag_bits, external_attr, extra, comment;
  * manifest field order and the build stamp's field set (no wall-clock field may appear).

`--baseline <jar>` additionally compares entry content against an older build, which is how "the
archive is now reproducible and the content did not change" is told apart from "the archive is
reproducible because the build started emitting different bytes".

Exit 0 only when all rounds agree on every layer above (and, with --baseline, entry content matches
the baseline too).
"""

import argparse
import hashlib
import sys
import zipfile

METADATA_FIELDS = ("date_time", "compress_type", "flag_bits", "external_attr", "extra", "comment")
STAMP_ENTRY = "META-INF/remold-build-stamp"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def read_archive(path):
    """Returns (ordered entry names, per-name dict of readings)."""
    names = []
    readings = {}
    with zipfile.ZipFile(path) as zf:
        for info in zf.infolist():
            names.append(info.filename)
            readings[info.filename] = {
                "date_time": info.date_time,
                "compress_type": info.compress_type,
                "flag_bits": info.flag_bits,
                "external_attr": info.external_attr,
                "extra": info.extra,
                "comment": info.comment,
                "compress_size": info.compress_size,
                "file_size": info.file_size,
                "crc": info.CRC,
                "content": sha256(zf.read(info.filename)),
                "is_dir": info.is_dir(),
            }
    return names, readings


def load_text_entries(path):
    """Pulls the two text entries whose internal layout matters (manifest field order, stamp keys)."""
    out = {}
    with zipfile.ZipFile(path) as zf:
        names = set(zf.namelist())
        if "META-INF/MANIFEST.MF" in names:
            text = zf.read("META-INF/MANIFEST.MF").decode("utf-8", "replace")
            out["manifest_lines"] = [ln for ln in text.replace("\r\n", "\n").split("\n") if ln]
        if STAMP_ENTRY in names:
            text = zf.read("META-INF/remold-build-stamp").decode("utf-8", "replace")
            fields = {}
            order = []
            for line in text.split("\n"):
                eq = line.find("=")
                if eq > 0:
                    fields[line[:eq]] = line[eq + 1:]
                    order.append(line[:eq])
            out["stamp_fields"] = fields
            out["stamp_order"] = order
    return out


def first_divergence(reference_name, reference, other_name, other, name_lists):
    """Names the first (entry, field) that differs; categories kept apart on purpose."""
    ref_names, other_names = name_lists
    if ref_names != other_names:
        ref_set, other_set = set(ref_names), set(other_names)
        missing = [n for n in ref_names if n not in other_set]
        added = [n for n in other_names if n not in ref_set]
        if missing or added:
            return ("%s vs %s: entry set differs (only in %s: %s; only in %s: %s)"
                    % (reference_name, other_name, reference_name, missing[:3] or "none",
                       other_name, added[:3] or "none"))
        for i, (a, b) in enumerate(zip(ref_names, other_names)):
            if a != b:
                return "%s vs %s: order differs at position %d (%s vs %s)" % (
                    reference_name, other_name, i, a, b)
    for name in ref_names:
        if name not in other:
            continue
        a, b = reference[name], other[name]
        for field in METADATA_FIELDS + ("compress_size", "content"):
            if a[field] != b[field]:
                return "%s vs %s: entry %s differs in %s" % (reference_name, other_name, name, field)
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dirs", nargs="+", required=True, help="round directories, each with agent.jar")
    ap.add_argument("--baseline", default=None, help="jar from an earlier build to compare content against")
    ap.add_argument("--jar-name", default="agent.jar")
    ap.add_argument("--plugin-name", default="plugin.jar")
    args = ap.parse_args()

    archives = []
    for d in args.dirs:
        path = "%s/%s" % (d, args.jar_name)
        names, readings = read_archive(path)
        texts = load_text_entries(path)
        archives.append({
            "dir": d,
            "path": path,
            "sha": sha256(open(path, "rb").read()),
            "names": names,
            "readings": readings,
            "texts": texts,
        })

    ok = True
    ref = archives[0]
    print("ENTRY-COUNT %s" % " ".join("%s=%d" % (a["dir"].split("/")[-1], len(a["names"]))
                                      for a in archives))
    print("WHOLE-SHA %s" % " ".join("%s=%s" % (a["dir"].split("/")[-1], a["sha"]) for a in archives))

    # -- order ---------------------------------------------------------------------------------
    order_same = all(a["names"] == ref["names"] for a in archives[1:])
    print("ORDER-SAME %s" % ("yes" if order_same else "no"))
    ok = ok and order_same

    # -- decompressed content -------------------------------------------------------------------
    ref_map = ref["readings"]
    content_same = True
    compress_same = True
    metadata_diff = {f: 0 for f in METADATA_FIELDS}
    first = None
    for other in archives[1:]:
        for name in ref["names"]:
            if name not in other["readings"]:
                content_same = compress_same = False
                first = first or "%s: entry missing in %s" % (name, other["dir"])
                continue
            a, b = ref_map[name], other["readings"][name]
            if a["content"] != b["content"]:
                content_same = False
                first = first or "entry %s differs in content (%s vs %s)" % (name, a["content"], b["content"])
            if (a["compress_size"], a["crc"], a["compress_type"]) != (
                    b["compress_size"], b["crc"], b["compress_type"]):
                compress_same = False
                first = first or "entry %s differs in compressed bytes" % name
            for field in METADATA_FIELDS:
                if a[field] != b[field]:
                    metadata_diff[field] += 1
                    first = first or "entry %s differs in %s (%r vs %r)" % (
                        name, field, a[field], b[field])
        named = first_divergence("r1", ref_map, other["dir"].split("/")[-1], other["readings"],
                                 (ref["names"], other["names"]))
        if named:
            first = first or named
    total = len(ref["names"])
    print("CONTENT-SAME %s (%d entries compared)" % ("yes" if content_same else "no", total))
    print("COMPRESS-SAME %s" % ("yes" if compress_same else "no"))
    metadata_same = not any(metadata_diff.values())
    print("METADATA-SAME %s (differing entries per field: %s)" % (
        "yes" if metadata_same else "no",
        ", ".join("%s=%d" % (k, v) for k, v in metadata_diff.items())))
    ok = ok and content_same and compress_same and metadata_same
    print("FIRST-DIVERGENCE %s" % (first if first else "none"))

    # -- manifest order + stamp fields ----------------------------------------------------------
    manifest_lines = [a["texts"].get("manifest_lines") for a in archives]
    manifest_same = all(m == manifest_lines[0] for m in manifest_lines[1:])
    print("MANIFEST-FIELD-ORDER %s" % ("same" if manifest_same else "differs"))
    ok = ok and manifest_same
    stamps = [a["texts"].get("stamp_order") for a in archives]
    stamp_order_same = all(s == stamps[0] for s in stamps[1:])
    fields = archives[0]["texts"].get("stamp_fields", {})
    print("STAMP-FIELDS %s" % (",".join(sorted(fields)) if fields else "missing"))
    print("STAMP-FIELD-ORDER %s" % ("same" if stamp_order_same else "differs"))
    print("STAMP-BUILT-AT %s" % ("present" if "stamp.built.at" in fields else "absent"))
    ok = ok and stamp_order_same and "stamp.built.at" not in fields and bool(fields)

    # -- plugin control (reported, deliberately not gated) --------------------------------------
    plugin_shas = []
    for a in archives:
        path = "%s/%s" % (a["dir"], args.plugin_name)
        try:
            plugin_shas.append((a["dir"].split("/")[-1], sha256(open(path, "rb").read())))
        except FileNotFoundError:
            plugin_shas.append((a["dir"].split("/")[-1], "missing"))
    print("PLUGIN-SHA %s (control only; the agent fix does not govern the plugin archive)"
          % " ".join("%s=%s" % p for p in plugin_shas))

    # -- baseline: did the product content change? ----------------------------------------------
    if args.baseline:
        base_names, base = read_archive(args.baseline)
        base_sha = sha256(open(args.baseline, "rb").read())
        base_set, ref_set = set(base_names), set(ref["names"])
        missing = [n for n in base_names if n not in ref_set]
        added = [n for n in ref["names"] if n not in base_set]
        common = [n for n in base_names if n in ref_set]
        # The build stamp is provenance, not product content: it records this build's git sha and
        # dirty flag, so a baseline taken at a different commit MUST differ there. Comparing it as
        # content would report every legitimate fix as "the product changed".
        content_names = [n for n in common if n != STAMP_ENTRY]
        content_diff = [n for n in content_names if base[n]["content"] != ref_map[n]["content"]]
        content_unchanged = not missing and not added and not content_diff
        field_diff = {f: 0 for f in METADATA_FIELDS}
        for n in common:
            for f in METADATA_FIELDS:
                if base[n][f] != ref_map[n][f]:
                    field_diff[f] += 1
        base_stamp = load_text_entries(args.baseline).get("stamp_fields", {})
        ref_stamp = ref["texts"].get("stamp_fields", {})
        stamp_diff = sorted(k for k in set(base_stamp) | set(ref_stamp)
                            if base_stamp.get(k) != ref_stamp.get(k))
        print("BASELINE-SHA %s" % base_sha)
        print("BASELINE-CONTENT-SAME %s (%d content entries compared, stamp excluded;"
              " differing=%s; only-in-baseline=%s; only-in-current=%s)"
              % ("yes" if content_unchanged else "no", len(content_names),
                 content_diff[:3] or "none", missing[:3] or "none", added[:3] or "none"))
        print("BASELINE-STAMP-FIELDS-DIFFER %s (provenance, expected to move with HEAD)"
              % (",".join(stamp_diff) if stamp_diff else "none"))
        print("BASELINE-STAMP-CLASS-HASHES-SAME %s"
              % ("yes" if all(base_stamp.get(k) == ref_stamp.get(k)
                              for k in ref_stamp if ".class." in k) else "no"))
        print("BASELINE-COMPRESS-SAME %s" % ("yes" if all(
            base[n]["compress_size"] == ref_map[n]["compress_size"] for n in common) else "no"))
        print("BASELINE-METADATA-DIFF %s" % ", ".join("%s=%d" % (k, v) for k, v in field_diff.items()))
        print("BASELINE-METADATA-SAME-WHERE-EXPECTED %s"
              % ("yes" if all(v == 0 for k, v in field_diff.items() if k != "date_time") else "no"))
        print("BASELINE-ORDER-SAME %s" % ("yes" if base_names == ref["names"] else "no"))
        ok = ok and content_unchanged

    print("RESULT %s" % ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
