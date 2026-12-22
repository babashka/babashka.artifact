# Parallel downloads

The `prepare` function downloads artifacts one at a time.

Concurrent installs of the same artifact are safe. Each caller downloads and
unpacks in its own `.install` directory, then moves the result into the cache
atomically. If another caller was first, the move fails and the existing
directory is used.

Before `prepare` downloads in parallel:

- Group the artifacts by `:sha256`. Two manifests can point to the same archive,
  and concurrent callers each download it. Sequentially, the second one uses the
  cache.
- Limit the number of simultaneous downloads.
- Add a concurrency test, so CI also checks the atomic move on Windows. A manual
  run on macOS with 6 bb processes of 4 threads returned correct files.

A killed process leaves its `.install` directory in the cache. Parallel
downloads can leave several.
