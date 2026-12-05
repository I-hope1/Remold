# mx-inv3-r2 · mixed-batch contract carrier

Checks the product contract that a mixed batch relies on (targets are redefined one by one, a blocked host is
re-evaluated every round, repeated captures dedupe), and records the rows this batch could **not** construct.

```
bash tests/adversarial/mx-inv3-r2/run.sh              # all rows
bash tests/adversarial/mx-inv3-r2/run.sh --list       # row names
bash tests/adversarial/mx-inv3-r2/run.sh --only m2-kill
```

Exit codes: `0` every row holds, `3` at least one row is `NOT_CONSTRUCTED` (this is **not** a pass), `1` a checked row
failed.

The four `NOT_CONSTRUCTED` rows are not placeholders for a missing assertion: the Rejected target they need is the
synthetic-inner-class gate, which only runs for a synthetic class the platform has already defined and loaded. A bare
JVM cannot produce one, and the layout rejection that *is* reachable belongs to a different owner and never touches
`BLOCKED`, so substituting it would test another mechanism. Reasoning and source line numbers:
`docs/adversarial/29-mxin3-r2-mixed-batch.md`.
