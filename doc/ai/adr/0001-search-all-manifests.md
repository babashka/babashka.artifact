# 1. Search the whole classpath for manifests

Status: accepted, 2026-12-22

## Context

Two libraries on the classpath can hold a manifest for the same symbol.
`artifact/file`, `artifact/executable` and `artifact/directory` read all of them
with `getResources` and throw if they conflict.
This opens every jar on the classpath.
Startup time matters in babashka, so taking the first manifest was considered.

## Decision

Search the whole classpath and keep the conflict check.

A call to `artifact/file` normally comes from a library on the classpath.
In babashka, requiring that library already opens every jar.
`require` searches the whole classpath for `.bb`, then `.clj`, then `.cljc`, and
most libraries do not have a `.bb` file.
The manifest search then runs on open jars.

## Measurements

Babashka 1.13.232 on an Apple silicon Mac, with a cached artifact and real jars
from `~/.m2`.

| Jars | First `artifact/file` | Later calls | Process with `require` | Process with `require` and `artifact/file` |
|---|---|---|---|---|
| 0 | 0.4 ms | 0.04 ms | 10.8 ms | 11.6 ms |
| 50 | 0.4 ms | 0.04 ms | 13.6 ms | 13.8 ms |
| 200 | 0.5 ms | 0.05 ms | 20.3 ms | 21.5 ms |
| 400 | 0.5 ms | 0.06 ms | 29.8 ms | 29.7 ms |

Process times are medians of 40 runs. Differences of about 1 ms are noise.

If nothing has opened the jars yet, `artifact/file` pays for it: about 16 ms with
400 jars. This was measured with `babashka/artifact.bb` in the first classpath
entry, so that `require` stopped there.

## Alternatives

- Take the first manifest and check for conflicts only in `prepare`. This saves
  part of 0.5 ms and hides conflicts from users who do not call `prepare`.
- Let babashka check `.bb`, `.clj` and `.cljc` per classpath entry and stop at the
  first match, as it did before babashka commit `a79c33d7`. An earlier `.cljc`
  would then win from a later `.clj`. In Clojure the `.clj` wins, and a namespace
  with several extensions is common.

## Revisit

Revisit this if babashka finds namespaces without opening every jar, for example
with an index of the files in each jar. The manifest search could use the same
index.
