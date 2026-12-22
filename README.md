# babashka.artifact

Download platform-specific binaries declared by a library, on babashka and the JVM.

The library ships a manifest with a URL and a SHA-256 per platform. The binary
is downloaded, verified and cached on first use.

## Publish an artifact

To publish binaries with a library, add a manifest to its classpath:

```text
META-INF/babashka/artifacts/<group>/<name>/manifest.edn
```

Use the name of the library, or another name in a group you own.

```clojure
{:artifacts
 [{:os :macos
   :arch :aarch64
   :url "https://example.com/libtop-0.1.0-macos-aarch64.zip"
   :sha256 "f6b81ebf72b2d4060654829acff90db80bf09c54c56f632c06466c1d36c34e20"}
  {:os :linux
   :arch :aarch64
   :libc :glibc
   :url "https://example.com/libtop-0.1.0-linux-aarch64.zip"
   :sha256 "f9b99fc609de04863ed49be5702dbdeee0d1ea2372890ca1391357a05d93bcb7"}]}
```

| Key | Value |
|---|---|
| `:url` | URL of a zip or tar.gz file, required |
| `:sha256` | SHA-256 of that file in hex, required |
| `:os` | `:macos`, `:linux` or `:windows` |
| `:arch` | `:aarch64` or `:x86_64` |
| `:libc` | `:glibc` or `:musl`, Linux only |

An entry without `:os`, `:arch` or `:libc` matches any value. The first matching
entry is used. Add your own data under qualified keys.

To ship executable files or symlinks, use a tar.gz file. Unpacking it requires
the `tar` command. Files from a zip are not executable.

To compute the hash:

```shell
shasum -a 256 libtop-0.1.0-macos-aarch64.zip
```

## Use an artifact

To get the directory with the unpacked files, call `resolve`:

```clojure
(ns com.example.top
  (:require [babashka.artifact :as artifact]
            [babashka.ffi :as ffi :refer [defcfn]]
            [babashka.fs :as fs]))

(def ^:private lib
  (delay
    (let [{:keys [dir]} (artifact/resolve 'com.example/libtop)]
      (ffi/load-library (str (fs/path dir (System/mapLibraryName "top")))))))

(defcfn compute {:library lib} "top_compute" [:int] :int)
```

## Download ahead of time

To download the artifacts of all libraries on the classpath:

```shell
bb -x babashka.artifact/prepare
clojure -X babashka.artifact/prepare
```

To download for another platform:

```shell
bb -x babashka.artifact/prepare --os linux --arch x86_64
clojure -X babashka.artifact/prepare :os :linux :arch :x86_64
```

## Cache

Artifacts are stored in `~/.cache/babashka/artifacts`. To use another directory,
set `BABASHKA_ARTIFACTS_DIR`.

## Test

```shell
bb test
clojure -M:test
```
