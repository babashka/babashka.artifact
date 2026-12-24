# babashka.artifact

[![Clojars Project](https://img.shields.io/clojars/v/org.babashka/artifact.svg)](https://clojars.org/org.babashka/artifact)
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

## Install

Add the library to `bb.edn` or `deps.edn`:

```clojure
{:deps {org.babashka/artifact {:mvn/version "0.1.1"}}}
```

## Declaring an artifact

To publish binaries with a library, add a manifest to its classpath:

```text
META-INF/babashka/artifacts/<group>/<name>/manifest.edn
```

For `<group>/<name>`, use the name of the library that uses the artifact, or
another name in a group you own.

> [!WARNING]
> Conflicting manifests for the same `<group>/<name>` on the classpath cause an
> exception. To fix it, exclude one of the libraries with `:exclusions`.

An example manifest for [raylib](https://github.com/raysan5/raylib):

```clojure
{:artifacts
 [{:os :macos
   :url "https://github.com/raysan5/raylib/releases/download/6.0/raylib-6.0_macos.tar.gz"
   :sha256 "6ae5947fbd36aee4c280e3a2b3e1893316c433e292bda6e94e0f2b037498ad70"
   :file "raylib-6.0_macos/lib/libraylib.dylib"}
  {:os :linux
   :arch :x86_64
   :libc :glibc
   :url "https://github.com/raysan5/raylib/releases/download/6.0/raylib-6.0_linux_amd64.tar.gz"
   :sha256 "b64ba618a19e7da9e9c0e09bb398ecfd477a77d2d7231901bafc8739d27c08d2"
   :file "raylib-6.0_linux_amd64/lib/libraylib.so"}
  {:os :windows
   :arch :x86_64
   :url "https://github.com/raysan5/raylib/releases/download/6.0/raylib-6.0_win64_msvc16.zip"
   :sha256 "c93c7dc74576e00e3ee57fa2bd5fd109fbfc5aca87e12046dd7ec2c2268b3f78"
   :file "raylib-6.0_win64_msvc16/lib/raylib.dll"}]}
```

| Key | Value |
|---|---|
| `:url` | URL of a zip or tar.gz file, or `classpath:` and its path on the classpath, required |
| `:sha256` | SHA-256 of that file in hex, required |
| `:os` | `:macos`, `:linux` or `:windows`, optional |
| `:arch` | `:aarch64` or `:x86_64`, optional |
| `:libc` | `:glibc` or `:musl`, for Linux binaries that need a specific C library, optional |
| `:file` | path of the main file in the archive, optional |

An entry without `:os`, `:arch` or `:libc` matches any value. The first matching
entry is used.

Some Linux distributions, such as Alpine, use musl instead of glibc. To support
both, add an entry for each. This example uses a
[SQLite package](https://www.nuget.org/packages/SourceGear.sqlite3) that contains
both builds:

```clojure
{:artifacts
 [{:os :linux
   :arch :x86_64
   :libc :glibc
   :url "https://api.nuget.org/v3-flatcontainer/sourcegear.sqlite3/3.55.0/sourcegear.sqlite3.3.55.0.nupkg"
   :sha256 "a07646438d251e0ca8530462518bb09a153a75b5a766002b1743ca46922ada77"
   :file "runtimes/linux-x64/native/libe_sqlite3.so"}
  {:os :linux
   :arch :x86_64
   :libc :musl
   :url "https://api.nuget.org/v3-flatcontainer/sourcegear.sqlite3/3.55.0/sourcegear.sqlite3.3.55.0.nupkg"
   :sha256 "a07646438d251e0ca8530462518bb09a153a75b5a766002b1743ca46922ada77"
   :file "runtimes/linux-musl-x64/native/libe_sqlite3.so"}]}
```

To keep symlinks and file permissions, use a tar.gz file. Unpacking it requires
the `tar` command.

To compute the hash:

```clojure
(require '[babashka.artifact :as artifact])

(artifact/sha256 "raylib-6.0_macos.tar.gz")
```

Or from the shell:

```shell
shasum -a 256 raylib-6.0_macos.tar.gz
```

## Bundling binaries

To distribute binaries inside a library or uberjar, put them in a zip or tar.gz
file for each platform and add those files to the classpath:

```text
resources/META-INF/com.example/my-lib/linux-x86_64.zip
resources/META-INF/com.example/my-lib/macos-aarch64.zip
```

Refer to each file with a `classpath:` URL:

```clojure
{:artifacts
 [{:os :linux
   :arch :x86_64
   :url "classpath:META-INF/com.example/my-lib/linux-x86_64.zip"
   :sha256 "..."
   :file "libfoo.so"}]}
```

The `:sha256` is the hash of the zip or tar.gz file, not of the jar that contains
it.

The archive is checked, unpacked and cached in the same way as a download. All
files in an archive share one hash and one cache directory, so the archive is
unpacked only once if you use several files from it.

We recommend a path that starts with `META-INF/<group>/<name>`, to avoid conflicts
with other libraries in an uberjar.

If a library bundles the archives of all platforms, every user downloads all of
them. For big binaries, we recommend an `https:` URL.

## Publishing binaries

A manifest can refer to a zip or tar.gz file at any public URL. If the upstream
project already publishes binaries for each platform, the easiest way is to use
those URLs.

If you have to build the binaries yourself, I recommend uploading them as
release assets, separate from the source code. The git repository then only
contains the manifest. A popular option is
[GitHub Releases](https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases).

To publish the library and its binaries from the same project, I recommend using
separate tags:

| Tag | Release |
|---|---|
| `v0.1.1` | version 0.1.1 of the library |
| `native-0.9.27-1` | binaries of upstream version 0.9.27, build number 1 |

These steps illustrate how to do this with GitHub Releases:

1. Push a tag for the binaries, such as `native-0.9.27-1`.
2. In CI, build and test an archive for each platform.
3. Generate a manifest with the URLs and hashes of the archives.
4. Upload the archives and the manifest to a release. Use `--latest=false`, so
   GitHub does not show the binaries as the latest version of the library:

   ```shell
   gh release create native-0.9.27-1 --latest=false *.zip manifest.edn
   ```

5. Download the manifest into the library and commit it:

   ```shell
   gh release download native-0.9.27-1 -p manifest.edn --clobber \
     -D resources/META-INF/babashka/artifacts/com.example/my-lib
   ```

6. Test the library with the new binaries and tag it, such as `v0.1.1`.

If the binaries did not change, only do the last step.

Older versions of the library keep using the release assets in their manifest, so
do not replace or delete them. To rebuild the same upstream version, increase the
build number: `native-0.9.27-2`.

These tag names work well with tools that upgrade git deps, such as
[antq](https://github.com/clj-commons/antq) and
[neil](https://github.com/babashka/neil): they pick the latest `v` tag. Without
the `v` or the build number, they can mistake a native tag for a newer version of
the library.

The binaries of [babashka.tinycc](https://github.com/babashka/babashka.tinycc) are
published this way. See its
[CI workflow](https://github.com/babashka/babashka.tinycc/blob/main/.github/workflows/native.yml)
for the release and
[bb/native.clj](https://github.com/babashka/babashka.tinycc/blob/main/bb/native.clj)
for building the archives and generating the manifest.

## Using an artifact

To get the `:file` of an artifact, call `file`:

```clojure
(ns com.example.raylib
  (:require [babashka.artifact :as artifact]
            [babashka.ffi :as ffi :refer [defcfn]]))

(def ^:private lib
  (delay
    (ffi/load-library (artifact/file 'com.example/raylib))))

(defcfn random-value {:library lib} "GetRandomValue" [:int :int] :int)
```

To get another file, pass its path in the archive:

```clojure
(artifact/file 'com.example/raylib "raylib-6.0_macos/LICENSE")
```

To run a file from an artifact, call `executable`. It makes the file executable
if needed:

```clojure
(require '[babashka.process :as process])

(process/shell (artifact/executable 'com.example/tool) "--version")
```

To get the directory with all unpacked files, call `directory`:

```clojure
(artifact/directory 'com.example/raylib)
```

## Libraries with dependencies

To distribute a shared library that depends on other libraries, put them in the
same directory of the archive and load the dependencies first. In this example,
`foo` depends on `bar`:

```clojure
(ns com.example.my-lib
  (:require [babashka.artifact :as artifact]
            [babashka.ffi :as ffi :refer [defcfn]]))

(defn- load-lib [lib-name]
  (ffi/load-library
   (artifact/file 'com.example/my-lib (System/mapLibraryName lib-name))))

(def ^:private lib
  (delay
    (load-lib "bar")
    (load-lib "foo")))

(defcfn do-something {:library lib} "do_something" ...)
```

On Linux, this works with glibc if `bar` has a `SONAME`. To support musl as well,
add `$ORIGIN` to the search path of `foo` when you build it:

```shell
cc -shared -fPIC foo.c -o libfoo.so -L. -lbar -Wl,-rpath,'$ORIGIN'
```

## Security

The manifest identifies each archive by its SHA-256, like a git SHA identifies a
commit. After a download, babashka.artifact computes the SHA-256 of the archive
and only unpacks it if it matches the manifest. Otherwise it throws an
exception. Making a different archive with the same SHA-256 is called a
[second-preimage attack](https://en.wikipedia.org/wiki/Preimage_attack) and is
not computationally feasible.

The manifest itself is pinned by the git SHA or Maven version of the library
that contains it. In practice this means: you already trust the library and the
dependency mechanism. The check on the archive is even stronger than the check
on the library itself.

Package managers such as [Homebrew](https://brew.sh) and
[Scoop](https://scoop.sh) work in the same way: the hash of a download is in a
formula or manifest, which is maintained in a git repository.

## Distributing a babashka pod

To distribute a [pod](https://github.com/babashka/pods) without the
[pod registry](https://github.com/babashka/pod-registry), publish a library with
a manifest for the pod. Set `:file` to the pod executable, such as `my-pod` or
`my-pod.exe` on Windows. Load the pod in the library's namespace:

```clojure
(ns com.example.my-pod
  (:require [babashka.artifact :as artifact]
            [babashka.pods :as pods]))

(pods/load-pod (artifact/executable 'com.example/my-pod))
```

## Downloading ahead of time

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

Artifacts are stored in `$XDG_CACHE_HOME/babashka/artifacts`, or
`~/.cache/babashka/artifacts` if `XDG_CACHE_HOME` is not set. To use another
directory, set `BABASHKA_ARTIFACTS_DIR`.

## Test

```shell
bb test:bb
bb test:jvm
```

## License

MIT License. See [LICENSE](LICENSE).
