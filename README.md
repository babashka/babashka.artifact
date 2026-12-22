# babashka.artifact

[![bb compatible](https://raw.githubusercontent.com/babashka/babashka/master/logo/badge.svg)](https://book.babashka.org#badges)

Download platform-specific binaries declared by a library, on
[babashka](https://github.com/babashka/babashka) and the JVM.

Instead of putting big binaries in your library, babashka.artifact lets you
declare them in a manifest file on the classpath, distributed as a regular git or
maven dep. This keeps your source artifacts clean and separated from binary
artifacts. The binary for the user's platform is downloaded on first use,
checked against its SHA-256 and cached.

I made this library to support distributing binaries for
[babashka pods](https://github.com/babashka/pods) and
[babashka.ffi](https://github.com/babashka/ffi) specifically, but it can be used
for any purpose.

## Publish an artifact

To publish binaries with a library, add a manifest to its classpath:

```text
META-INF/babashka/artifacts/<group>/<name>/manifest.edn
```

For `<group>/<name>`, use the name of the library that uses the artifact, or
another name in a group you own.

> [!WARNING]
> Different manifests for the same `<group>/<name>` on the classpath cause an
> exception. This happens if a library is on the classpath under two names, such
> as a Clojars dep and a git dep. To fix it, exclude one of them with `:exclusions`.

The contents of an example manifest:

```clojure
{:artifacts
 [{:os :macos
   :arch :aarch64
   :url "https://example.com/libtop-1.2.3-macos-aarch64.zip"
   :sha256 "f9b99fc609de04863ed49be5702dbdeee0d1ea2372890ca1391357a05d93bcb7"}
  {:os :linux
   :arch :aarch64
   :libc :glibc
   :url "https://example.com/libtop-1.2.3-linux-aarch64.zip"
   :sha256 "f6b81ebf72b2d4060654829acff90db80bf09c54c56f632c06466c1d36c34e20"}]}
```

| Key | Value |
|---|---|
| `:url` | URL of a zip or tar.gz file, required |
| `:sha256` | SHA-256 of that file in hex, required |
| `:os` | `:macos`, `:linux` or `:windows`, optional |
| `:arch` | `:aarch64` or `:x86_64`, optional |
| `:libc` | `:glibc` or `:musl`, for Linux binaries that need a specific C library, optional |

An entry without `:os`, `:arch` or `:libc` matches any value. The first matching
entry is used.

To keep symlinks and file permissions, use a tar.gz file. Unpacking it requires
the `tar` command.

To compute the hash:

```clojure
(require '[babashka.artifact :as artifact])

(artifact/sha256 "libtop-1.2.3-macos-aarch64.zip")
```

Or from the shell:

```shell
shasum -a 256 libtop-1.2.3-macos-aarch64.zip
```

## Use an artifact

To get a file from an artifact, call `file`:

```clojure
(ns com.example.top
  (:require [babashka.artifact :as artifact]
            [babashka.ffi :as ffi :refer [defcfn]]))

(def ^:private lib
  (delay
    (ffi/load-library
     (artifact/file 'com.example/libtop (System/mapLibraryName "top")))))

(defcfn compute {:library lib} "top_compute" [:int] :int)
```

If the artifact contains exactly one file, you can leave out the file name:

```clojure
(artifact/file 'com.example/tool)
```

To run a file from an artifact, call `executable`. It makes the file executable
if needed:

```clojure
(require '[babashka.process :as process])

(process/shell (artifact/executable 'com.example/tool) "--version")
```

To get the directory with all unpacked files, call `directory`:

```clojure
(artifact/directory 'com.example/libtop)
```

## Distribute a babashka pod

To distribute a [pod](https://github.com/babashka/pods) without the
[pod registry](https://github.com/babashka/pod-registry), publish a library with
a manifest for the pod and load the pod in the library's namespace:

```clojure
(ns com.example.my-pod
  (:require [babashka.artifact :as artifact]
            [babashka.pods :as pods]))

(pods/load-pod (artifact/executable 'com.example/my-pod))
```

To use the pod:

```clojure
(require 'com.example.my-pod)
(require '[pod.example.my-pod :as my-pod])
```

For an example, see [clj-kondo-bb](https://github.com/clj-kondo/clj-kondo-bb/tree/babashka-artifact).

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

## License

MIT License. See [LICENSE](LICENSE).
